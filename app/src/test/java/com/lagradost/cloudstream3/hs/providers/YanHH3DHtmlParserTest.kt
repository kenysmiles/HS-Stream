package com.lagradost.cloudstream3.hs.providers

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
    }

    @Test
    fun `decodes media url from fbcdn data obf player wrapper`() {
        val payload = Base64.getEncoder().encodeToString(
            """{"sU":"https://video.example/master.m3u8?token=fresh","pU":"https://video.example/plain.m3u8"}"""
                .toByteArray()
        )
        val html = """<div id="player" data-obf="$payload"></div>"""

        val sources = YanHH3DHtmlParser.parsePlayerSources(html)

        assertEquals(listOf("https://video.example/master.m3u8?token=fresh"), sources)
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
              <a class="btn3dsv" data-src="https://cdn.example/video.m3u8">1080p</a>
              <a class="btn3dsv" data-src="https://embed.example/player/1">Dự phòng</a>
            </div></div>
        """.trimIndent()
    }
}
