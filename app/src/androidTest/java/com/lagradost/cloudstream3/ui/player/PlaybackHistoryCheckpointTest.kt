package com.lagradost.cloudstream3.ui.player

import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.hs.auth.HsAuthManager
import com.lagradost.cloudstream3.hs.history.HsHistoryDatabase
import com.lagradost.cloudstream3.hs.history.HsHistoryRepository
import com.lagradost.cloudstream3.hs.history.HsWatchHistory
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.UIHelper.navigate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class PlaybackHistoryCheckpointTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val arguments get() = InstrumentationRegistry.getArguments()
    private val context get() = instrumentation.targetContext
    private val movie get() = File(context.getExternalFilesDir(null), "history-checkpoint.mp4")
    private val marker get() = File(context.filesDir, "history-checkpoint-test.txt")
    private val episode = ResultEpisode(
        headerName = "Playback history test fixture",
        name = "Episode",
        poster = null,
        episode = 1,
        seasonIndex = null,
        season = null,
        data = "{\"providerId\":\"test://playback-checkpoint\",\"mediaId\":\"fixture\",\"episodeId\":\"1\"}",
        apiName = "Playback history test",
        id = -804103,
        index = 0,
        position = 0L,
        duration = 0L,
        score = null,
        description = null,
        isFiller = null,
        tvType = TvType.TvSeries,
        parentId = -804102,
        videoWatchState = VideoWatchState.None,
    )

    @Test
    fun playbackSeekPauseAndBackground() {
        requireFixture()
        clearTestHistory()
        openPlayer().use { scenario ->
            await { row()?.positionMs?.let { it >= 5_000 } == true }
            scenario.onActivity { activity ->
                currentPlayer(activity).apply {
                    seekTo(20_000)
                    seekTo(28_000)
                    seekTo(34_000)
                }
            }
            await(2_000) { (row()?.positionMs ?: -1L) in 34_000L..36_000L }
            val seekCheckpoint = row()!!.positionMs
            var pausedAt = 0L
            Thread.sleep(1_100)
            scenario.onActivity { activity ->
                currentPlayer(activity).apply {
                    pausedAt = contentPosition
                    pause()
                }
            }
            assertTrue(pausedAt > seekCheckpoint)
            await(2_000) { (row()?.positionMs ?: -1L) in (pausedAt - 50)..(pausedAt + 50) }

            scenario.onActivity { currentPlayer(it).play() }
            Thread.sleep(1_100)
            scenario.moveToState(Lifecycle.State.CREATED)
            await(2_000) { (row()?.positionMs ?: 0L) > pausedAt }
        }
        clearTestHistory()
    }

    /**
     * Opt-in two-run probe: this invocation is expected to end with the process dying,
     * without closing the Activity or invoking any playback lifecycle callbacks.
     */
    @Test
    fun killAfterPlaying() {
        assumeTrue(arguments.getString("checkpointKill") == "true")
        requireFixture()
        clearTestHistory()
        val scenario = openPlayer()
        await { row()?.positionMs?.let { it >= 5_000 } == true }
        val committed = row()!!.positionMs
        scenario.onActivity { activity ->
            val position = currentPlayer(activity).contentPosition
            assertTrue("Live position $position; committed $committed", position - committed in 0..5_500)
        }
        marker.writeText(committed.toString())
        instrumentation.sendStatus(0, Bundle().apply { putString("committedCheckpointMs", committed.toString()) })
        Process.killProcess(Process.myPid())
    }

    @Test
    fun restoreAfterKill() {
        assumeTrue(arguments.getString("checkpointRestore") == "true")
        requireFixture()
        val committed = marker.readText().toLong()
        assertEquals(committed, row()?.positionMs)
        // Prove the player can restore from Room even without a legacy cached position.
        com.lagradost.cloudstream3.utils.DataStoreHelper.setViewPos(episode.id, 0, 60_000)
        openPlayer().use { scenario ->
            await {
                var restored = false
                scenario.onActivity {
                    val player = it.findViewById<androidx.media3.ui.PlayerView>(R.id.player_view)?.player
                    restored = player?.isPlaying == true && player.contentPosition in committed..(committed + 3_000)
                }
                restored
            }
        }
        clearTestHistory()
        marker.delete()
    }

    private fun requireFixture() {
        assumeTrue("Provide a local 60s test video as ${movie.path}", movie.isFile)
        assertNull("Run on a separate guest debug installation", HsAuthManager.currentHistoryOwnerUid())
    }

    private fun openPlayer(): ActivityScenario<MainActivity> {
        val generator = object : VideoGenerator<ResultEpisode>(listOf(episode)) {
            override val hasCache = false
            override val canSkipLoading = false
            override fun getId(index: Int): Int = episode.id

            override suspend fun generateLinks(
                clearCache: Boolean,
                sourceTypes: Set<ExtractorLinkType>,
                callback: (Pair<ExtractorLink?, ExtractorUri?>) -> Unit,
                subtitleCallback: (SubtitleData) -> Unit,
                offset: Int,
                isCasting: Boolean,
            ): Boolean {
                callback(null to ExtractorUri(Uri.fromFile(movie), "Checkpoint fixture"))
                return true
            }
        }
        return ActivityScenario.launch(MainActivity::class.java).onActivity {
            it.navigate(R.id.global_to_navigation_player, GeneratorPlayer.newInstance(generator, 0))
        }
    }

    private fun currentPlayer(activity: MainActivity) =
        checkNotNull(activity.findViewById<androidx.media3.ui.PlayerView>(R.id.player_view)?.player)

    private fun row(): HsWatchHistory? = runBlocking {
        HsHistoryDatabase.get(context).history().byParentId("app-default", episode.parentId).singleOrNull()
    }

    private fun clearTestHistory() = runBlocking {
        HsHistoryDatabase.get(context).history().deleteByParentId("app-default", episode.parentId)
        com.lagradost.cloudstream3.utils.DataStoreHelper.setViewPos(episode.id, 0, 60_000)
    }

    private fun await(timeoutMs: Long = 60_000, condition: () -> Boolean) {
        val until = SystemClock.elapsedRealtime() + timeoutMs
        do {
            if (condition()) return
            Thread.sleep(100)
        } while (SystemClock.elapsedRealtime() < until)
        error("Checkpoint condition not met within ${timeoutMs}ms; stored position: ${row()?.positionMs}")
    }
}
