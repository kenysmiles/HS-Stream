package com.lagradost.cloudstream3.hs.aidub

import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.hs.providers.KKPhimHlsSanitizer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class HsAiDubUnitTest {

    @Test
    fun parseSubtitles_supportsSrtVttAssAndJson3() {
        val srt = """
            1
            00:00:01,250 --> 00:00:03,500
            <i>Xin chào</i> thế giới!

            2
            00:00:04,000 --> 00:00:06,200
            Dòng thứ hai &amp; dấu &lt;test&gt;
        """.trimIndent()
        val srtCues = HsAiSubtitleParser.parseSubtitleText(srt, "movie.srt")
        assertEquals(2, srtCues.size)
        assertEquals(1.25, srtCues[0].startSec, 0.01)
        assertEquals(3.50, srtCues[0].endSec, 0.01)
        assertEquals("Xin chào thế giới!", srtCues[0].text)
        assertEquals("Dòng thứ hai & dấu <test>", srtCues[1].text)

        val vtt = """
            WEBVTT

            00:10.500 --> 00:13.000 align:middle line:80%
            <b>Phụ đề WebVTT</b>
        """.trimIndent()
        val vttCues = HsAiSubtitleParser.parseSubtitleText(vtt, "subs.vtt")
        assertEquals(1, vttCues.size)
        assertEquals(10.5, vttCues[0].startSec, 0.01)
        assertEquals(13.0, vttCues[0].endSec, 0.01)
        assertEquals("Phụ đề WebVTT", vttCues[0].text)

        val ass = """
            [Script Info]
            Title: Test
            [Events]
            Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
            Dialogue: 0,0:00:02.00,0:00:05.50,Default,,0,0,0,,{\an8\pos(100,200)}Đừng lùi bước!\NTiến lên!
        """.trimIndent()
        val assCues = HsAiSubtitleParser.parseSubtitleText(ass, "ep1.ass")
        assertEquals(1, assCues.size)
        assertEquals(2.0, assCues[0].startSec, 0.01)
        assertEquals(5.5, assCues[0].endSec, 0.01)
        assertEquals("Đừng lùi bước! Tiến lên!", assCues[0].text)

        val json3 = """
            {
              "events": [
                {
                  "tStartMs": 1500,
                  "dDurationMs": 2200,
                  "segs": [
                    { "utf8": ">> Nhân vật: " },
                    { "utf8": "Bắt đầu thôi!" }
                  ]
                }
              ]
            }
        """.trimIndent()
        val json3Cues = HsAiSubtitleParser.parseSubtitleText(json3, "https://www.youtube.com/api/timedtext?fmt=json3")
        assertEquals(1, json3Cues.size)
        assertEquals(1.5, json3Cues[0].startSec, 0.01)
        assertEquals(3.7, json3Cues[0].endSec, 0.01)
        assertEquals("Nhân vật: Bắt đầu thôi!", json3Cues[0].text)

        val inlineJson = HsAiSubtitleParser.toInlineCuesJson(json3Cues)
        assertEquals(1, inlineJson.length())
        assertEquals("Nhân vật: Bắt đầu thôi!", inlineJson.getJSONObject(0).getString("text"))
    }

    @Test
    fun hlsRelayHelper_sanitizesKkphimAdsAbsolutizesUrlsAndStripsYanPngHeader() {
        val master = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=1200000,RESOLUTION=1280x720
            720p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3200000,RESOLUTION=1920x1080
            1080p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=6400000,RESOLUTION=3840x2160
            2160p/index.m3u8
        """.trimIndent()
        val picked = HsAiHlsRelayHelper.pickBestVariantUri(master, "https://cdn.example.com/hls/master.m3u8")
        assertEquals("https://cdn.example.com/hls/720p/index.m3u8", picked)

        val aboveCapMaster = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=6400000,RESOLUTION=3840x2160
            2160p/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=3200000,RESOLUTION=1920x1080
            1080p/index.m3u8
        """.trimIndent()
        assertEquals(
            "https://cdn.example.com/hls/1080p/index.m3u8",
            HsAiHlsRelayHelper.pickBestVariantUri(aboveCapMaster, "https://cdn.example.com/hls/master.m3u8"),
        )

        val playlistUrl = "https://cdn.example.com/hls/1080p/index.m3u8"
        val mainOpening = (1..30).joinToString("\n") { "#EXTINF:5.0,\nseg_open_$it.ts" }
        val adPod = """
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:5.0,
            /v9/d3b54219ece57fa7c8af6d2076384ce0/segment_0001.ts
            #EXTINF:5.0,
            /v9/d3b54219ece57fa7c8af6d2076384ce0/segment_0002.ts
            #EXT-X-DISCONTINUITY
        """.trimIndent()
        val mainEnding = (1..15).joinToString("\n") { "#EXTINF:5.0,\nseg_end_$it.ts" }
        val rawPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-TARGETDURATION:6
            #EXT-X-MAP:URI="init.mp4"
            #EXT-X-KEY:METHOD=AES-128,URI="key.bin"
            $mainOpening
            $adPod
            $mainEnding
            #EXT-X-ENDLIST
        """.trimIndent()

        val sanitized = KKPhimHlsSanitizer.sanitizePlaylist(rawPlaylist, playlistUrl)
        val absolutized = HsAiHlsRelayHelper.absolutizeMediaPlaylist(sanitized, playlistUrl)

        assertFalse(absolutized.contains("/v9/d3b54219ece57fa7c8af6d2076384ce0/"))
        assertTrue(absolutized.contains("""URI="https://cdn.example.com/hls/1080p/init.mp4""""))
        assertTrue(absolutized.contains("""URI="https://cdn.example.com/hls/1080p/key.bin""""))
        assertTrue(absolutized.contains("https://cdn.example.com/hls/1080p/seg_open_1.ts"))
        assertTrue(absolutized.contains("https://cdn.example.com/hls/1080p/seg_end_15.ts"))

        // Build disguised PNG header (271 bytes) + 4 x 188-byte MPEG-TS packets starting with 0x47
        val fakePngLen = 271
        val tsPacketsLen = 4 * 188
        val rawYanSegment = ByteArray(fakePngLen + tsPacketsLen)
        rawYanSegment[0] = 0x89.toByte()
        rawYanSegment[1] = 'P'.code.toByte()
        rawYanSegment[2] = 'N'.code.toByte()
        rawYanSegment[3] = 'G'.code.toByte()
        for (pkt in 0 until 4) {
            rawYanSegment[fakePngLen + pkt * 188] = 0x47.toByte()
        }

        val stripped = HsAiHlsRelayHelper.stripDisguisedPngHeaderIfNeeded(rawYanSegment)
        assertEquals(tsPacketsLen, stripped.size)
        assertEquals(0x47.toByte(), stripped[0])
        assertEquals(0x47.toByte(), stripped[188])
    }

    @Test
    fun vocalDuckingProcessor_attenuatesCenterVoiceWhilePreservingStereoSideBgm() {
        val sampleRate = 48_000
        val totalFrames = sampleRate // 1.0 second
        val amp = 14_000.0

        val processor = HsVocalDuckingAudioProcessor()
        processor.configureForTest(sampleRateHz = sampleRate, channelCount = 2)
        processor.updateControl(speechActive = true, keepBgmSfx = true, duckedVocalGain = 0.10f)

        // Test A: Center-panned 1050 Hz vocal wave (L == +s, R == +s)
        val centerSamples = ShortArray(totalFrames * 2)
        for (f in 0 until totalFrames) {
            val s = (amp * sin(2.0 * PI * 1050.0 * f / sampleRate)).roundToInt().toShort()
            centerSamples[f * 2] = s
            centerSamples[f * 2 + 1] = s
        }
        val centerInputRms = rmsMid(centerSamples, totalFrames / 2, totalFrames)
        processor.processPcm16InPlace(centerSamples, centerSamples.size)
        val centerOutputRms = rmsMid(centerSamples, totalFrames / 2, totalFrames)
        assertTrue(
            "Expected center vocal RMS ratio < 0.30, got ${centerOutputRms / centerInputRms}",
            centerOutputRms / centerInputRms < 0.30,
        )

        // Test B: Pure stereo Side 800 Hz BGM/SFX wave (L == +s, R == -s)
        processor.configureForTest(sampleRateHz = sampleRate, channelCount = 2)
        processor.updateControl(speechActive = true, keepBgmSfx = true, duckedVocalGain = 0.10f)
        val sideSamples = ShortArray(totalFrames * 2)
        for (f in 0 until totalFrames) {
            val s = (amp * sin(2.0 * PI * 800.0 * f / sampleRate)).roundToInt()
            sideSamples[f * 2] = s.toShort()
            sideSamples[f * 2 + 1] = (-s).toShort()
        }
        val sideInputRms = rmsSide(sideSamples, totalFrames / 2, totalFrames)
        processor.processPcm16InPlace(sideSamples, sideSamples.size)
        val sideOutputRms = rmsSide(sideSamples, totalFrames / 2, totalFrames)
        assertTrue(
            "Expected stereo Side BGM RMS ratio > 0.85, got ${sideOutputRms / sideInputRms}",
            sideOutputRms / sideInputRms > 0.85,
        )

        // Test C: Reset restores 100% passthrough
        processor.resetControlState()
        val passthroughOriginal = ShortArray(200) { idx -> ((idx * 137) % 10_000).toShort() }
        val passthroughProcessed = passthroughOriginal.copyOf()
        processor.processPcm16InPlace(passthroughProcessed, passthroughProcessed.size)
        assertArrayEquals(passthroughOriginal, passthroughProcessed)
    }

    @Test
    fun preferences_defaultOffAndPerMovieRoundTrip() {
        val defaults = HsAiMovieSettings()
        assertFalse(defaults.dubEnabled)
        assertFalse(defaults.subVisible)
        assertFalse(defaults.isActive)
        assertTrue(defaults.duckingEnabled)
        assertEquals(60, defaults.originalVolumePercent)
        assertEquals(HsAiEmotionMode.OFF, defaults.emotionMode)
        assertEquals("vieneu_thucdoan", HsAiDefaultVoices.sanitizeVoiceId("auto_multi"))
        assertTrue(HsAiDefaultVoices.builtinList.none { it.id == "auto_multi" })

        val custom = HsAiMovieSettings(
            dubEnabled = true,
            subVisible = true,
            duckingEnabled = true,
            originalVolumePercent = 35,
            neonText = false,
            maskHardsubBox = false,
            voiceId = "piper_ngocngan",
            emotionMode = HsAiEmotionMode.FULL,
            sourceMode = HsAiSourceMode.OCR,
            selectedTrackUrl = "https://sub.example.com/vi.vtt",
            customFileUri = "content://subs/123",
            customFileName = "custom.srt",
            syncDelayMs = -450L,
        )
        val encoded = HsAiDubPreferences.encodeMovieSettings(custom)
        val decoded = HsAiDubPreferences.decodeMovieSettings(encoded)
        assertEquals(custom, decoded)
        assertTrue(decoded.isActive)

        val migratedLegacy = HsAiDubPreferences.decodeMovieSettings(
            """{"dubEnabled":true,"voiceId":"auto_multi","keepBgmSfx":false,"originalVolumePercent":40}"""
        )
        assertEquals("", migratedLegacy.voiceId)
        assertFalse(migratedLegacy.duckingEnabled)
        assertEquals(40, migratedLegacy.originalVolumePercent)
        assertEquals(HsAiEmotionMode.OFF, migratedLegacy.emotionMode)

        assertEquals(
            HsAiDubPreferences.DEFAULT_SERVER_URL,
            HsAiDubPreferences.normalizeServerUrl("   "),
        )
        assertEquals(
            "https://my-space.hf.space",
            HsAiDubPreferences.normalizeServerUrl("my-space.hf.space/"),
        )
    }

    @Test
    fun textSanitizer_stripsColorfulEmojisAndPreservesVietnamese() {
        val sample = "\uD83C\uDF99\uFE0F\uD83D\uDD25 Ngọc Huyền \u26A0\uFE0F Đã sẵn sàng \u2705"
        assertEquals("Ngọc Huyền Đã sẵn sàng", HsAiTextSanitizer.stripEmojis(sample))
        assertTrue(HsAiDefaultVoices.builtinList.all { v ->
            v.label == HsAiTextSanitizer.stripEmojis(v.label) &&
                v.description == HsAiTextSanitizer.stripEmojis(v.description)
        })
        val firstVoice = HsAiDefaultVoices.builtinList.firstOrNull()
        assertTrue(firstVoice != null && firstVoice.id == "vieneu_thucdoan" && firstVoice.providerBadge() == "VieNeu")
        assertTrue(HsAiDefaultVoices.builtinList.none { it.id.startsWith("gemini_") || it.id.startsWith("gcloud_") })
    }

    @Test
    fun narrationController_handlesSilentIntroAndBatchBoundaryDuplicates() {
        // 1. 0-cue intro music when readyUntilSec covers ahead must NOT hold playback even if preparing
        assertFalse(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = true,
                readyUntilSec = 14.0,
                effectiveSec = 2.0,
                cues = emptyList(),
                hasCachedAudio = { false },
            ),
        )
        // Startup with readyUntilSec == 0 must hold playback
        assertTrue(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = true,
                readyUntilSec = 0.0,
                effectiveSec = 0.0,
                cues = emptyList(),
                hasCachedAudio = { false },
            ),
        )

        // 2. Cue extending across HLS batch boundary updates existing cue & keeps played status
        val cueA = HsAiSubtitleCue(
            index = 1,
            startSec = 10.0,
            endSec = 12.0,
            textVi = "Xin chào!",
            audioReady = true,
            audioUrl = "/api/audio/abc.mp3",
        )
        val cuesList = mutableListOf(cueA)
        val played = hashSetOf(HsAiNarrationController.companionCueIdentityKey(cueA))

        val cueAExtended = cueA.copy(endSec = 13.8)
        HsAiNarrationController.mergeIncomingCuesInto(cuesList, listOf(cueAExtended), played)
        assertEquals(1, cuesList.size)
        assertEquals(13.8, cuesList[0].endSec, 0.01)
        assertTrue(played.contains(HsAiNarrationController.companionCueIdentityKey(cuesList[0])))

        // 3. Back-to-back duplicate audioUrl or text is detected
        assertTrue(
            HsAiNarrationController.isDuplicateBackToBackCue(
                cue = cueA.copy(startSec = 12.2, endSec = 14.0),
                lastSpokenAudioUrl = "/api/audio/abc.mp3",
                lastSpokenNormText = "xin chào",
                lastSpokenEndSec = 12.0,
            ),
        )
        assertFalse(
            HsAiNarrationController.isDuplicateBackToBackCue(
                cue = HsAiSubtitleCue(
                    index = 2,
                    startSec = 15.0,
                    endSec = 17.0,
                    textVi = "Câu thoại tiếp theo",
                    audioReady = true,
                    audioUrl = "/api/audio/def.mp3",
                ),
                lastSpokenAudioUrl = "/api/audio/abc.mp3",
                lastSpokenNormText = "xin chào",
                lastSpokenEndSec = 12.0,
            ),
        )
    }

    private fun rmsMid(samples: ShortArray, startFrame: Int, endFrame: Int): Double {
        var sumSq = 0.0
        val count = (endFrame - startFrame).coerceAtLeast(1)
        for (f in startFrame until endFrame) {
            val mid = 0.5 * (samples[f * 2] + samples[f * 2 + 1])
            sumSq += mid * mid
        }
        return sqrt(sumSq / count)
    }

    private fun rmsSide(samples: ShortArray, startFrame: Int, endFrame: Int): Double {
        var sumSq = 0.0
        val count = (endFrame - startFrame).coerceAtLeast(1)
        for (f in startFrame until endFrame) {
            val side = 0.5 * (samples[f * 2] - samples[f * 2 + 1])
            sumSq += side * side
        }
        return sqrt(sumSq / count)
    }
}

