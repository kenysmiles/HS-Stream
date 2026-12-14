package com.lagradost.cloudstream3.hs.aidub

import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.hs.providers.HsEmbedPlayback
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
        assertEquals(0.0, HsAiNarrationController.MAX_PRE_SHIFT_SEC, 0.0001)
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
}

