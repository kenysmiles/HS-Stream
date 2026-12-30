package com.lagradost.cloudstream3.hs.aidub

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Lightweight 16-bit PCM Stereo/Mono Mid-Side Vocal Isolation processor.
 *
 * When [speechActive] is true and [keepBgmSfx] is enabled:
 * - For stereo streams, decomposes Left/Right into Mid = 0.5*(L+R) and Side = 0.5*(L-R).
 * - Uses a 2-pole Biquad band-pass (center ~1050 Hz, 300-3600 Hz vocal band) on Mid to
 *   isolate dialogue while preserving bass/drums/sparkle and wide stereo SFX/music.
 * - Smoothly ducks vocal energy toward [duckedVocalGain] with a click-free attack/release
 *   envelope (~40ms attack, ~150ms release), keeping Side ambience & BGM clear.
 */
@OptIn(UnstableApi::class)
class HsVocalDuckingAudioProcessor : BaseAudioProcessor() {

    @Volatile
    var speechActive: Boolean = false

    @Volatile
    var keepBgmSfx: Boolean = true

    @Volatile
    var duckedVocalGain: Float = 0.25f

    private var channels: Int = 0
    private var sampleRate: Int = 48000
    private var attackStep: Float = 0.0005f
    private var releaseStep: Float = 0.00014f
    private var envelope: Float = 0f

    // Normalized Biquad band-pass coefficients (a0 normalized to 1)
    private var b0 = 0f
    private var b1 = 0f
    private var b2 = 0f
    private var a1 = 0f
    private var a2 = 0f

    // Direct-Form II Transposed filter state for Mid / Mono channel
    private var z1 = 0f
    private var z2 = 0f

    fun updateControl(speechActive: Boolean, keepBgmSfx: Boolean, duckedVocalGain: Float) {
        this.speechActive = speechActive
        this.keepBgmSfx = keepBgmSfx
        this.duckedVocalGain = duckedVocalGain.coerceIn(0f, 1f)
    }

    fun resetControlState() {
        speechActive = false
        envelope = 0f
        z1 = 0f
        z2 = 0f
    }

    fun isPcmDspActive(): Boolean = super.isActive() && channels in 1..2

