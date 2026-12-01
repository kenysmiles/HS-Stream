package com.lagradost.cloudstream3.hs.providers

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KKPhimHlsSanitizerTest {
    @Test
    fun `strips spliced v9 video ad pod while preserving convertv9 movie segments`() {
        val playlistUrl = "https://a.kvp726.com/20261022/Rqe5nHAL/3500kb/hls/index.m3u8"
        val mainOpening = (1..30).joinToString("\n") { idx ->
            "#EXTINF:5.0,\nmain_open_$idx.ts"
        }
        val convertScenes = listOf("Fh5hcwU5.ts", "krpGe7z1.ts", "1hly3S4R.ts").joinToString("\n") { seg ->
            "#EXT-X-DISCONTINUITY\n#EXTINF:4.0,\nconvertv9/$seg\n#EXT-X-DISCONTINUITY"
        }
        val mainMiddle = (1..30).joinToString("\n") { idx ->
            "#EXTINF:5.0,\nmain_mid_$idx.ts"
        }
        val splicedAdPod = """
            #EXT-X-DISCONTINUITY
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:5.833,
            /v9/d3b54219ece57fa7c8af6d2076384ce0/segment_0001.ts
            #EXTINF:4.7,
            /v9/d3b54219ece57fa7c8af6d2076384ce0/segment_0002.ts
            #EXTINF:3.367,
            /v9/d3b54219ece57fa7c8af6d2076384ce0/segment_0003.ts
            #EXT-X-DISCONTINUITY
        """.trimIndent()
        val mainEnding = (1..15).joinToString("\n") { idx ->
            "#EXTINF:5.0,\nmain_end_$idx.ts"
        }

        val rawPlaylist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-PLAYLIST-TYPE:vod
            #EXT-X-TARGETDURATION:7
            #EXT-X-MEDIA-SEQUENCE:0
            $mainOpening
            $convertScenes
            $mainMiddle
            $splicedAdPod
            $mainEnding
            #EXT-X-ENDLIST
        """.trimIndent()

        val cleaned = KKPhimHlsSanitizer.sanitizePlaylist(rawPlaylist, playlistUrl)

        assertFalse("Spliced /v9/ ad segments must be removed", cleaned.contains("/v9/d3b54219ece57fa7c8af6d2076384ce0/"))
        assertFalse("Ad-only #EXT-X-KEY:METHOD=NONE must be removed", cleaned.contains("#EXT-X-KEY:METHOD=NONE"))

        assertTrue("convertv9 real movie segments must be preserved", cleaned.contains("convertv9/Fh5hcwU5.ts"))
        assertTrue("convertv9 real movie segments must be preserved", cleaned.contains("convertv9/krpGe7z1.ts"))
        assertTrue("convertv9 real movie segments must be preserved", cleaned.contains("convertv9/1hly3S4R.ts"))

        // Seamless stitch across the removed mid-roll ad pod (main_mid_30.ts -> main_end_1.ts without discontinuity)
        assertTrue(
            "Adjacent main movie segments across removed ad pod should join without discontinuity",
            cleaned.contains("main_mid_30.ts\n#EXTINF:5.0,\nmain_end_1.ts"),
        )
        assertTrue(cleaned.endsWith("#EXT-X-ENDLIST\n"))
    }

    @Test
    fun `leaves master playlists and binary ts segments untouched`() {
        val masterUrl = "https://a.kvp726.com/20261022/Rqe5nHAL/index.m3u8"
        val master = "#EXTM3U\n#EXT-X-STREAM-INF:PROGRAM-ID=1,BANDWIDTH=3500000\n3500kb/hls/index.m3u8\n"
        assertEquals(master, KKPhimHlsSanitizer.sanitizePlaylist(master, masterUrl))

        val tsBytes = byteArrayOf(0x47, 0x40, 0x00, 0x10)
        val tsResponse = Response.Builder()
            .request(Request.Builder().url("https://a.kvp726.com/20261022/Rqe5nHAL/3500kb/hls/seg1.ts").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "video/mp2t")
            .body(tsBytes.toResponseBody("video/mp2t".toMediaType()))
            .build()

        val result = KKPhimHlsSanitizer.sanitizeResponse(tsResponse)
        assertTrue(result === tsResponse)
    }
}
