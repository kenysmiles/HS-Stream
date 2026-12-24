package com.lagradost.cloudstream3.hs.aidub

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import com.lagradost.cloudstream3.hs.HsDeviceProfile
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@OptIn(UnstableApi::class)
class HsDubAudioPlayer(
    context: Context,
    private val onSpeechStateChanged: (Boolean) -> Unit,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val singlePlayerMode = HsDeviceProfile.isLowResourceDevice(appContext)
    private var primaryPlayer: ExoPlayer? = null
    private var standbyPlayer: ExoPlayer? = null
    private var stagedFilePath: String? = null
    private var activeCueKey: String? = null
    private var activeEndSec: Double = 0.0
    private var isSpeakingNow: Boolean = false
    private var safetyExtensionsUsed: Int = 0
    private val clipDurationMsCache = ConcurrentHashMap<String, Long>()
    private val mmrLock = Any()

    private val safetyReleaseRunnable = object : Runnable {
        override fun run() {
            val p = primaryPlayer
            if (p != null &&
                isSpeakingNow &&
                safetyExtensionsUsed < 2 &&
                p.playbackState == Player.STATE_READY &&
                p.playWhenReady &&
                p.isPlaying
            ) {
                val dur = p.duration
                val remainingMs = if (dur > 0L) dur - p.currentPosition else 0L
                if (remainingMs in 1L..5_000L) {
                    safetyExtensionsUsed += 1
                    mainHandler.postDelayed(this, remainingMs + 500L)
                    return
                }
            }
            setSpeaking(false)
        }
    }

    private fun buildAudioOnlyRenderersFactory(): RenderersFactory =
        RenderersFactory { eventHandler, _, audioRendererEventListener, _, _ ->
            arrayOf(
                MediaCodecAudioRenderer(
                    appContext,
                    MediaCodecSelector.DEFAULT,
                    eventHandler,
                    audioRendererEventListener,
                ),
            )
        }

    private fun buildCompactAudioLoadControl(): DefaultLoadControl =
        DefaultLoadControl.Builder()
            .setAllocator(DefaultAllocator(true, 16 * 1024))
            .setBufferDurationsMs(500, 2_500, 150, 300)
            .setTargetBufferBytes(512 * 1024)
            .setBackBuffer(0, false)
            .build()

    private fun createPlayer(): ExoPlayer {
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()
        lateinit var created: ExoPlayer
        created = ExoPlayer.Builder(appContext, buildAudioOnlyRenderersFactory())
            .setLoadControl(buildCompactAudioLoadControl())
            .setAudioAttributes(attrs, false) // Host player already holds AudioFocus
            .build()
            .apply {
                volume = 1.0f
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (created !== primaryPlayer) return
                        when (playbackState) {
                            Player.STATE_READY -> {
                                if (playWhenReady && isPlaying) setSpeaking(true)
                            }
                            Player.STATE_ENDED, Player.STATE_IDLE -> {
                                mainHandler.removeCallbacks(safetyReleaseRunnable)
                                setSpeaking(false)
                            }
                            else -> Unit
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (created !== primaryPlayer) return
                        if (isPlaying) {
                            setSpeaking(true)
                        } else if (playbackState == Player.STATE_ENDED || playbackState == Player.STATE_IDLE || !playWhenReady) {
                            mainHandler.removeCallbacks(safetyReleaseRunnable)
                            setSpeaking(false)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (created !== primaryPlayer) return
                        mainHandler.removeCallbacks(safetyReleaseRunnable)
                        setSpeaking(false)
                    }
                })
            }
        return created
    }

    private fun ensurePrimaryPlayer(): ExoPlayer =
        primaryPlayer ?: createPlayer().also { primaryPlayer = it }

    private fun ensureStandbyPlayer(): ExoPlayer =
        standbyPlayer ?: createPlayer().also { standbyPlayer = it }

    fun preloadNextCue(file: File?) {
        if (singlePlayerMode) return
        if (file == null || !file.isFile || file.length() <= 128L) return
        val path = file.absolutePath
        if (stagedFilePath == path && standbyPlayer != null) return
        val standby = ensureStandbyPlayer()
        stagedFilePath = path
        runCatching {
            standby.playWhenReady = false
            standby.stop()
            standby.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
            standby.prepare()
        }.onFailure {
            stagedFilePath = null
        }
    }

    fun playCue(
        file: File,
        cue: HsAiSubtitleCue,
        targetSpeed: Float = 1.0f,
        knownClipDurSec: Double = 0.0,
    ): Boolean {
        if (!file.isFile || file.length() <= 128L) return false
        val key = if (cue.cueId.isNotBlank()) "${cue.cueId}:${file.name}" else "${cue.index}:${cue.startSec}:${file.name}"
        if (key == activeCueKey && isSpeakingNow) return true

        val clipDurSec = when {
            knownClipDurSec > 0.05 -> knownClipDurSec
            cue.audioDurationSec > 0.05 -> cue.audioDurationSec
            else -> probeAudioDurationSec(file)
        }
        val finalSpeed = targetSpeed.coerceIn(0.8f, 1.75f)
        val path = file.absolutePath

        val ok = runCatching {
            val player: ExoPlayer = if (!singlePlayerMode && standbyPlayer != null && stagedFilePath == path) {
                val prevPrimary = ensurePrimaryPlayer()
                val readyStandby = standbyPlayer!!
                runCatching {
                    prevPrimary.playWhenReady = false
                    prevPrimary.stop()
                    prevPrimary.clearMediaItems()
                }
                primaryPlayer = readyStandby
                standbyPlayer = prevPrimary
                stagedFilePath = null
                readyStandby
            } else {
                ensurePrimaryPlayer().apply {
                    setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
                    prepare()
                }
            }

            activeCueKey = key
            activeEndSec = cue.endSec
            safetyExtensionsUsed = 0
            player.playbackParameters = PlaybackParameters(finalSpeed, 1.0f)
            player.playWhenReady = true
            player.play()
            setSpeaking(true)

            mainHandler.removeCallbacks(safetyReleaseRunnable)
            val guardMs = if (clipDurSec > 0.1) {
                ((clipDurSec / finalSpeed) * 1000.0).toLong().coerceIn(1_200L, 25_000L) + 2_200L
            } else {
                14_000L
            }
            mainHandler.postDelayed(safetyReleaseRunnable, guardMs)
        }.isSuccess

        if (!ok) {
            mainHandler.removeCallbacks(safetyReleaseRunnable)
            setSpeaking(false)
        }
        return ok
    }

    fun isSpeaking(): Boolean = isSpeakingNow

    fun pause() {
        mainHandler.removeCallbacks(safetyReleaseRunnable)
        runCatching { primaryPlayer?.pause() }
        runCatching { standbyPlayer?.playWhenReady = false }
        setSpeaking(false)
    }

    fun stop(clearActiveCue: Boolean = true) {
        mainHandler.removeCallbacks(safetyReleaseRunnable)
        if (clearActiveCue) {
            activeCueKey = null
        }
        safetyExtensionsUsed = 0
        stagedFilePath = null
        runCatching {
            primaryPlayer?.playWhenReady = false
            primaryPlayer?.stop()
            primaryPlayer?.clearMediaItems()
        }
        runCatching {
            standbyPlayer?.playWhenReady = false
            standbyPlayer?.stop()
            standbyPlayer?.clearMediaItems()
        }
        setSpeaking(false)
    }

    fun release() {
        stop(clearActiveCue = true)
        runCatching { primaryPlayer?.release() }
        runCatching { standbyPlayer?.release() }
        primaryPlayer = null
        standbyPlayer = null
        clipDurationMsCache.clear()
    }

    private fun setSpeaking(speaking: Boolean) {
        if (isSpeakingNow == speaking) return
        isSpeakingNow = speaking
        onSpeechStateChanged(speaking)
    }

    internal fun probeAudioDurationSec(file: File): Double {
        if (!file.isFile || file.length() <= 128L) return 0.0
        val path = file.absolutePath
        clipDurationMsCache[path]?.let { return it / 1000.0 }
        val durMs = synchronized(mmrLock) {
            runCatching {
                val mmr = MediaMetadataRetriever()
                try {
                    mmr.setDataSource(path)
                    mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                } finally {
                    runCatching { mmr.release() }
                }
            }.getOrDefault(0L)
        }
        if (durMs > 0L) {
            if (clipDurationMsCache.size > 256) clipDurationMsCache.clear()
            clipDurationMsCache[path] = durMs
        }
        return durMs / 1000.0
    }
}