    override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT ||
            inputAudioFormat.channelCount !in 1..2 ||
            inputAudioFormat.sampleRate <= 0
        ) {
            channels = 0
            return AudioFormat.NOT_SET
        }
        channels = inputAudioFormat.channelCount
        sampleRate = inputAudioFormat.sampleRate
        recomputeFilterAndEnvelopeCoeffs(sampleRate)
        z1 = 0f
        z2 = 0f
        return inputAudioFormat
    }

    private fun recomputeFilterAndEnvelopeCoeffs(sr: Int) {
        val safeSr = sr.coerceAtLeast(8000)
        // Smooth 40ms attack / 150ms release envelope steps per sample
        attackStep = 1f / max(1f, safeSr * 0.040f)
        releaseStep = 1f / max(1f, safeSr * 0.150f)

        // Constant-0dB-peak Biquad Band-Pass centered at 1050 Hz, Q = 0.65 (~300..3600 Hz)
        val centerHz = 1050.0.coerceAtMost(safeSr * 0.40)
        val omega = 2.0 * PI * centerHz / safeSr
        val sinW = sin(omega)
        val cosW = cos(omega)
        val q = 0.65
        val alpha = sinW / (2.0 * q)
        val a0 = 1.0 + alpha

        b0 = (alpha / a0).toFloat()
        b1 = 0f
        b2 = (-alpha / a0).toFloat()
        a1 = ((-2.0 * cosW) / a0).toFloat()
        a2 = ((1.0 - alpha) / a0).toFloat()
    }

    /**
     * Exposed as internal so JVM unit tests can exercise DSP isolation without ExoPlayer AudioSink.
     */
    internal fun configureForTest(sampleRateHz: Int, channelCount: Int) {
        channels = channelCount
        sampleRate = sampleRateHz
        recomputeFilterAndEnvelopeCoeffs(sampleRateHz)
        envelope = 0f
        z1 = 0f
        z2 = 0f
    }

    internal fun processPcm16InPlace(samples: ShortArray, sampleCount: Int) {
        val target = if (speechActive) 1f else 0f
        val targetVocalGain = duckedVocalGain.coerceIn(0f, 1f)
        val bgmActive = keepBgmSfx

        if (channels == 2) {
            var i = 0
            while (i + 1 < sampleCount) {
                if (!speechActive && envelope <= 0.0005f) {
                    envelope = 0f
                    i += 2
                    continue
                }
                envelope = if (envelope < target) {
                    minOf(1f, envelope + attackStep)
                } else {
                    maxOf(0f, envelope - releaseStep)
                }

                val left = samples[i].toFloat()
                val right = samples[i + 1].toFloat()

                if (bgmActive) {
                    val mid = 0.5f * (left + right)
                    val side = 0.5f * (left - right)

                    // Biquad band-pass isolating center vocal energy
                    val midVocal = b0 * mid + z1
                    z1 = b1 * mid - a1 * midVocal + z2
                    z2 = b2 * mid - a2 * midVocal
                    val midNonVocal = mid - midVocal

                    val vGain = 1f - envelope * (1f - targetVocalGain)
                    val mBedFloor = max(targetVocalGain, 0.62f)
                    val mBedGain = 1f - envelope * (1f - mBedFloor)
                    val sFloor = max(targetVocalGain, 0.92f)
                    val sGain = 1f - envelope * (1f - sFloor)

                    val midOut = midVocal * vGain + midNonVocal * mBedGain
                    val sideOut = side * sGain

                    samples[i] = clampToShort(midOut + sideOut)
                    samples[i + 1] = clampToShort(midOut - sideOut)
                } else {
                    val fullGain = 1f - envelope * (1f - targetVocalGain)
                    samples[i] = clampToShort(left * fullGain)
                    samples[i + 1] = clampToShort(right * fullGain)
                }
                i += 2
            }
        } else if (channels == 1) {
            for (i in 0 until sampleCount) {
                if (!speechActive && envelope <= 0.0005f) {
                    envelope = 0f
                    continue
                }
                envelope = if (envelope < target) {
                    minOf(1f, envelope + attackStep)
                } else {
                    maxOf(0f, envelope - releaseStep)
                }
                val x = samples[i].toFloat()
                if (bgmActive) {
                    val vocal = b0 * x + z1
                    z1 = b1 * x - a1 * vocal + z2
                    z2 = b2 * x - a2 * vocal
                    val nonVocal = x - vocal
                    val vGain = 1f - envelope * (1f - targetVocalGain)
                    val bedFloor = max(targetVocalGain, 0.55f)
                    val bedGain = 1f - envelope * (1f - bedFloor)
                    samples[i] = clampToShort(vocal * vGain + nonVocal * bedGain)
                } else {
                    val fullGain = 1f - envelope * (1f - targetVocalGain)
                    samples[i] = clampToShort(x * fullGain)
                }
            }
        }
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val out = replaceOutputBuffer(remaining)
        if (!speechActive && envelope <= 0.0005f) {
            envelope = 0f
            out.put(inputBuffer)
            out.flip()
            return
        }

        val target = if (speechActive) 1f else 0f
        val targetVocalGain = duckedVocalGain.coerceIn(0f, 1f)
        val bgmActive = keepBgmSfx

        if (channels == 2) {
            while (inputBuffer.remaining() >= 4) {
                envelope = if (envelope < target) {
                    minOf(1f, envelope + attackStep)
                } else {
                    maxOf(0f, envelope - releaseStep)
                }
                val left = inputBuffer.getShort().toFloat()
                val right = inputBuffer.getShort().toFloat()

                if (bgmActive) {
                    val mid = 0.5f * (left + right)
                    val side = 0.5f * (left - right)

                    val midVocal = b0 * mid + z1
                    z1 = b1 * mid - a1 * midVocal + z2
                    z2 = b2 * mid - a2 * midVocal
                    val midNonVocal = mid - midVocal

                    val vGain = 1f - envelope * (1f - targetVocalGain)
                    val mBedFloor = max(targetVocalGain, 0.62f)
                    val mBedGain = 1f - envelope * (1f - mBedFloor)
                    val sFloor = max(targetVocalGain, 0.92f)
                    val sGain = 1f - envelope * (1f - sFloor)

                    val midOut = midVocal * vGain + midNonVocal * mBedGain
                    val sideOut = side * sGain

                    out.putShort(clampToShort(midOut + sideOut))
                    out.putShort(clampToShort(midOut - sideOut))
                } else {
                    val fullGain = 1f - envelope * (1f - targetVocalGain)
                    out.putShort(clampToShort(left * fullGain))
                    out.putShort(clampToShort(right * fullGain))
                }
            }
        } else if (channels == 1) {
            while (inputBuffer.remaining() >= 2) {
                envelope = if (envelope < target) {
                    minOf(1f, envelope + attackStep)
                } else {
                    maxOf(0f, envelope - releaseStep)
                }
                val x = inputBuffer.getShort().toFloat()
                if (bgmActive) {
                    val vocal = b0 * x + z1
                    z1 = b1 * x - a1 * vocal + z2
                    z2 = b2 * x - a2 * vocal
                    val nonVocal = x - vocal
                    val vGain = 1f - envelope * (1f - targetVocalGain)
                    val bedFloor = max(targetVocalGain, 0.55f)
                    val bedGain = 1f - envelope * (1f - bedFloor)
                    out.putShort(clampToShort(vocal * vGain + nonVocal * bedGain))
                } else {
                    val fullGain = 1f - envelope * (1f - targetVocalGain)
                    out.putShort(clampToShort(x * fullGain))
                }
            }
        }

        if (inputBuffer.hasRemaining()) {
            out.put(inputBuffer)
        }
        out.flip()
    }

    override fun onFlush() {
        z1 = 0f
        z2 = 0f
    }

    override fun onReset() {
        resetControlState()
        channels = 0
    }

    private fun clampToShort(v: Float): Short {
        val rounded = v.roundToInt()
        return when {
            rounded > Short.MAX_VALUE.toInt() -> Short.MAX_VALUE
            rounded < Short.MIN_VALUE.toInt() -> Short.MIN_VALUE
            else -> rounded.toShort()
        }
    }
}

