package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.utils.ExtractorLinkType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class YanHH3DHtmlParserTest {
    @Test
    fun `parses catalog cards and pagination from the public website`() {
        val page = YanHH3DHtmlParser.parseCatalog(catalogHtml, BASE_URL)

        assertEquals(1, page.items.size)
        assertEquals("Thôn Phệ Tinh Không", page.items.single().title)
        assertEquals("$BASE_URL/thon-phe-tinh-khong", page.items.single().url)
        assertEquals("$BASE_URL/storage/movies/thon-phe.jpg", page.items.single().posterUrl)
        assertTrue(page.hasNext)
    }

    @Test
    fun `parses details episodes and both dub groups`() {
        val details = YanHH3DHtmlParser.parseDetails(detailHtml, BASE_URL)
        val episodePage = YanHH3DHtmlParser.parseEpisodePage(episodeHtml, BASE_URL)

        assertEquals("Thôn Phệ Tinh Không", details.title)
        assertEquals("Một hành trình giữa các vì sao.", details.plot)
        assertEquals("$BASE_URL/thon-phe-tinh-khong/tap-233", details.watchUrl)
        assertEquals(listOf("Thuyết Minh", "Vietsub"), episodePage.episodes.map { it.group }.distinct())
        assertEquals(3, episodePage.episodes.size)
        assertEquals(2, episodePage.sources.size)
        assertEquals("https://cdn.example/video.m3u8", episodePage.sources.first().url)
        assertEquals("https://embed.example/player/1", episodePage.sources.last().url)
        assertEquals("LINK4", episodePage.sources.first().serverKey)
        assertEquals("LINK2", episodePage.sources.last().serverKey)
    }

    @Test
    fun `keeps differently named servers that share a player wrapper`() {
        val html = """
            <div id="servers-content"><div id="list_sv">
              <a class="btn3dsv" name="LINK6" data-src="https://embed.example/player/4k">4K-</a>
              <a class="btn3dsv" name="LINK5" data-src="https://embed.example/player/4k">4K</a>
              <a class="btn3dsv" name="LINK2" data-src="https://embed.example/player/hd">HD</a>
              <a class="btn3dsv" name="LINK4" data-src="https://embed.example/player/1080">1080-</a>
              <a class="btn3dsv" name="LINK3" data-src="https://embed.example/player/1080">1080</a>
            </div></div>
        """.trimIndent()

        val sources = YanHH3DHtmlParser.parseEpisodePage(html, BASE_URL).sources

        assertEquals(listOf("4K-", "4K", "HD", "1080-", "1080"), sources.map { it.name })
        assertEquals(listOf("LINK6", "LINK5", "LINK2", "LINK4", "LINK3"), sources.map { it.serverKey })
    }

    @Test
    fun `prefers standard playlist over encrypted player manifest`() {
        val payload = Base64.getEncoder().encodeToString(
            """{"sU":"https://video.example/master.m3u8?token=fresh","pU":"https://video.example/plain.m3u8"}"""
                .toByteArray()
        )
        val html = """<div id="player" data-obf="$payload"></div>"""

        val sources = YanHH3DHtmlParser.parsePlayerSources(html)

        assertEquals(listOf("https://video.example/plain.m3u8"), sources)
    }

    @Test
    fun `resolves 1080 plus storage template and rejects proprietary manifests`() {
        val html = "<script>const m3u8Url = `https://video.example/master.m3u8?storage=\${storage}`;</script>"
        assertEquals(
            listOf("https://video.example/master.m3u8?storage=drive"),
            YanHH3DHtmlParser.parsePlayerSources(html),
        )
        assertTrue(YanHH3DPlayback.isStandardHlsPlaylist("#EXTM3U\n#EXTINF:4,\nseg.png\n".toByteArray()))
        assertTrue(!YanHH3DPlayback.isStandardHlsPlaylist("#EXTM3U\n#ENC-AESGCM\n".toByteArray()))
    }

    @Test
    fun `builds proxy url with exact episode and server selection`() {
        val source = YanHH3DHtmlParser.SourceItem(
            name = "4K-",
            url = "https://fbcdn.cloud/player?id=3",
            serverKey = "LINK6",
        )

        assertEquals(
            "https://demo41v2.nasanivietnam.info/NguonPhim/YANHH3D/play.php" +
                "?url=https%3A%2F%2Fyanhh3d.love%2Ftuong-da%2Ftap-3&sv=LINK6",
            YanHH3DPlayback.proxyUrl("https://yanhh3d.love/tuong-da/tap-3", source),
        )
        assertTrue(!YanHH3DPlayback.isProgressiveServer(source))
        assertTrue(
            YanHH3DPlayback.isProgressiveServer(
                source.copy(name = "HD", serverKey = "LINK2"),
            ),
        )
        assertTrue(YanHH3DPlayback.shouldRetry(YanHH3DPlayback.proxyUrl("https://yanhh3d.run/a/tap-1", source), 404))
        assertTrue(YanHH3DPlayback.shouldRetry(YanHH3DPlayback.proxyUrl("https://yanhh3d.run/a/tap-1", source), 503))
        assertTrue(!YanHH3DPlayback.shouldRetry("https://video.example/segment.ts", 404))
        assertTrue(!YanHH3DPlayback.shouldRetry(YanHH3DPlayback.proxyUrl("https://yanhh3d.run/a/tap-1", source), 200))
    }

    @Test
    fun `extracts facebook mp4 assigned to javascript player variable`() {
        val html = """
            <script>
              var cccc = "https://scontent.example/video.mp4?token=fresh";
              videoPlayer.setup({sources: [{"file": cccc}]});
            </script>
        """.trimIndent()

        val sources = YanHH3DHtmlParser.parsePlayerSources(html)

        assertEquals(listOf("https://scontent.example/video.mp4?token=fresh"), sources)
    }

    @Test
    fun `rewrites saved urls from an old domain to the active domain`() {
        val rewritten = YanHH3DDomainResolver.rewriteToActiveDomain(
            "https://yanhh3d.ac/thon-phe-tinh-khong/tap-233?server=2",
            "https://yanhh3d.love",
        )

        assertEquals(
            "https://yanhh3d.love/thon-phe-tinh-khong/tap-233?server=2",
            rewritten,
        )
    }

    @Test
    fun `does not rewrite external player urls`() {
        val playerUrl = "https://cdn.example/video.m3u8?token=fresh"

        assertEquals(
            playerUrl,
            YanHH3DDomainResolver.rewriteToActiveDomain(
                playerUrl,
                "https://yanhh3d.love",
            ),
        )
    }

    @Test
    fun `normalizes a redirected page url to its origin`() {
        assertEquals(
            "https://yanhh3d.love",
            YanHH3DDomainResolver.originOf(
                "https://yanhh3d.love/moi-cap-nhat?page=1",
            ),
        )
    }

    @Test
    fun `accepts a bare YANHH3D host from manual settings`() {
        assertEquals(
            "https://yanhh3d.pw",
            YanHH3DDomainResolver.normalizeUserDomain("yanhh3d.pw/moi-cap-nhat"),
        )
    }

    @Test
    fun `rejects a non YANHH3D manual domain`() {
        assertEquals(
            null,
            YanHH3DDomainResolver.normalizeUserDomain("https://example.com"),
        )
    }

    @Test
    fun `uses Supabase episode text for a matching catalog title`() {
        val item = YanHH3DHtmlParser.CatalogItem(
            title = "Tiên Nghịch",
            url = "$BASE_URL/tien-nghich",
            posterUrl = null,
            badge = "Tập mới",
        )

        val result = YanHH3DEpisodeText.apply(
            items = listOf(item),
            valuesByTitle = mapOf("TIEN NGHICH" to "151/180 [4K]"),
        )

        assertEquals("151/180 [4K]", result.single().badge)
    }

    @Test
    fun `keeps website badge when Supabase has no matching movie`() {
        val item = YanHH3DHtmlParser.CatalogItem(
            title = "Phim Chưa Đồng Bộ",
            url = "$BASE_URL/phim-chua-dong-bo",
            posterUrl = null,
            badge = "Tập 12",
        )

        val result = YanHH3DEpisodeText.apply(
            items = listOf(item),
            valuesByTitle = mapOf("Tiên Nghịch" to "151/180 [4K]"),
        )

        assertEquals("Tập 12", result.single().badge)
    }

    @Test
    fun `strips disguised PNG header before MPEG-TS sync packets`() {
        val fakePngHeader = ByteArray(271) { idx ->
            when (idx) {
                0 -> 0x89.toByte()
                1 -> 0x50
                2 -> 0x4E
                3 -> 0x47
                else -> 0xFF.toByte()
            }
        }
        val tsPackets = ByteArray(188 * 4)
        for (packet in 0 until 4) {
            tsPackets[packet * 188] = 0x47
        }
        val disguisedSegment = fakePngHeader + tsPackets

        assertEquals(271, YanHH3DPlayback.findTsSyncOffset(disguisedSegment))

        val rawResponse = Response.Builder()
            .request(Request.Builder().url("https://m.defifa.com/file/bucket/seg_000.png").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(disguisedSegment.toResponseBody("image/png".toMediaType()))
            .build()

        val normalized = YanHH3DPlayback.normalizeMediaResponse(rawResponse)
        val strippedBytes = normalized.body.bytes()

        assertEquals("video/mp2t", normalized.header("Content-Type"))
        assertEquals(tsPackets.size.toString(), normalized.header("Content-Length"))
        assertArrayEquals(tsPackets, strippedBytes)
    }

    @Test
    fun `normalizes stream-plain HLS manifest content type and link type`() {
        val streamPlainUrl =
            "https://scontent-sin2-3.streamrpt1.site/abc.m3u8/stream-plain?t=token#LINK5"
        assertEquals(ExtractorLinkType.M3U8, YanHH3DProvider.inferLinkType(streamPlainUrl))
        assertEquals(189, YanHH3DProvider.extractEpisodeHint("189/208 [4K]"))
        assertEquals(233, YanHH3DProvider.extractEpisodeHint("Tập 233"))

        val manifestBytes = "#EXTM3U\n#EXT-X-VERSION:3\n".toByteArray()
        val rawResponse = Response.Builder()
            .request(Request.Builder().url(streamPlainUrl).build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(manifestBytes.toResponseBody("text/plain".toMediaType()))
            .build()

        val normalized = YanHH3DPlayback.normalizeMediaResponse(rawResponse)
        assertEquals("application/vnd.apple.mpegurl", normalized.header("Content-Type"))
    }

    @Test
    fun `extracts absolute and relative data-stream player sources and classifies stream endpoint`() {
        val absoluteHtml = """
            <div id="player" data-stream="https://scontent-sin2-9-xx.streamrpt2.site/o2/v/t2/f2/m366/9a5e6556.m3u8/stream" data-hash="cf437e909f6be9c6729b17155d14a91d"></div>
        """.trimIndent()
        val relativeHtml = """
            <div id="player" data-stream="/o2/v/t2/f2/m366/9a5e6556/stream" data-hash="cf437e909f6be9c6729b17155d14a91d"></div>
        """.trimIndent()
        val wrapperUrl = "https://scontent-sin2-9-xx.streamrpt2.site/o2/v/t2/f2/m366/9a5e6556.m3u8"

        val absoluteSources = YanHH3DHtmlParser.parsePlayerSources(absoluteHtml, wrapperUrl)
        val relativeSources = YanHH3DHtmlParser.parsePlayerSources(relativeHtml, wrapperUrl)

        assertEquals(
            listOf("https://scontent-sin2-9-xx.streamrpt2.site/o2/v/t2/f2/m366/9a5e6556.m3u8/stream"),
            absoluteSources,
        )
        assertEquals(
            listOf("https://scontent-sin2-9-xx.streamrpt2.site/o2/v/t2/f2/m366/9a5e6556/stream"),
            relativeSources,
        )
        assertEquals(ExtractorLinkType.M3U8, YanHH3DProvider.inferLinkType(absoluteSources.single()))
        assertEquals(ExtractorLinkType.M3U8, YanHH3DProvider.inferLinkType(relativeSources.single()))
    }

    @Test
    fun `leaves progressive video mp4 responses untouched even when containing ts sync bytes`() {
        val mp4Payload = ByteArray(188 * 5) { 0x11 }
        for (packet in 1 until 5) {
            mp4Payload[packet * 188] = 0x47
        }
        val rawResponse = Response.Builder()
            .request(Request.Builder().url("https://scontent.example/video.mp4").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .header("Content-Type", "video/mp4")
            .body(mp4Payload.toResponseBody("video/mp4".toMediaType()))
            .build()

        val normalized = YanHH3DPlayback.normalizeMediaResponse(rawResponse)
        val resultBytes = normalized.body.bytes()

        assertEquals("video/mp4", normalized.header("Content-Type"))
        assertArrayEquals(mp4Payload, resultBytes)
    }

    private companion object {
        const val BASE_URL = "https://yanhh3d.ac"

        val catalogHtml = """
            <div class="film_list-wrap">
              <div class="flw-item">
                <a class="film-poster-ahref" href="/thon-phe-tinh-khong" title="Thôn Phệ Tinh Không">
                  <img class="film-poster-img" data-src="/storage/movies/thon-phe.jpg">
                </a>
                <span class="tick-rate">Tập 233</span>
              </div>
            </div>
            <a rel="next" href="/moi-cap-nhat?page=2">Tiếp</a>
        """.trimIndent()

        val detailHtml = """
            <h1 class="film-name">Thôn Phệ Tinh Không</h1>
            <div class="anisc-poster"><img data-src="/storage/movies/thon-phe.jpg"></div>
            <div class="film-description"><div class="text">Một hành trình giữa các vì sao.</div></div>
            <a href="/thon-phe-tinh-khong/tap-233">Xem phim</a>
        """.trimIndent()

        val episodeHtml = """
            <div id="episodes-content">
              <div id="top-comment">
                <a class="ssl-item ep-item" href="/thon-phe-tinh-khong/tap-232" title="Tập 232">232</a>
                <a class="ssl-item ep-item" href="/thon-phe-tinh-khong/tap-233" title="Tập 233">233</a>
              </div>
              <div id="new-comment">
                <a class="ssl-item ep-item" href="/sever2/thon-phe-tinh-khong/tap-233" title="Tập 233">233</a>
              </div>
            </div>
            <div id="servers-content"><div id="list_sv">
              <a class="btn3dsv" name="LINK4" data-src="https://cdn.example/video.m3u8">1080p</a>
              <a class="btn3dsv" id="sv_LINK2" data-src="https://embed.example/player/1">Dự phòng</a>
            </div></div>
        """.trimIndent()
    }
}
