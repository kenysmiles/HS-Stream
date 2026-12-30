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
import java.io.File
import java.util.concurrent.ConcurrentHashMap

@OptIn(UnstableApi::class)
class HsDubAudioPlayer(
    context: Context,
    private val onSpeechStateChanged: (Boolean) -> Unit,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var primaryPlayer: ExoPlayer? = null
    private var standbyPlayer: ExoPlayer? = null
    private var stagedFilePath: String? = null
    private var stagedMediaId: String = ""
    private var activeCueKey: String? = null
    private var activeMediaId: String = ""
    private var playGeneration: Long = 0L
    private var isPreparingActiveCue: Boolean = false
    private var activeEndSec: Double = 0.0
    private var isSpeakingNow: Boolean = false
    private var safetyExtensionsUsed: Int = 0
    private var pendingRetireRunnable: Runnable? = null
    private var pendingPreloadFile: File? = null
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
            isPreparingActiveCue = false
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
            .setAllocator(DefaultAllocator(true, 8 * 1024))
            .setBufferDurationsMs(250, 1_000, 25, 50)
            .setTargetBufferBytes(128 * 1024)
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
                    private fun isActiveItem(): Boolean {
                        if (created !== primaryPlayer) return false
                        if (activeMediaId.isEmpty()) return false
                        return created.currentMediaItem?.mediaId == activeMediaId
                    }

                    override fun onPlaybackStateChanged(playbackState: Int) {
                        if (!isActiveItem()) return
                        when (playbackState) {
                            Player.STATE_READY -> {
                                isPreparingActiveCue = false
                                if (playWhenReady && isPlaying) setSpeaking(true)
                            }
                            Player.STATE_ENDED -> {
                                isPreparingActiveCue = false
                                mainHandler.removeCallbacks(safetyReleaseRunnable)
                                setSpeaking(false)
                            }
                            Player.STATE_IDLE -> {
                                if (!isPreparingActiveCue) {
                                    mainHandler.removeCallbacks(safetyReleaseRunnable)
                                    setSpeaking(false)
                                }
                            }
                            else -> Unit
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        if (!isActiveItem()) return
                        if (isPlaying) {
                            isPreparingActiveCue = false
                            setSpeaking(true)
                        } else if (!isPreparingActiveCue && (playbackState == Player.STATE_ENDED || !playWhenReady)) {
                            mainHandler.removeCallbacks(safetyReleaseRunnable)
                            setSpeaking(false)
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        if (!isActiveItem()) return
                        isPreparingActiveCue = false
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

    private fun flushPendingRetireNow() {
        val r = pendingRetireRunnable ?: return
        mainHandler.removeCallbacks(r)
        pendingRetireRunnable = null
        val stale = standbyPlayer
        if (stale != null) {
            runCatching {
                stale.playWhenReady = false
                stale.stop()
                stale.clearMediaItems()
            }
        }
    }

    fun preloadNextCue(file: File?) {
        if (file == null || !file.isFile || file.length() <= 128L) return
        if (pendingRetireRunnable != null) {
            pendingPreloadFile = file
            return
        }
        val path = file.absolutePath
        if (stagedFilePath == path && standbyPlayer != null && stagedMediaId.isNotEmpty()) return
        val standby = ensureStandbyPlayer()
        val mediaId = "stage_${++playGeneration}"
        stagedFilePath = path
        stagedMediaId = mediaId
        runCatching {
            standby.playWhenReady = false
            standby.stop()
            val item = MediaItem.Builder()
                .setMediaId(mediaId)
                .setUri(Uri.fromFile(file))
                .build()
            standby.setMediaItem(item)
            standby.prepare()
        }.onFailure {
            stagedFilePath = null
            stagedMediaId = ""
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
            else -> getCachedAudioDurationSec(file)
        }
        val finalSpeed = targetSpeed.coerceIn(0.75f, 2.25f)
        val path = file.absolutePath

        val ok = runCatching {
            val useStandby = standbyPlayer != null && stagedFilePath == path && stagedMediaId.isNotEmpty()
            val targetMediaId: String
            val player: ExoPlayer = if (useStandby) {
                flushPendingRetireNow()
                val prevPrimary = ensurePrimaryPlayer()
                val readyStandby = standbyPlayer!!
                targetMediaId = stagedMediaId
                primaryPlayer = readyStandby
                standbyPlayer = prevPrimary
                stagedFilePath = null
                stagedMediaId = ""
                pendingPreloadFile = null

                val stillDraining = prevPrimary.playbackState != Player.STATE_IDLE &&
                    prevPrimary.playbackState != Player.STATE_ENDED
                if (stillDraining) {
                    val retireTask = Runnable {
                        pendingRetireRunnable = null
                        runCatching {
                            prevPrimary.playWhenReady = false
                            prevPrimary.stop()
                            prevPrimary.clearMediaItems()
                        }
                        val deferredFile = pendingPreloadFile
                        pendingPreloadFile = null
                        if (deferredFile != null) {
                            preloadNextCue(deferredFile)
                        }
                    }
                    pendingRetireRunnable = retireTask
                    mainHandler.postDelayed(retireTask, TAIL_DRAIN_MS)
                } else {
                    runCatching {
                        prevPrimary.playWhenReady = false
                        prevPrimary.stop()
                        prevPrimary.clearMediaItems()
                    }
                }
                readyStandby
            } else {
                targetMediaId = "cue_${++playGeneration}"
                ensurePrimaryPlayer().apply {
                    val item = MediaItem.Builder()
                        .setMediaId(targetMediaId)
                        .setUri(Uri.fromFile(file))
                        .build()
                    setMediaItem(item)
                    prepare()
                }
            }

            activeMediaId = targetMediaId
            activeCueKey = key
            activeEndSec = cue.endSec
            safetyExtensionsUsed = 0
            isPreparingActiveCue = player.playbackState != Player.STATE_READY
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
            isPreparingActiveCue = false
            mainHandler.removeCallbacks(safetyReleaseRunnable)
            setSpeaking(false)
        }
        return ok
    }

    fun isSpeaking(): Boolean = isSpeakingNow

    fun updatePlaybackSpeed(targetSpeed: Float) {
        val p = primaryPlayer ?: return
        if (!isSpeakingNow) return
        val finalSpeed = targetSpeed.coerceIn(0.75f, 2.25f)
        runCatching {
            p.playbackParameters = PlaybackParameters(finalSpeed, 1.0f)
        }
    }

    fun pause() {
        isPreparingActiveCue = false
        mainHandler.removeCallbacks(safetyReleaseRunnable)
        runCatching { primaryPlayer?.pause() }
        runCatching { standbyPlayer?.playWhenReady = false }
        setSpeaking(false)
    }

    fun stop(clearActiveCue: Boolean = true) {
        isPreparingActiveCue = false
        mainHandler.removeCallbacks(safetyReleaseRunnable)
        pendingRetireRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingRetireRunnable = null
        pendingPreloadFile = null
        if (clearActiveCue) {
            activeCueKey = null
            activeMediaId = ""
        }
        safetyExtensionsUsed = 0
        stagedFilePath = null
        stagedMediaId = ""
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

    fun getCachedAudioDurationSec(file: File): Double {
        if (!file.isFile || file.length() <= 128L) return 0.0
        val durMs = clipDurationMsCache[file.absolutePath] ?: return 0.0
        return durMs / 1000.0
    }

    fun rememberAudioDurationSec(file: File, durationSec: Double) {
        if (!file.isFile || !durationSec.isFinite() || durationSec <= 0.05) return
        val durMs = (durationSec * 1000.0).toLong()
        if (durMs > 0L) {
            if (clipDurationMsCache.size > 256) clipDurationMsCache.clear()
            clipDurationMsCache[file.absolutePath] = durMs
        }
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

    companion object {
        private const val TAIL_DRAIN_MS = 50L
    }
}
