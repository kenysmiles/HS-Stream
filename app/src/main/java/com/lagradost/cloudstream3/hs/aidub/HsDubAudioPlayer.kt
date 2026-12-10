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
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import java.io.File

@OptIn(UnstableApi::class)
class HsDubAudioPlayer(
    context: Context,
    private val onSpeechStateChanged: (Boolean) -> Unit,
) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var voicePlayer: ExoPlayer? = null
    private var activeCueKey: String? = null
    private var activeEndSec: Double = 0.0
    private var isSpeakingNow: Boolean = false
    private var clipDurationMsCache = HashMap<String, Long>()

    private val safetyReleaseRunnable = Runnable {
        setSpeaking(false)
    }

    private fun ensurePlayer(): ExoPlayer {
        voicePlayer?.let { return it }
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_SPEECH)
            .build()
        return ExoPlayer.Builder(appContext)
            .setAudioAttributes(attrs, false) // Host player already holds AudioFocus
            .build()
            .apply {
                volume = 1.0f
                addListener(object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        when (playbackState) {
                            Player.STATE_READY -> {
                                if (playWhenReady && isPlaying) setSpeaking(true)
                            }
                            Player.STATE_ENDED, Player.STATE_IDLE -> {
                                setSpeaking(false)
                            }
                            else -> Unit
                        }
                    }

                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        setSpeaking(isPlaying)
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        setSpeaking(false)
                    }
                })
            }.also { voicePlayer = it }
    }

    fun playCue(
        file: File,
        cue: HsAiSubtitleCue,
        currentVideoSec: Double,
        nextCueStartSec: Double?,
        baseVideoSpeed: Float = 1.0f,
    ) {
        if (!file.isFile || file.length() <= 128L) return
        val key = "${cue.index}:${cue.startSec}:${file.name}"
        if (key == activeCueKey && isSpeakingNow) return

        activeCueKey = key
        activeEndSec = cue.endSec

        val clipDurSec = probeAudioDurationSec(file)
        val maxWindowEnd = nextCueStartSec?.let { minOf(cue.endSec + 1.0, it - 0.05) } ?: (cue.endSec + 1.1)
        val availSec = maxOf(0.55, maxWindowEnd - currentVideoSec)
        val fitRate = if (clipDurSec > 0.1) {
            (clipDurSec / availSec).toFloat().coerceIn(1.0f, 1.30f)
        } else {
            1.0f
        }
        val finalSpeed = (fitRate * baseVideoSpeed.coerceIn(0.75f, 1.6f)).coerceIn(0.8f, 1.65f)

        val player = ensurePlayer()
        player.setMediaItem(MediaItem.fromUri(Uri.fromFile(file)))
        player.setPlaybackSpeed(finalSpeed)
        player.prepare()
        player.playWhenReady = true
        player.play()
        setSpeaking(true)

        mainHandler.removeCallbacks(safetyReleaseRunnable)
        val guardMs = if (clipDurSec > 0.1) {
            ((clipDurSec / finalSpeed) * 1000.0).toLong().coerceIn(600L, 20_000L) + 400L
        } else {
            12_000L
        }
        mainHandler.postDelayed(safetyReleaseRunnable, guardMs)
    }

    fun isSpeaking(): Boolean = isSpeakingNow

    fun pause() {
        mainHandler.removeCallbacks(safetyReleaseRunnable)
        runCatching { voicePlayer?.pause() }
        setSpeaking(false)
    }

    fun stop(clearActiveCue: Boolean = true) {
        mainHandler.removeCallbacks(safetyReleaseRunnable)
        if (clearActiveCue) {
            activeCueKey = null
        }
        runCatching {
            voicePlayer?.stop()
            voicePlayer?.clearMediaItems()
        }
        setSpeaking(false)
    }

    fun release() {
        stop(clearActiveCue = true)
        runCatching { voicePlayer?.release() }
        voicePlayer = null
        clipDurationMsCache.clear()
    }

    private fun setSpeaking(speaking: Boolean) {
        if (isSpeakingNow == speaking) return
        isSpeakingNow = speaking
        onSpeechStateChanged(speaking)
    }

    internal fun probeAudioDurationSec(file: File): Double {
        val path = file.absolutePath
        clipDurationMsCache[path]?.let { return it / 1000.0 }
        val durMs = runCatching {
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(path)
                mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } finally {
                mmr.release()
            }
        }.getOrDefault(0L)
        if (durMs > 0L) {
            if (clipDurationMsCache.size > 128) clipDurationMsCache.clear()
            clipDurationMsCache[path] = durMs
        }
        return durMs / 1000.0
    }
}

