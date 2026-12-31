package com.lagradost.cloudstream3.hs.aidub

import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.hs.providers.HsEmbedPlayback
import com.lagradost.cloudstream3.hs.providers.KKPhimHlsSanitizer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        assertEquals("auto_multi", HsAiDefaultVoices.sanitizeVoiceId("auto_multi"))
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
            ocrRegionMode = HsAiOcrRegionMode.BOTTOM,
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
        assertEquals("auto_multi", migratedLegacy.voiceId)
        assertFalse(migratedLegacy.duckingEnabled)
        assertEquals(40, migratedLegacy.originalVolumePercent)
        assertEquals(HsAiEmotionMode.OFF, migratedLegacy.emotionMode)
        assertEquals(HsAiOcrRegionMode.AUTO, migratedLegacy.ocrRegionMode)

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
        val starredDefault = HsAiVoiceOption(
            id = "vieneu_cv08",
            label = "CV08",
            provider = "vieneu_onnx",
            isStarred = true,
            isDefault = true,
        )
        assertEquals("★ CV08 (VieNeu) • Mặc định", starredDefault.formattedTitle())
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
        // Connecting before session arrives must hold playback immediately
        assertTrue(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = false,
                isComplete = false,
                isServerPreparing = true,
                readyUntilSec = 0.0,
                effectiveSec = 0.0,
                cues = emptyList(),
                hasCachedAudio = { false },
                isConnecting = true,
            ),
        )
        // Upcoming cue at t=2.4s whose audio file is not yet downloaded locally must hold playback even when server readyUntilSec=14.0
        val pendingFirstCue = HsAiSubtitleCue(
            index = 0,
            startSec = 2.4,
            endSec = 4.5,
            textVi = "Xin chào!",
            audioReady = true,
            audioUrl = "/api/audio/first.mp3",
        )
        assertTrue(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = true,
                readyUntilSec = 14.0,
                effectiveSec = 0.0,
                cues = listOf(pendingFirstCue),
                hasCachedAudio = { false },
            ),
        )
        // Once local audio file for that cue finishes downloading, release hold immediately for auto-play
        assertFalse(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = true,
                readyUntilSec = 14.0,
                effectiveSec = 0.0,
                cues = listOf(pendingFirstCue),
                hasCachedAudio = { true },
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
        assertEquals(0.20, HsAiNarrationController.MAX_PRE_SHIFT_SEC, 0.0001)
    }

    @Test
    fun narrationController_releasesBufferHoldAtEpisodeEndAndHoldsMidEpisode() {
        // End-of-episode: readyUntilSec covers up to totalDurationSec even when isComplete=false
        assertFalse(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = false,
                readyUntilSec = 1369.96,
                effectiveSec = 1367.7,
                cues = emptyList(),
                hasCachedAudio = { false },
                isCurrentlyHolding = true,
                totalDurationSec = 1369.96,
            ),
        )
        // Very tail (within 0.5s of end) releases hold immediately
        assertFalse(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = true,
                readyUntilSec = 1369.55,
                effectiveSec = 1369.55,
                cues = emptyList(),
                hasCachedAudio = { false },
                isCurrentlyHolding = true,
                totalDurationSec = 1369.96,
            ),
        )
        // Mid-episode preparing with only 1.0s buffer MUST still hold playback
        assertTrue(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = true,
                readyUntilSec = 101.0,
                effectiveSec = 100.0,
                cues = emptyList(),
                hasCachedAudio = { false },
                isCurrentlyHolding = true,
                totalDurationSec = 1369.96,
            ),
        )
    }

    @Test
    fun narrationController_adaptiveSpeedCueIdAnd20MinuteMultiSpeakerStressTest() {
        // 1. cueId identity key and merge preservation
        val c1 = HsAiSubtitleCue(
            index = 1,
            startSec = 5.0,
            endSec = 6.2,
            textVi = "Khoan đã!",
            audioReady = true,
            audioUrl = "/api/audio/k1.mp3",
            cueId = "c_101",
            audioDurationSec = 1.4,
            recommendedRate = 1.18f,
        )
        assertEquals("c_101", HsAiNarrationController.companionCueIdentityKey(c1))
        val target = mutableListOf(c1)
        val playedSet = hashSetOf("c_101")
        HsAiNarrationController.mergeIncomingCuesInto(
            target,
            listOf(c1.copy(endSec = 7.4, audioDurationSec = 0.0, recommendedRate = 1.0f)),
            playedSet,
        )
        assertEquals(1, target.size)
        assertEquals("c_101", target[0].cueId)
        assertEquals(7.4, target[0].endSec, 0.01)
        assertEquals(1.4, target[0].audioDurationSec, 0.01)
        assertEquals(1.18f, target[0].recommendedRate, 0.01f)
        assertTrue(playedSet.contains("c_101"))

        // 2. Unit checks for computeAdaptiveDubSpeed & computeCueTriggerStart
        val tightList = listOf(
            HsAiSubtitleCue(1, 10.0, 11.1, "Đi mau lên!", audioReady = true, audioUrl = "/a1.mp3", cueId = "t1", audioDurationSec = 1.45),
            HsAiSubtitleCue(2, 11.2, 12.2, "Không kịp rồi!", audioReady = true, audioUrl = "/a2.mp3", cueId = "t2", audioDurationSec = 1.35),
            HsAiSubtitleCue(3, 12.3, 13.4, "Chạy hướng này!", audioReady = true, audioUrl = "/a3.mp3", cueId = "t3", audioDurationSec = 1.40),
        )
        val tightSpeed = HsAiNarrationController.computeAdaptiveDubSpeed(
            cues = tightList,
            cueIdx = 0,
            cue = tightList[0],
            clipDurSec = 1.45,
            currentVideoSec = 10.0,
            backlogQueueSize = 0,
            baseVideoSpeed = 1.0f,
        )
        assertTrue("Expected tight multi-speaker speed in 1.20..1.42, got $tightSpeed", tightSpeed in 1.20f..1.42f)

        val preTrigger = HsAiNarrationController.computeCueTriggerStart(tightList, 0, tightList[0])
        assertEquals(9.80, preTrigger, 0.01)

        val calmList = listOf(
            HsAiSubtitleCue(1, 20.0, 22.8, "Hôm nay trời rất đẹp.", audioReady = true, audioUrl = "/c1.mp3", cueId = "m1", audioDurationSec = 2.0),
            HsAiSubtitleCue(2, 26.0, 29.0, "Chúng ta đi dạo nhé.", audioReady = true, audioUrl = "/c2.mp3", cueId = "m2", audioDurationSec = 2.1),
        )
        val calmSpeed = HsAiNarrationController.computeAdaptiveDubSpeed(
            cues = calmList,
            cueIdx = 0,
            cue = calmList[0],
            clipDurSec = 2.0,
            currentVideoSec = 20.0,
            backlogQueueSize = 0,
            baseVideoSpeed = 1.0f,
        )
        assertEquals(1.0f, calmSpeed, 0.01f)

        // Catch-up tier escalation
        val backlogSpeed = HsAiNarrationController.computeAdaptiveDubSpeed(
            cues = tightList,
            cueIdx = 0,
            cue = tightList[0],
            clipDurSec = 1.8,
            currentVideoSec = 15.0,
            backlogQueueSize = 6,
            baseVideoSpeed = 1.0f,
        )
        assertTrue("Expected catch-up speed in 1.45..1.58, got $backlogSpeed", backlogSpeed in 1.45f..1.58f)

        // 3. 20-minute (1200s, 15,000 ticks @ 80ms) multi-speaker virtual-clock stress simulation
        val timelineCues = ArrayList<HsAiSubtitleCue>()
        var cursorSec = 2.0
        var idxCounter = 1
        val calmIndices = HashSet<Int>()

        // Phase A (0..300s): Calm monologue
        while (cursorSec < 292.0) {
            val dur = 2.4 + (idxCounter % 3) * 0.3
            val audioDur = dur - 0.35
            val id = idxCounter++
            calmIndices.add(id)
            timelineCues += HsAiSubtitleCue(
                index = id,
                startSec = cursorSec,
                endSec = cursorSec + dur,
                textVi = "Lời dẫn bình tĩnh câu số $id trong đoạn mở đầu.",
                audioReady = true,
                audioUrl = "/api/audio/sim_$id.mp3",
                cueId = "sim_$id",
                audioDurationSec = audioDur,
            )
            cursorSec += dur + 1.4 + (idxCounter % 2) * 0.6
        }

        // Phase B (300..480s): 180s nonstop 4-speaker rapid argument
        cursorSec = 300.0
        while (cursorSec < 478.0) {
            val slotDur = 1.15 + (idxCounter % 4) * 0.15
            val audioDur = slotDur * (1.12 + (idxCounter % 3) * 0.08)
            val id = idxCounter++
            timelineCues += HsAiSubtitleCue(
                index = id,
                startSec = cursorSec,
                endSec = cursorSec + slotDur,
                textVi = "Người ${1 + (id % 4)} phản bác nhanh ý $id!",
                audioReady = true,
                audioUrl = "/api/audio/sim_$id.mp3",
                cueId = "sim_$id",
                audioDurationSec = audioDur,
            )
            cursorSec += slotDur + 0.06 + (idxCounter % 3) * 0.04
        }

        // Phase C (480..720s): Dual-line hardsubs with comfortable + tight transitions
        cursorSec = 482.0
        while (cursorSec < 716.0) {
            val slotDur = 2.1 + (idxCounter % 3) * 0.35
            val audioDur = slotDur * 1.05
            val id = idxCounter++
            timelineCues += HsAiSubtitleCue(
                index = id,
                startSec = cursorSec,
                endSec = cursorSec + slotDur,
                textVi = "Dòng trên đối đáp, dòng dưới giải thích $id.",
                audioReady = true,
                audioUrl = "/api/audio/sim_$id.mp3",
                cueId = "sim_$id",
                audioDurationSec = audioDur,
            )
            cursorSec += slotDur + if (idxCounter % 2 == 0) 0.15 else 0.75
        }

        // Phase D (720..960s): 5-speaker rapid bursts alternating with short pauses
        cursorSec = 720.0
        while (cursorSec < 956.0) {
            for (burst in 0 until 5) {
                if (cursorSec >= 956.0) break
                val slotDur = 1.05 + (burst % 2) * 0.20
                val audioDur = slotDur * 1.22
                val id = idxCounter++
                timelineCues += HsAiSubtitleCue(
                    index = id,
                    startSec = cursorSec,
                    endSec = cursorSec + slotDur,
                    textVi = "Nhân vật ${burst + 1} hô lớn $id!",
                    audioReady = true,
                    audioUrl = "/api/audio/sim_$id.mp3",
                    cueId = "sim_$id",
                    audioDurationSec = audioDur,
                )
                cursorSec += slotDur + 0.05
            }
            cursorSec += 1.2
        }

        // Phase E (960..1200s): Calm outro + cues across seek points
        cursorSec = 962.0
        while (cursorSec < 1192.0) {
            val dur = 2.6
            val audioDur = 2.2
            val id = idxCounter++
            calmIndices.add(id)
            timelineCues += HsAiSubtitleCue(
                index = id,
                startSec = cursorSec,
                endSec = cursorSec + dur,
                textVi = "Kết thúc bình ổn đoạn $id.",
                audioReady = true,
                audioUrl = "/api/audio/sim_$id.mp3",
                cueId = "sim_$id",
                audioDurationSec = audioDur,
            )
            cursorSec += dur + 1.5
        }

        val simCues = mutableListOf<HsAiSubtitleCue>()
        val simPlayed = HashSet<String>()
        val spokenCounts = HashMap<String, Int>()
        val startLags = ArrayList<Double>()
        val calmSpeeds = ArrayList<Float>()
        var lastUrl: String? = null
        var lastNorm = ""
        var lastEnd = -1.0
        var activeSpeakingUntil = -1.0
        var nextPushIdx = 0
        var lastExtensionCueId = ""

        val tickSec = 0.08
        for (tick in 0 until 15_000) {
            val nowSec = tick * tickSec
            // Simulate seek at tick 12_500 (t=1000s -> jump to t=1020s)
            val effectiveSec = if (tick >= 12_500) nowSec + 20.0 else nowSec
            if (tick == 12_500) {
                activeSpeakingUntil = -1.0
                simPlayed.clear()
                timelineCues.forEach { c ->
                    if (c.endSec <= effectiveSec - 0.5) {
                        simPlayed.add(HsAiNarrationController.companionCueIdentityKey(c))
                    }
                }
            }

            // Stream cues incrementally and test cueId boundary extension
            while (nextPushIdx < timelineCues.size && timelineCues[nextPushIdx].startSec <= effectiveSec + 30.0) {
                val c = timelineCues[nextPushIdx++]
                HsAiNarrationController.mergeIncomingCuesInto(simCues, listOf(c.copy(endSec = c.endSec - 0.1)), simPlayed)
                if (c.cueId != lastExtensionCueId) {
                    lastExtensionCueId = c.cueId
                    HsAiNarrationController.mergeIncomingCuesInto(simCues, listOf(c), simPlayed)
                }
            }

            if (effectiveSec < activeSpeakingUntil) continue

            for (i in simCues.indices) {
                val c = simCues[i]
                val key = HsAiNarrationController.companionCueIdentityKey(c)
                if (simPlayed.contains(key)) continue
                val trigger = if (c.startSec <= effectiveSec) {
                    c.startSec
                } else if ((c.startSec - effectiveSec) <= HsAiNarrationController.MAX_PRE_SHIFT_SEC + 0.05) {
                    HsAiNarrationController.computeCueTriggerStart(simCues, i, c)
                } else {
                    Double.POSITIVE_INFINITY
                }
                if (trigger > effectiveSec) continue

                if (HsAiNarrationController.isDuplicateBackToBackCue(c, lastUrl, lastNorm, lastEnd)) {
                    simPlayed.add(key)
                    continue
                }
                val backlogCount = simCues.count { other ->
                    other !== c &&
                        !simPlayed.contains(HsAiNarrationController.companionCueIdentityKey(other)) &&
                        other.startSec <= effectiveSec
                }
                val speed = HsAiNarrationController.computeAdaptiveDubSpeed(
                    cues = simCues,
                    cueIdx = i,
                    cue = c,
                    clipDurSec = c.audioDurationSec,
                    currentVideoSec = effectiveSec,
                    backlogQueueSize = backlogCount,
                    baseVideoSpeed = 1.0f,
                )
                simPlayed.add(key)
                spokenCounts[key] = (spokenCounts[key] ?: 0) + 1
                startLags += maxOf(0.0, effectiveSec - c.startSec)
                if (calmIndices.contains(c.index)) {
                    calmSpeeds += speed
                }
                lastUrl = c.audioUrl
                lastNorm = HsAiNarrationController.normalizeSubtitleForDedup(c.textVi)
                lastEnd = c.endSec
                activeSpeakingUntil = effectiveSec + (c.audioDurationSec / speed)
                break
            }
        }

        val expectedSpoken = timelineCues.filter { c ->
            // Exclude cues skipped during the 1000..1020s forward seek
            !(c.startSec >= 1000.0 && c.endSec <= 1019.5) && c.startSec <= 1198.0
        }
        val droppedCues = expectedSpoken.count { (spokenCounts[it.cueId] ?: 0) == 0 }
        val duplicateCues = spokenCounts.values.count { it > 1 }
        val sortedLags = startLags.sorted()
        val maxStartLagSec = sortedLags.lastOrNull() ?: 0.0
        val p95StartLagSec = if (sortedLags.isNotEmpty()) sortedLags[((sortedLags.size - 1) * 0.95).toInt()] else 0.0
        val calmAvgSpeed = if (calmSpeeds.isNotEmpty()) calmSpeeds.sum() / calmSpeeds.size else 1.0f

        assertEquals("Expected 0 dropped cues in 20m stress sim", 0, droppedCues)
        assertEquals("Expected 0 duplicate cues in 20m stress sim", 0, duplicateCues)
        assertTrue("Expected maxStartLagSec <= 0.85, got $maxStartLagSec", maxStartLagSec <= 0.85)
        assertTrue("Expected p95StartLagSec <= 0.35, got $p95StartLagSec", p95StartLagSec <= 0.35)
        assertTrue("Expected calm avgSpeed <= 1.06f, got $calmAvgSpeed", calmAvgSpeed <= 1.06f)
    }

    @Test
    fun hlsTimeMapper_preventsProgressivePtsDriftAcrossContinuousAndSeekedPlayback() {
        // Build a 200-segment playlist matching KKPhim's 3.00s #EXTINF vs 3.125s real TS PTS (+4.167% drift/seg)
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n")
        for (i in 0 until 62) {
            sb.append("#EXTINF:3.0,\nseg_$i.ts\n")
        }
        sb.append("#EXT-X-DISCONTINUITY\n#EXTINF:3.84,\nconvertv9/seg_62.ts\n#EXT-X-DISCONTINUITY\n")
        for (i in 63 until 200) {
            sb.append("#EXTINF:3.0,\nseg_$i.ts\n")
        }
        sb.append("#EXT-X-ENDLIST\n")

        val mapper = HsAiHlsTimeMapper()
        mapper.setPlaylist(sb.toString())
        assertTrue(mapper.hasPlaylist())

        // Verify TS PTS parser handles disguised PNG prefix + 90kHz video PTS
        val tsPkt1 = buildSyntheticTsPacket(ptsSec = 50.60)
        val tsPkt2 = buildSyntheticTsPacket(ptsSec = 53.64)
        val pngHeader = ByteArray(12).apply {
            this[0] = 0x89.toByte()
            this[1] = 'P'.code.toByte()
            this[2] = 'N'.code.toByte()
            this[3] = 'G'.code.toByte()
        }
        val combined = pngHeader + tsPkt1 + tsPkt2
        val parsedSpan = HsAiHlsTimeMapper.parseTsSegmentPtsSpan(combined)
        assertTrue(parsedSpan != null)
        assertEquals(50.60, parsedSpan!!.pts0, 0.002)
        assertEquals(53.64, parsedSpan.ptsEnd, 0.002)

        // Simulate ExoPlayer starting at seg_0 (m0=0.0, pts0=1.48) and progressing to seg_50 (m0=150.0, pts0=1.48 + 50*3.125 = 157.73)
        mapper.recordSegmentPtsFromBytes(
            "https://cdn.example.com/hls/seg_0.ts",
            buildSyntheticTsPacket(1.48) + buildSyntheticTsPacket(4.565),
        )
        mapper.onExoMediaChunkLoaded("https://cdn.example.com/hls/seg_0.ts", 0L)
        mapper.ingestServerSyncAnchors(
            listOf(
                HsAiHlsSyncAnchor(idx = 50, cc = 0, m0 = 150.0, m1 = 153.0, pts0 = 157.73, dur = 3.125),
                HsAiHlsSyncAnchor(idx = 51, cc = 0, m0 = 153.0, m1 = 156.0, pts0 = 160.855, dur = 3.125),
            ),
        )
        // ExoPlayer currentPosition at start of seg_50 is 157.73 - 1.48 = 156.25s (6.25s ahead of m0=150.0s!)
        val mappedAt50 = mapper.mapPlayerTimeToCueTime(156.25)
        assertEquals(150.0, mappedAt50, 0.05)
        // Mid-segment at 156.25 + 1.5625 = 157.8125s -> maps to m0 + 1.50 = 151.50s!
        assertEquals(151.5, mapper.mapPlayerTimeToCueTime(157.8125), 0.05)

        // Cross discontinuity into cc=2 (seg_63, m0=189.84, pts0=198.36) and drift further to seg_180 (m0=540.84, pts0=198.36 + 117*3.125 = 563.985)
        mapper.onExoMediaChunkLoaded("https://cdn.example.com/hls/seg_63.ts", 189_840L)
        mapper.ingestServerSyncAnchors(
            listOf(
                HsAiHlsSyncAnchor(idx = 63, cc = 2, m0 = 189.84, m1 = 192.84, pts0 = 198.36, dur = 3.125),
                HsAiHlsSyncAnchor(idx = 180, cc = 2, m0 = 540.84, m1 = 543.84, pts0 = 563.985, dur = 3.125),
                HsAiHlsSyncAnchor(idx = 181, cc = 2, m0 = 543.84, m1 = 546.84, pts0 = 567.110, dur = 3.125),
            ),
        )
        // ExoPlayer currentPosition at seg_180 is 189.84 + (563.985 - 198.36) = 555.465s (+14.625s ahead of m0!)
        assertEquals(540.84, mapper.mapPlayerTimeToCueTime(555.465), 0.06)

        // Simulate user seeking to seg_180 (m0=540.84): ExoPlayer resets TimestampAdjuster to 540.84 at seg_180
        mapper.onExoSeek()
        mapper.onExoMediaChunkLoaded("https://cdn.example.com/hls/seg_180.ts", 540_840L)
        assertEquals(540.84, mapper.mapPlayerTimeToCueTime(540.84), 0.05)
        assertEquals(543.84, mapper.mapPlayerTimeToCueTime(543.965), 0.05)

        // Verify in-buffer seek (e.g. -10s rewind inside ExoPlayer's 30s back-buffer) preserves anchors
        mapper.ingestServerSyncAnchors(
            listOf(
                HsAiHlsSyncAnchor(idx = 182, cc = 2, m0 = 546.84, m1 = 549.84, pts0 = 570.235, dur = 3.125),
            ),
        )
        // Advance to seg_181 (543.965..547.090) and load seg_181 then seek back inside buffer to 541.5s
        mapper.onExoMediaChunkLoaded("https://cdn.example.com/hls/seg_181.ts", 543_840L)
        mapper.onExoSeek(541_500L)
        assertEquals(541.47, mapper.mapPlayerTimeToCueTime(541.5), 0.08)
        // Contiguous next load (seg_182) after in-buffer seek must NOT overwrite tsOffset
        mapper.onExoMediaChunkLoaded("https://cdn.example.com/hls/seg_182.ts", 546_840L)
        assertEquals(546.84, mapper.mapPlayerTimeToCueTime(547.09), 0.08)

        // Verify HsEmbedPlayback parses optional 6th mappedPositionMs field cleanly and treats -1 as null
        val webPoll = HsEmbedPlayback.parseVideoState("\"555465,1396000,0,0,0,540840\"")
        assertTrue(webPoll != null)
        assertEquals(555465L, webPoll!!.positionMs)
        assertEquals(540840L, webPoll.mappedPositionMs)

        val unmappedWebPoll = HsEmbedPlayback.parseVideoState("\"555465,1396000,0,0,0,-1\"")
        assertTrue(unmappedWebPoll != null)
        assertEquals(null, unmappedWebPoll!!.mappedPositionMs)
    }

    @Test
    fun hlsTimeMapper_disambiguatesOverlappingDiscontinuityAnchorsAndServerFallback() {
        // Real KKPhim jrfCgn06 scenario: cc=0 seg_61 drifts to p0=184.40..186.36 while cc=3 convertv9/seg_63
        // anchors at p0=182.60..185.68 (overlapping p0..p1!).
        val sb = StringBuilder("#EXTM3U\n#EXT-X-VERSION:3\n")
        for (i in 0 until 62) sb.append("#EXTINF:3.0,\nseg_$i.ts\n")
        sb.append("#EXT-X-DISCONTINUITY\n#EXTINF:3.84,\nconvertv9/seg_62.ts\n")
        sb.append("#EXT-X-DISCONTINUITY\n#EXT-X-DISCONTINUITY\n#EXTINF:3.0,\nconvertv9/seg_63.ts\n")
        sb.append("#EXT-X-ENDLIST\n")

        val mapper = HsAiHlsTimeMapper()
        mapper.setPlaylist(sb.toString())
        mapper.ingestServerSyncAnchors(
            listOf(
                HsAiHlsSyncAnchor(idx = 0, cc = 0, m0 = 0.0, m1 = 3.0, pts0 = 1.48, dur = 3.12),
                HsAiHlsSyncAnchor(idx = 59, cc = 0, m0 = 177.0, m1 = 180.0, pts0 = 185.56, dur = 3.12),
                HsAiHlsSyncAnchor(idx = 60, cc = 0, m0 = 180.0, m1 = 183.0, pts0 = 188.68, dur = 3.12),
                HsAiHlsSyncAnchor(idx = 61, cc = 0, m0 = 183.0, m1 = 186.0, pts0 = 191.80, dur = 3.12),
                HsAiHlsSyncAnchor(idx = 62, cc = 1, m0 = 186.0, m1 = 189.84, pts0 = 1.48, dur = 3.96),
                HsAiHlsSyncAnchor(idx = 63, cc = 3, m0 = 189.84, m1 = 192.84, pts0 = 1.48, dur = 3.08),
            ),
        )
        // Server-only fallback (no ExoPlayer chunk loads yet) must already build anchors from server pts0
        assertEquals(178.5, mapper.mapPlayerTimeToCueTime(185.64), 0.1)
        // Continuous step into seg_60 (raw=187.20..190.32 overlapping seg_62 raw=186.0..189.96)
        assertEquals(181.5, mapper.mapPlayerTimeToCueTime(188.76), 0.1)
        // Continuous step into overlapping seg_61 (raw=190.32..193.44 vs seg_63 raw=189.84..192.92):
        // must stay in seg_61 (~183.0..186.0) rather than jumping +6.8s ahead to seg_63!
        val mappedSeg61 = mapper.mapPlayerTimeToCueTime(190.80)
        assertTrue("Expected seg_61 range (<186.5), got $mappedSeg61", mappedSeg61 < 186.5)

        // Crossing into seg_62 causes raw player position to dip (193.44 -> 186.0) while mapped cue time stays ~186.0:
        // must NOT trigger a false seek jump!
        assertFalse(
            HsAiNarrationController.shouldTreatAsSeekJump(
                rawSec = 186.0,
                lastRawSec = 193.44,
                mappedSec = 186.0,
                lastMappedSec = 185.95,
                hasHlsMap = true,
            ),
        )
        // A real seek where both raw and mapped jump > 3s MUST still trigger seek reset
        assertTrue(
            HsAiNarrationController.shouldTreatAsSeekJump(
                rawSec = 300.0,
                lastRawSec = 186.0,
                mappedSec = 290.0,
                lastMappedSec = 186.0,
                hasHlsMap = true,
            ),
        )
    }

    @Test
    fun narrationController_filtersOcrHallucinationsAndHoldsOnSeek() {
        assertTrue(
            HsAiNarrationController.isHallucinatedOcrText(
                "Thì thì thì thì thật thật thật thật thật thật thật thật thật. Thế - Thì thì thì thế -, Anh thì thì thật thì thế thế thế.",
            ),
        )
        assertTrue(HsAiNarrationController.isHallucinatedOcrText("Hai là mang chú chúng thế thế thế."))
        assertTrue(HsAiNarrationController.isHallucinatedOcrText("-CNalY?!-Tư. UNDAL-E-"))
        assertTrue(
            HsAiNarrationController.isHallucinatedOcrText(
                "Bộ phim này do : i999.ai tài trợ và công bố. Sản phẩm: Nổ Hũ, Game Bài",
            ),
        )

        assertFalse(HsAiNarrationController.isHallucinatedOcrText("Hãy gặp Thiên Quỷ và đưa cái này."))
        assertFalse(HsAiNarrationController.isHallucinatedOcrText("Thì tôi đã nói thế rồi!"))
        assertFalse(HsAiNarrationController.isHallucinatedOcrText("Ừ."))
        assertFalse(HsAiNarrationController.isHallucinatedOcrText("Không không không, đừng lại đây!"))

        val oldCue = HsAiSubtitleCue(
            index = 1,
            startSec = 10.0,
            endSec = 14.0,
            textVi = "Xin chào",
            audioReady = true,
            audioUrl = "/api/audio/1.mp3",
        )
        // Seeking to 180s with no cue at 180s..188s and readyUntilSec=180s MUST hold both Vietsub-only and Dubbing
        assertTrue(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = false,
                subVisible = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = false,
                readyUntilSec = 180.0,
                effectiveSec = 180.0,
                cues = listOf(oldCue),
                hasCachedAudio = { true },
                isAwaitingSeek = true,
            ),
        )
        assertTrue(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                subVisible = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = false,
                readyUntilSec = 180.0,
                effectiveSec = 180.0,
                cues = listOf(oldCue),
                hasCachedAudio = { false },
                isAwaitingSeek = true,
            ),
        )
    }

    @Test
    fun narrationController_hybridNextEpisodePrewarmStagesAndPreemption() {
        assertEquals(
            HsAiNarrationController.PrewarmAllowance.NONE,
            HsAiNarrationController.shouldAllowNextEpisodePrewarm(
                isActive = false,
                isConnecting = false,
                isAwaitingSeek = false,
                isPausedByBuffer = false,
                isHostPlaying = true,
                foregroundHasSession = true,
                foregroundComplete = true,
                foregroundPreparing = false,
                foregroundReadyUntilSec = 300.0,
                foregroundEffectiveSec = 10.0,
                foregroundPendingAudioDownloads = 0,
                foregroundActiveHlsRelayJobs = 0,
            ),
        )
        assertEquals(
            HsAiNarrationController.PrewarmAllowance.NONE,
            HsAiNarrationController.shouldAllowNextEpisodePrewarm(
                isActive = true,
                isConnecting = false,
                isAwaitingSeek = false,
                isPausedByBuffer = true,
                isHostPlaying = true,
                foregroundHasSession = true,
                foregroundComplete = false,
                foregroundPreparing = false,
                foregroundReadyUntilSec = 150.0,
                foregroundEffectiveSec = 10.0,
                foregroundPendingAudioDownloads = 0,
                foregroundActiveHlsRelayJobs = 0,
            ),
        )
        assertEquals(
            HsAiNarrationController.PrewarmAllowance.NONE,
            HsAiNarrationController.shouldAllowNextEpisodePrewarm(
                isActive = true,
                isConnecting = false,
                isAwaitingSeek = false,
                isPausedByBuffer = false,
                isHostPlaying = false,
                foregroundHasSession = true,
                foregroundComplete = true,
                foregroundPreparing = false,
                foregroundReadyUntilSec = 300.0,
                foregroundEffectiveSec = 10.0,
                foregroundPendingAudioDownloads = 0,
                foregroundActiveHlsRelayJobs = 0,
            ),
        )
        assertEquals(
            HsAiNarrationController.PrewarmAllowance.NONE,
            HsAiNarrationController.shouldAllowNextEpisodePrewarm(
                isActive = true,
                isConnecting = false,
                isAwaitingSeek = false,
                isPausedByBuffer = false,
                isHostPlaying = true,
                foregroundHasSession = true,
                foregroundComplete = false,
                foregroundPreparing = true,
                foregroundReadyUntilSec = 84.0,
                foregroundEffectiveSec = 10.0,
                foregroundPendingAudioDownloads = 0,
                foregroundActiveHlsRelayJobs = 0,
            ),
        )
        assertEquals(
            HsAiNarrationController.PrewarmAllowance.STAGE1_HEAD,
            HsAiNarrationController.shouldAllowNextEpisodePrewarm(
                isActive = true,
                isConnecting = false,
                isAwaitingSeek = false,
                isPausedByBuffer = false,
                isHostPlaying = true,
                foregroundHasSession = true,
                foregroundComplete = false,
                foregroundPreparing = true,
                foregroundReadyUntilSec = 90.0,
                foregroundEffectiveSec = 10.0,
                foregroundPendingAudioDownloads = 1,
                foregroundActiveHlsRelayJobs = 0,
            ),
        )
        assertEquals(
            HsAiNarrationController.PrewarmAllowance.STAGE1_HEAD,
            HsAiNarrationController.shouldAllowNextEpisodePrewarm(
                isActive = true,
                isConnecting = false,
                isAwaitingSeek = false,
                isPausedByBuffer = false,
                isHostPlaying = true,
                foregroundHasSession = true,
                foregroundComplete = true,
                foregroundPreparing = false,
                foregroundReadyUntilSec = 120.0,
                foregroundEffectiveSec = 10.0,
                foregroundPendingAudioDownloads = 2,
                foregroundActiveHlsRelayJobs = 0,
            ),
        )
        assertEquals(
            HsAiNarrationController.PrewarmAllowance.STAGE2_FULL,
            HsAiNarrationController.shouldAllowNextEpisodePrewarm(
                isActive = true,
                isConnecting = false,
                isAwaitingSeek = false,
                isPausedByBuffer = false,
                isHostPlaying = true,
                foregroundHasSession = true,
                foregroundComplete = true,
                foregroundPreparing = false,
                foregroundReadyUntilSec = 120.0,
                foregroundEffectiveSec = 10.0,
                foregroundPendingAudioDownloads = 0,
                foregroundActiveHlsRelayJobs = 0,
            ),
        )
    }

    @Test
    fun narrationController_bufferHoldHysteresisPreventsMidPlaybackStutter() {
        val cue1 = HsAiSubtitleCue(
            index = 1,
            startSec = 100.4,
            endSec = 102.0,
            textVi = "Câu một",
            audioReady = true,
            audioUrl = "/api/audio/c1.mp3",
            cueId = "h1",
        )
        val cue2 = HsAiSubtitleCue(
            index = 2,
            startSec = 106.0,
            endSec = 108.0,
            textVi = "Câu hai ở xa",
            audioReady = true,
            audioUrl = "/api/audio/c2.mp3",
            cueId = "h2",
        )
        // 1. Actively playing at t=100.0s: cue2 at +6.0s uncached must NOT trigger pause while cue1 is cached
        assertFalse(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = false,
                readyUntilSec = 105.0,
                effectiveSec = 100.0,
                cues = listOf(cue1, cue2),
                hasCachedAudio = { it.cueId == "h1" },
                isCurrentlyHolding = false,
            ),
        )
        // 2. Actively playing at t=100.0s: imminent uncached cue at +1.4s MUST trigger pause
        val imminentCue = cue1.copy(startSec = 101.4, endSec = 103.0, cueId = "h_imm")
        assertTrue(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = false,
                readyUntilSec = 105.0,
                effectiveSec = 100.0,
                cues = listOf(imminentCue),
                hasCachedAudio = { false },
                isCurrentlyHolding = false,
            ),
        )
        // 3. Currently holding at t=100.0s: require up to 2 upcoming cues within 6.5s to be cached before resuming
        val runwayCue2 = cue2.copy(startSec = 103.8, endSec = 105.6, cueId = "h_r2")
        assertTrue(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = false,
                readyUntilSec = 110.0,
                effectiveSec = 100.0,
                cues = listOf(imminentCue, runwayCue2),
                hasCachedAudio = { it.cueId == "h_imm" },
                isCurrentlyHolding = true,
            ),
        )
        assertFalse(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = false,
                readyUntilSec = 110.0,
                effectiveSec = 100.0,
                cues = listOf(imminentCue, runwayCue2),
                hasCachedAudio = { true },
                isCurrentlyHolding = true,
            ),
        )
    }

    @Test
    fun segmentsResponse_expiredFlagMarksDeadServerSessionForRecovery() {
        val expired = HsAiSegmentsResponse.expired()
        assertTrue(expired.sessionExpired)
        assertFalse(expired.preparing)
        assertFalse(expired.complete)
    }

    @Test
    fun narrationController_preventsMidEpisodeWipeAndShortCueDrops() {
        // 1. Mid-episode hallucinated lines must NOT wipe an active episode session
        assertFalse(
            HsAiNarrationController.shouldTriggerPoisonedCacheRecovery(
                alreadyRecovered = false,
                existingCuesCount = 120,
                playedCuesCount = 40,
                cleanIncomingCount = 10,
                badHardsubCount = 3,
                totalIncomingCount = 13,
            ),
        )
        // Fresh poisoned cache (0 clean cues, all >= 3 incoming bad) CAN trigger once
        assertTrue(
            HsAiNarrationController.shouldTriggerPoisonedCacheRecovery(
                alreadyRecovered = false,
                existingCuesCount = 0,
                playedCuesCount = 0,
                cleanIncomingCount = 0,
                badHardsubCount = 3,
                totalIncomingCount = 3,
            ),
        )

        // 2. Short mid-sentence continuation cue (0.75s, 2.8s behind video) must NOT be skipped
        val c1 = HsAiSubtitleCue(index = 1, cueId = "s1", startSec = 10.0, endSec = 10.75, textVi = "thì điều quan trọng nhất", audioReady = true, audioUrl = "/api/audio/1.mp3")
        val c2 = HsAiSubtitleCue(index = 2, cueId = "s2", startSec = 10.8, endSec = 12.0, textVi = "là bảo vệ đồng đội", audioReady = true, audioUrl = "/api/audio/2.mp3")
        val c3 = HsAiSubtitleCue(index = 3, cueId = "s3", startSec = 12.1, endSec = 13.0, textVi = "và chiến thắng!", audioReady = true, audioUrl = "/api/audio/3.mp3")
        assertFalse(
            HsAiNarrationController.shouldSkipOverflowedDueCue(
                dueCues = listOf(0 to c1, 1 to c2, 2 to c3),
                cue = c1,
                effectiveSec = 13.55,
                isCachedReady = { true },
            ),
        )

        // 3. Only when backlog >= 4 ready cues AND well past tolerance (> end + 4.8 && > start + 6.2) should it skip
        val c4 = HsAiSubtitleCue(index = 4, cueId = "s4", startSec = 13.1, endSec = 14.5, textVi = "nhanh lên nào!", audioReady = true, audioUrl = "/api/audio/4.mp3")
        assertTrue(
            HsAiNarrationController.shouldSkipOverflowedDueCue(
                dueCues = listOf(0 to c1, 1 to c2, 2 to c3, 3 to c4),
                cue = c1,
                effectiveSec = 16.5,
                isCachedReady = { true },
            ),
        )
        assertEquals(8.5, HsAiNarrationController.MAX_DRIFT_SEC, 0.001)
    }

    @Test
    fun cloudAiDubSettings_roundTripsAndSanitizesLocalFileMode() {
        val local = HsAiMovieSettings(
            dubEnabled = true,
            subVisible = true,
            duckingEnabled = false,
            originalVolumePercent = 45,
            neonText = false,
            maskHardsubBox = true,
            voiceId = "auto_multi",
            multiMaleVoice = "cc_bv074",
            multiFemaleVoice = "cc_bv421",
            emotionMode = HsAiEmotionMode.MILD,
            sourceMode = HsAiSourceMode.FILE,
            ocrRegionMode = HsAiOcrRegionMode.HIGH,
            customFileUri = "content://local/sub.srt",
            customFileName = "sub.srt",
            syncDelayMs = 250L,
            updatedAtMs = 1_766_000_000_000L,
        )
        val encoded = HsAiDubSettingsRepository.encodeCloudPayload(local)
        assertTrue(encoded.contains(""""src":"auto""""))
        assertTrue(encoded.contains(""""explicit":true"""))
        assertFalse(encoded.contains("content://local"))

        val decoded = HsAiDubSettingsRepository.decodeCloudPayload(encoded)
        assertTrue(decoded != null)
        assertEquals(true, decoded!!.dubEnabled)
        assertEquals(true, decoded.subVisible)
        assertEquals(false, decoded.duckingEnabled)
        assertEquals(45, decoded.originalVolumePercent)
        assertEquals(false, decoded.neonText)
        assertEquals(true, decoded.maskHardsubBox)
        assertEquals("auto_multi", decoded.voiceId)
        assertEquals("cc_bv074", decoded.multiMaleVoice)
        assertEquals("cc_bv421", decoded.multiFemaleVoice)
        assertEquals(HsAiEmotionMode.MILD, decoded.emotionMode)
        assertEquals(HsAiSourceMode.AUTO, decoded.sourceMode)
        assertEquals(HsAiOcrRegionMode.HIGH, decoded.ocrRegionMode)
        assertEquals(250L, decoded.syncDelayMs)
        assertEquals(1_766_000_000_000L, decoded.updatedAtMs)

        // Newer cloud always wins; missing scoped local accepts cloud
        val olderLocal = decoded.copy(updatedAtMs = 1_765_999_000_000L)
        assertTrue(HsAiDubSettingsRepository.shouldApplyCloudSettings(decoded, olderLocal, hasScopedLocal = true))
        val newerLocal = decoded.copy(updatedAtMs = 1_766_000_010_000L)
        assertFalse(HsAiDubSettingsRepository.shouldApplyCloudSettings(decoded, newerLocal, hasScopedLocal = true))
        assertTrue(HsAiDubSettingsRepository.shouldApplyCloudSettings(olderLocal, newerLocal, hasScopedLocal = false))

        // Sibling fallback IDs match web convention
        val fallbacks = HsAiDubSettingsRepository.buildFallbackMovieIds("builtin://hs-stream/kkphim|dau-la-dai-luc")
        assertTrue(fallbacks.contains("builtin://hs-stream/nguonc|dau-la-dai-luc"))
        assertTrue(fallbacks.contains("builtin://hs-stream/vsmov|dau-la-dai-luc"))
        assertFalse(fallbacks.contains("builtin://hs-stream/kkphim|dau-la-dai-luc"))
    }

    @Test
    fun projectorPlayback_capsAdaptiveSpeedAndUsesTimeWindowedAudioDedup() {
        val c0 = HsAiSubtitleCue(
            index = 1,
            startSec = 10.0,
            endSec = 11.2,
            textVi = "Một câu thoại rất dài để kiểm tra giới hạn tốc độ đọc trên máy chiếu",
            audioReady = true,
            audioUrl = "/api/audio/same.mp3",
            audioDurationSec = 4.2,
        )
        val c1 = HsAiSubtitleCue(
            index = 2,
            startSec = 11.3,
            endSec = 12.2,
            textVi = "Câu tiếp theo",
            audioReady = true,
            audioUrl = "/api/audio/next.mp3",
            audioDurationSec = 1.5,
        )
        val cuesList = listOf(c0, c1)
        val projectorSpeed = HsAiNarrationController.computeAdaptiveDubSpeed(
            cues = cuesList,
            cueIdx = 0,
            cue = c0,
            clipDurSec = 4.2,
            currentVideoSec = 15.0,
            backlogQueueSize = 6,
            baseVideoSpeed = 1.0f,
            lowResourceDevice = true,
        )
        assertTrue("Expected projector speed <= 1.42f, got $projectorSpeed", projectorSpeed <= 1.42f)

        // Same audioUrl within 0.45s is deduplicated; >0.45s later is allowed (e.g. repeated short exclamation "Hả?")
        val repeatedLater = HsAiSubtitleCue(
            index = 3,
            startSec = 12.0,
            endSec = 12.8,
            textVi = "Hả?",
            audioReady = true,
            audioUrl = "/api/audio/same.mp3",
        )
        assertTrue(
            HsAiNarrationController.isDuplicateBackToBackCue(
                cue = c0.copy(startSec = 11.55),
                lastSpokenAudioUrl = "/api/audio/same.mp3",
                lastSpokenNormText = "khác",
                lastSpokenEndSec = 11.2,
            ),
        )
        assertFalse(
            HsAiNarrationController.isDuplicateBackToBackCue(
                cue = repeatedLater,
                lastSpokenAudioUrl = "/api/audio/same.mp3",
                lastSpokenNormText = "câu trước khác",
                lastSpokenEndSec = 11.2,
            ),
        )
    }

    @Test
    fun ocrTranslate_bufferHoldCoverageAndTikTokBadgeWorkAsExpected() {
        assertEquals(HsAiSourceMode.OCR_TRANSLATE, HsAiSourceMode.fromWire("ocr_translate"))
        assertEquals("ocr_translate", HsAiSourceMode.OCR_TRANSLATE.wireValue)

        val settings = HsAiMovieSettings(
            dubEnabled = true,
            subVisible = false,
            sourceMode = HsAiSourceMode.OCR_TRANSLATE,
            updatedAtMs = 1_766_000_123_000L,
        )
        val decodedLocal = HsAiDubPreferences.decodeMovieSettings(HsAiDubPreferences.encodeMovieSettings(settings))
        assertEquals(HsAiSourceMode.OCR_TRANSLATE, decodedLocal.sourceMode)
        assertTrue(decodedLocal.dubEnabled)
        assertFalse(decodedLocal.subVisible)

        val decodedCloud = HsAiDubSettingsRepository.decodeCloudPayload(
            HsAiDubSettingsRepository.encodeCloudPayload(settings),
        )
        assertEquals(HsAiSourceMode.OCR_TRANSLATE, decodedCloud?.sourceMode)

        // When no upcoming cue exists and coverage < effectiveSec + 2.4, hold MUST trigger even if !isServerPreparing
        assertTrue(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = false,
                readyUntilSec = 12.0,
                effectiveSec = 10.0,
                cues = emptyList(),
                hasCachedAudio = { false },
                isCurrentlyHolding = false,
            ),
        )
        assertFalse(
            HsAiNarrationController.shouldHoldPlaybackForBuffer(
                dubEnabled = true,
                hasSession = true,
                isComplete = false,
                isServerPreparing = false,
                readyUntilSec = 13.0,
                effectiveSec = 10.0,
                cues = emptyList(),
                hasCachedAudio = { false },
                isCurrentlyHolding = false,
            ),
        )

        val tiktokVoice = HsAiVoiceOption(id = "cc_bv074", label = "BV074", provider = "capcut_tts")
        assertEquals("TikTok", tiktokVoice.providerBadge())
    }

    @Test
    fun voiceSpeedSlider_roundTripsLocalAndCloudAndScalesCalmAndProjectorPlayback() {
        assertEquals(100, HsAiDubPreferences.sanitizeVoiceSpeedPercent(0))
        assertEquals(80, HsAiDubPreferences.sanitizeVoiceSpeedPercent(50))
        assertEquals(125, HsAiDubPreferences.sanitizeVoiceSpeedPercent(124))
        assertEquals(200, HsAiDubPreferences.sanitizeVoiceSpeedPercent(260))

        assertEquals("1.0x", HsAiDubPreferences.formatVoiceSpeedLabel(100))
        assertEquals("1.15x", HsAiDubPreferences.formatVoiceSpeedLabel(115))
        assertEquals("1.25x", HsAiDubPreferences.formatVoiceSpeedLabel(125))
        assertEquals("2.0x", HsAiDubPreferences.formatVoiceSpeedLabel(200))

        val settings = HsAiMovieSettings(
            dubEnabled = true,
            voiceSpeedPercent = 125,
            updatedAtMs = 1_766_000_555_000L,
        )
        assertEquals(1.25f, settings.voiceSpeedMultiplier, 0.001f)

        val decodedLocal = HsAiDubPreferences.decodeMovieSettings(HsAiDubPreferences.encodeMovieSettings(settings))
        assertEquals(125, decodedLocal.voiceSpeedPercent)

        val encodedCloud = HsAiDubSettingsRepository.encodeCloudPayload(settings)
        assertTrue(encodedCloud.contains(""""spd":125"""))
        val decodedCloud = HsAiDubSettingsRepository.decodeCloudPayload(encodedCloud)
        assertEquals(125, decodedCloud?.voiceSpeedPercent)

        val calmList = listOf(
            HsAiSubtitleCue(1, 20.0, 23.0, "Hôm nay trời rất đẹp.", audioReady = true, audioUrl = "/c1.mp3", cueId = "s1", audioDurationSec = 2.0),
            HsAiSubtitleCue(2, 27.0, 30.0, "Chúng ta đi dạo nhé.", audioReady = true, audioUrl = "/c2.mp3", cueId = "s2", audioDurationSec = 2.0),
        )
        assertEquals(
            1.25f,
            HsAiNarrationController.computeAdaptiveDubSpeed(
                cues = calmList,
                cueIdx = 0,
                cue = calmList[0],
                clipDurSec = 2.0,
                currentVideoSec = 20.0,
                userVoiceSpeed = 1.25f,
            ),
            0.01f,
        )
        assertEquals(
            0.85f,
            HsAiNarrationController.computeAdaptiveDubSpeed(
                cues = calmList,
                cueIdx = 0,
                cue = calmList[0],
                clipDurSec = 2.0,
                currentVideoSec = 20.0,
                userVoiceSpeed = 0.85f,
            ),
            0.01f,
        )
        assertEquals(
            1.55f,
            HsAiNarrationController.computeAdaptiveDubSpeed(
                cues = calmList,
                cueIdx = 0,
                cue = calmList[0],
                clipDurSec = 2.0,
                currentVideoSec = 20.0,
                lowResourceDevice = true,
                userVoiceSpeed = 1.55f,
            ),
            0.01f,
        )
    }

    @Test
    fun subtitleStyleSettings_sanitizeAndRoundTripLocalAndCloud() {
        assertEquals(100, HsAiDubPreferences.sanitizeSubFontScalePercent(0))
        assertEquals(75, HsAiDubPreferences.sanitizeSubFontScalePercent(50))
        assertEquals(160, HsAiDubPreferences.sanitizeSubFontScalePercent(220))
        assertEquals(125, HsAiDubPreferences.sanitizeSubFontScalePercent(124))

        assertEquals(2, HsAiDubPreferences.sanitizeSubBottomPercent(-5))
        assertEquals(24, HsAiDubPreferences.sanitizeSubBottomPercent(99))
        assertEquals(14, HsAiDubPreferences.sanitizeSubBottomPercent(14))

        assertEquals(88, HsAiDubPreferences.sanitizeSubBgOpacityPercent(0))
        assertEquals(30, HsAiDubPreferences.sanitizeSubBgOpacityPercent(10))
        assertEquals(100, HsAiDubPreferences.sanitizeSubBgOpacityPercent(150))
        assertEquals(64, HsAiDubPreferences.sanitizeSubBgOpacityPercent(64))

        val original = HsAiMovieSettings(
            dubEnabled = true,
            subVisible = true,
            subFontScalePercent = 135,
            subBottomPercent = 16,
            subBgOpacityPercent = 70,
            updatedAtMs = 1_750_000_000_000L,
        )
        val localEncoded = HsAiDubPreferences.encodeMovieSettings(original)
        val localDecoded = HsAiDubPreferences.decodeMovieSettings(localEncoded)
        assertEquals(135, localDecoded.subFontScalePercent)
        assertEquals(16, localDecoded.subBottomPercent)
        assertEquals(70, localDecoded.subBgOpacityPercent)

        val cloudEncoded = HsAiDubSettingsRepository.encodeCloudPayload(original)
        assertTrue(cloudEncoded.contains("\"fsc\":135"))
        assertTrue(cloudEncoded.contains("\"sbot\":16"))
        assertTrue(cloudEncoded.contains("\"sbgo\":70"))
        val cloudDecoded = HsAiDubSettingsRepository.decodeCloudPayload(cloudEncoded)
        assertEquals(135, cloudDecoded?.subFontScalePercent)
        assertEquals(16, cloudDecoded?.subBottomPercent)
        assertEquals(70, cloudDecoded?.subBgOpacityPercent)
    }

    private fun buildSyntheticTsPacket(ptsSec: Double): ByteArray {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        pkt[0] = 0x47.toByte()
        pkt[1] = 0x41.toByte()
        pkt[2] = 0x00.toByte()
        pkt[3] = 0x10.toByte()
        pkt[4] = 0x00.toByte()
        pkt[5] = 0x00.toByte()
        pkt[6] = 0x01.toByte()
        pkt[7] = 0xE0.toByte()
        pkt[8] = 0x00.toByte()
        pkt[9] = 0x10.toByte()
        pkt[10] = 0x80.toByte()
        pkt[11] = 0x80.toByte()
        pkt[12] = 0x05.toByte()
        val ticks = kotlin.math.round(ptsSec * 90_000.0).toLong()
        pkt[13] = (((ticks ushr 29) and 0x0EL) or 0x21L).toByte()
        pkt[14] = ((ticks ushr 22) and 0xFFL).toByte()
        pkt[15] = (((ticks ushr 14) and 0xFEL) or 0x01L).toByte()
        pkt[16] = ((ticks ushr 7) and 0xFFL).toByte()
        pkt[17] = (((ticks shl 1) and 0xFEL) or 0x01L).toByte()
        return pkt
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

    @Test
    fun predubClientPayloadParsers_parseCreatedAndRelayPollCorrectly() {
        val createdRaw = """{"ok":true,"job":{"id":"pd_abc123","status":"queued"},"relayToken":"tok_xyz789"}"""
        val created = HsAiDubApiClient.parseClientPredubCreated(createdRaw)
        assertNotNull(created)
        assertEquals("pd_abc123", created!!.jobId)
        assertEquals("queued", created.status)
        assertEquals("tok_xyz789", created.relayToken)

        assertNull(HsAiDubApiClient.parseClientPredubCreated("""{"ok":false,"error":"bad"}"""))
        assertNull(HsAiDubApiClient.parseClientPredubCreated("""{"ok":true,"job":{"id":"pd_1"}}"""))

        val pollRaw = """{
            "ok":true,
            "id":"pd_abc123",
            "status":"running",
            "percent":42,
            "readyUntil":120.5,
            "duration":300.0,
            "hlsRelay":{
                "mode":"segments",
                "batches":[{"batchKey":"b_0","segIndices":[0,1],"urls":["https://cdn.example/0.ts","https://cdn.example/1.ts"],"startSec":0.0,"endSec":8.0}]
            }
        }"""
        val poll = HsAiDubApiClient.parsePredubRelayPoll(pollRaw)
        assertNotNull(poll)
        assertEquals("running", poll!!.status)
        assertEquals(42, poll.percent)
        assertEquals(120.5, poll.readyUntil, 0.01)
        assertEquals("segments", poll.hlsRelay?.mode)
        assertEquals(1, poll.hlsRelay?.batches?.size)
        assertEquals("b_0", poll.hlsRelay?.batches?.first()?.batchKey)
    }
}

