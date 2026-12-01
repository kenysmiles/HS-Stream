package com.lagradost.cloudstream3.hs.history

import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HsHistoryRepositoryTest {
    @Test
    fun `playback identity is different for every episode`() {
        assertNotEquals(
            HsHistoryRepository.identityKey(episode("tap-1", 101)),
            HsHistoryRepository.identityKey(episode("tap-2", 102)),
        )
    }

    @Test
    fun `resume item is accepted only for its own episode`() {
        val current = episode("tap-2", 102)

        assertFalse(
            HsHistoryRepository.matchesEpisode(
                storedEpisodeId = "tap-1",
                storedLegacyEpisodeId = 101,
                storedLegacyChannelId = null,
                meta = current,
            ),
        )
        assertTrue(
            HsHistoryRepository.matchesEpisode(
                storedEpisodeId = "tap-2",
                storedLegacyEpisodeId = 102,
                storedLegacyChannelId = null,
                meta = current,
            ),
        )
    }

    @Test
    fun `signed in user loads continue watching from database first without reading local storage`() = runBlocking {
        var readLocalCalled = false
        val result = HsHistoryRepository.resolveContinueWatching(
            isSignedIn = true,
            fetchRemote = { listOf("db-movie-1", "db-movie-2") },
            readLocal = {
                readLocalCalled = true
                listOf("local-movie-1")
            },
        )

        assertEquals(listOf("db-movie-1", "db-movie-2"), result)
        assertFalse(readLocalCalled)
    }

    @Test
    fun `signed in user falls back to local data when database list is empty`() = runBlocking {
        var fetchCalled = false
        val result = HsHistoryRepository.resolveContinueWatching(
            isSignedIn = true,
            fetchRemote = {
                fetchCalled = true
                emptyList()
            },
            readLocal = { listOf("local-movie-1") },
        )

        assertTrue(fetchCalled)
        assertEquals(listOf("local-movie-1"), result)
    }

    @Test
    fun `signed in user falls back to local data when database request fails`() = runBlocking {
        val result = HsHistoryRepository.resolveContinueWatching(
            isSignedIn = true,
            fetchRemote = { null },
            readLocal = { listOf("local-movie-1") },
        )

        assertEquals(listOf("local-movie-1"), result)
    }

    @Test
    fun `signed out user loads local data immediately without querying database`() = runBlocking {
        val result = HsHistoryRepository.resolveContinueWatching(
            isSignedIn = false,
            fetchRemote = { fail("fetchRemote must not be called when signed out"); null },
            readLocal = { listOf("local-movie-1", "local-movie-2") },
        )

        assertEquals(listOf("local-movie-1", "local-movie-2"), result)
    }

    @Test
    fun `resumable check and synthetic ids are deterministic`() {
        assertFalse(HsHistoryRepository.isResumablePosition(0L, 120_000L, isCompleted = false))
        assertFalse(HsHistoryRepository.isResumablePosition(60_000L, 120_000L, isCompleted = true))
        assertFalse(HsHistoryRepository.isResumablePosition(115_000L, 120_000L, isCompleted = false))
        assertFalse(HsHistoryRepository.isResumablePosition(10_000L, 20_000L, isCompleted = false))
        assertTrue(HsHistoryRepository.isResumablePosition(45_000L, 120_000L, isCompleted = false))

        val id = HsHistoryRepository.stableSyntheticId("builtin://hs-stream/yanhh3d|gia-thien|vietsub")
        assertTrue(id > 0)
        assertEquals(
            id,
            HsHistoryRepository.stableSyntheticId("builtin://hs-stream/yanhh3d|gia-thien|vietsub"),
        )
    }

    private fun episode(episodeId: String, localId: Int) = ResultEpisode(
        headerName = "Phim thử nghiệm",
        name = "Tập $episodeId",
        poster = null,
        episode = localId,
        seasonIndex = null,
        season = null,
        data = JSONObject()
            .put("providerId", "builtin://hs-stream/test")
            .put("mediaId", "same-movie")
            .put("episodeId", episodeId)
            .put("dubStatus", "none")
            .toString(),
        apiName = "Test",
        id = localId,
        index = 0,
        position = 0L,
        duration = 0L,
        score = null,
        description = null,
        isFiller = null,
        tvType = TvType.TvSeries,
        parentId = 99,
        videoWatchState = VideoWatchState.None,
    )
}
