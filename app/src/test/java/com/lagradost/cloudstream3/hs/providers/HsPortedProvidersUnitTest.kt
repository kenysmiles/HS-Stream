package com.lagradost.cloudstream3.hs.providers

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class HsPortedProvidersUnitTest {
    @Test
    fun `stripKnownOphimAdBlocks removes exact 17-segment OPhim ad pod`() {
        val adDurations = listOf(
            "3.920000", "0.760000", "2.000000", "2.500000", "2.000000",
            "2.420000", "2.000000", "0.780000", "1.960000", "2.000000",
            "1.760000", "3.200000", "2.000000", "1.360000", "2.000000",
            "2.000000", "0.720000",
        )
        val playlist = buildString {
            appendLine("#EXTM3U")
            appendLine("#EXT-X-VERSION:3")
            appendLine("#EXTINF:10.000000,")
            appendLine("movie_001.ts")
            appendLine("#EXT-X-DISCONTINUITY")
            adDurations.forEachIndexed { idx, dur ->
                appendLine("#EXTINF:$dur,")
                appendLine("ad_$idx.ts")
            }
            appendLine("#EXT-X-DISCONTINUITY")
            appendLine("#EXTINF:10.000000,")
            appendLine("movie_002.ts")
            appendLine("#EXT-X-ENDLIST")
        }

        val cleaned = KKPhimHlsSanitizer.stripKnownOphimAdBlocks(playlist)
        assertTrue("movie_001.ts" in cleaned)
        assertTrue("movie_002.ts" in cleaned)
        assertFalse("ad_0.ts" in cleaned)
        assertFalse("ad_16.ts" in cleaned)
    }

    @Test
    fun `decryptCryptoJsAes decrypts 999-iter PBKDF2-HMAC-SHA512 AES-CBC payload`() {
        val passphrase = "Encrypt"
        val saltHex = "0102030405060708"
        val ivHex = "101112131415161718191a1b1c1d1e1f"
        val plainText = "https://vpm.baprangtv.com/player/vpm.php?id=12345"

        val key = HsCryptoJsAes.pbkdf2HmacSha512(
            password = passphrase.toByteArray(Charsets.UTF_8),
            salt = HsCryptoJsAes.decodeHexBytes(saltHex)!!,
            iterations = 999,
            keyLengthBytes = 32,
        )
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key, "AES"),
            IvParameterSpec(HsCryptoJsAes.decodeHexBytes(ivHex)!!),
        )
        val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val cipherB64 = okio.ByteString.of(*cipherBytes).base64()

        val payloadJson = """{"ciphertext":"$cipherB64","salt":"$saltHex","iv":"$ivHex"}"""
        val decrypted = HsCryptoJsAes.decryptCryptoJsAes(passphrase, payloadJson)
        assertEquals(plainText, decrypted)
    }

    @Test
    fun `decodePltPlay2Hash and extractVsMovMasterUrl resolve direct stream urls`() {
        val target = "https://cdn.example.com/vod/tap4/playlist.m3u8"
        val encoded = okio.ByteString.of(*target.toByteArray(Charsets.UTF_8)).base64()
        assertEquals(
            target,
            HsCryptoJsAes.decodePltPlay2Hash("https://www.baprangtv.com/play2.php?hash=$encoded"),
        )

        val vsmHtml = """
            <script>
            const baseUrl = "https://cdn.vsmov.com";
            const videoHash = "abc123xyz";
            </script>
        """.trimIndent()
        assertEquals(
            "https://cdn.vsmov.com/stream/abc123xyz/master.m3u8",
            HsCryptoJsAes.extractVsMovMasterUrl(vsmHtml, "https://v8.streamvsmov.com"),
        )
    }

    @Test
    fun `PhimHDCHtmlParser decodes _0xS obfuscated servers and ignores honeypot _0xData`() {
        val salt = "SALT9"
        val realUrl = "https://cdn.example.com/player.php?link=https://cdn.example.com/index.m3u8"
        val rawB64 = okio.ByteString.of(*realUrl.toByteArray(Charsets.UTF_8)).base64()
        val saltedReversed = (rawB64.substring(0, 4) + salt + rawB64.substring(4)).reversed()
        val jsonPayload = """{"v1":["${saltedReversed.substring(0, 10)}","${saltedReversed.substring(10)}"]}"""
        val payloadB64 = okio.ByteString.of(*jsonPayload.toByteArray(Charsets.UTF_8)).base64()

        val html = """
            <html><body>
              <button id="server-v1">HD #1</button>
              <script>
                const _0xS = "$salt";
                const _0xData = {"v1":"https://honeypot.invalid/ad.mp4"};
                const realObj = JSON.parse(atob("$payloadB64"));
              </script>
            </body></html>
        """.trimIndent()

        val servers = PhimHDCHtmlParser.parseWatchEncryptedServers(html)
        assertEquals(1, servers.size)
        assertEquals("HD #1", servers[0].label)
        assertEquals(realUrl, servers[0].url)
    }

    @Test
    fun `HHTQHtmlParser extracts player_aaaa and #links-backup`() {
        val html = """
            <html><body>
              <div id="links-backup">
                <a data-play="api" href="/xem/phim-689-tap-1-sv2.html">Server 2</a>
              </div>
              <script>
                var player_aaaa={"flag":"play","url":"https://embed.cliphub.tv/v/123"};
              </script>
            </body></html>
        """.trimIndent()

        val parsed = HHTQHtmlParser.parseWatchPage(html, "https://hhhtq.team")
        assertEquals("https://embed.cliphub.tv/v/123", parsed.playerUrl)
        assertEquals(1, parsed.backupLinks.size)
        assertEquals("Server 2", parsed.backupLinks[0].label)
        assertEquals("https://hhhtq.team/xem/phim-689-tap-1-sv2.html", parsed.backupLinks[0].url)
    }

    @Test
    fun `PhimLongTiengHtmlParser preserves slug bijection and server spans`() {
        val slug = PhimLongTiengHtmlParser.slugFromUrl(
            "https://www.baprangtv.com/phim/phong-sinh-thuy-khoi-long-tieng/",
        )
        assertEquals("phim--phong-sinh-thuy-khoi-long-tieng", slug)
        assertEquals("/phim/phong-sinh-thuy-khoi-long-tieng/", PhimLongTiengHtmlParser.pathFromSlug(slug))

        val iframeHtml = """
            <div id="vb_server_list">
              <span class="vb_btnt-primary disabledbutton activelive" data-url="https://www.baprangtv.com/play2.php?hash=aHR0cHM6Ly9jZG4uZXhhbXBsZS9wbGF5bGlzdC5tM3U4">Server</span>
              <span class="active" onclick="vb_load_player(this, urls1)">S1#</span>
              <span onclick="vb_load_player(this, 'https://helvid.net/e/999')">HY2#</span>
            </div>
        """.trimIndent()
        val spans = PhimLongTiengHtmlParser.parseIframeServerSpans(
            iframeHtml,
            "https://vpm.baprangtv.com",
            mapOf("urls1" to "https://www.baprangtv.com/play2.php?hash=aHR0cHM6Ly9jZG4uZXhhbXBsZS9wbGF5bGlzdC5tM3U4"),
        )
        assertEquals(2, spans.size)
        assertEquals("S1#", spans[0].label)
        assertNotNull(HsCryptoJsAes.decodePltPlay2Hash(spans[0].url))
        assertEquals("https://helvid.net/e/999", spans[1].url)

        val epsHtml = """
            <div class="fd-eps">
              <a class="fd-ep" href="/phim/test/tap-1">01</a>
              <a class="fd-ep episode-button-locked" href="/phim/test/tap-2" aria-disabled="true">02</a>
            </div>
        """.trimIndent()
        val eps = PhimLongTiengHtmlParser.parseWatchEpisodes(epsHtml, "https://www.baprangtv.com")
        assertEquals(1, eps.size)
        assertEquals("Tập 1", eps[0].name)

        HsSearchCardBadges.clearForTest()
        val ltSub = HsSearchCardBadges.parseFromTexts("Vietsub + Lồng Tiếng")
        assertEquals("Lồng Tiếng", ltSub.dubBadge)
        assertEquals("Vietsub", ltSub.subBadge)

        val tm = HsSearchCardBadges.parseFromTexts("T.Minh", defaultVietsub = false)
        assertEquals("Thuyết Minh", tm.dubBadge)
        assertNull(tm.subBadge)

        val defVs = HsSearchCardBadges.parseFromTexts("Tập 10", defaultVietsub = true)
        assertNull(defVs.dubBadge)
        assertEquals("Vietsub", defVs.subBadge)
    }

    @Test
    fun `PhimAICatalogParser matches PHP slug parity, 20 categories, and live RSS merging`() {
        assertEquals(20, PhimAICatalogParser.CATEGORIES.size)
        assertEquals(
            "dai-can-vuong-gia-bien-quan-doc-tu-thang-cap",
            PhimAICatalogParser.slugFromBaseName("Đại Càn Vương Gia, Biên Quan Độc Tự Thăng Cấp"),
        )
        assertEquals(
            "xuyen-khong-thanh-cuu-hoang-tu-bi-luu-day-ta-bien-dat-chet-giao-chau-thanh-de-do",
            PhimAICatalogParser.slugFromBaseName("Xuyên Không Thành Cửu Hoàng Tử Bị Lưu Đày, Ta Biến Đất Chết Giao Châu Thành Đế Đô!"),
        )
        assertEquals(
            "pham-nhan-tu-tien-bat-dau-tu-mot-con-chuot-xam-o-thanh-van-tong-va-hanh-trinh-nghich-thi-ecdfb5c",
            PhimAICatalogParser.slugFromBaseName("Phàm Nhân Tu Tiên: Bắt Đầu Từ Một Con Chuột Xám Ở Thanh Vân Tông Và Hành Trình Nghịch Thiên Cải Mệnh Để Thành Tiên Đế"),
        )

        val base = listOf(
            PhimAICatalogParser.VideoItem(
                id = "custom_fb_naureview_1464514765637423",
                title = "Phần 1 | Xuyên Không Tu Tiên Hệ Thống",
                channelName = "Nâu Review",
                channelId = "UCZEwVlZsAYVCcCpE_cWuBpA",
                timestamp = 1796000000000L,
                description = "Main tu tiên có hệ thống nghịch tập",
                thumbnail = "/api/fb/thumbnail?videoId=1464514765637423",
                seriesGroup = "Xuyên Không Tu Tiên Hệ Thống",
                episodeLabel = "Phần 1",
                fbLink = "https://www.facebook.com/watch/?v=1464514765637423",
                ytLink = "",
            ),
        )
        val rssOverlay = listOf(
            PhimAICatalogParser.VideoItem(
                id = "abc12345678",
                title = "Phần 2 - END | Xuyên Không Tu Tiên Hệ Thống",
                channelName = "Nâu TV",
                channelId = "UCFn9cKlGGfXLJLbTutk3CxA",
                timestamp = 1797000000000L,
                description = "Tập cuối cực hay",
                thumbnail = "",
                seriesGroup = "Xuyên Không Tu Tiên Hệ Thống",
                episodeLabel = "",
                fbLink = "",
                ytLink = "",
            ),
        )
        val index = PhimAICatalogParser.buildSeriesIndex(base, rssOverlay)
        assertEquals(1, index.size)
        val s = index.first()
        assertTrue(s.isFull)
        assertTrue(s.hasFb)
        assertEquals(1, s.fbEpisodes.size)
        assertEquals(1, s.ytGroups.size)
        assertTrue("full" in s.genres)
        assertTrue("tu_tien" in s.genres)
        assertTrue("xuyen_khong" in s.genres)
        assertTrue("he_thong" in s.genres)
        assertTrue("nghich_tap" in s.genres)
        assertEquals(1797000000000L, s.lastUpdated)
    }

    @Test
    fun `PhimAICatalogParser BXH matches PHP parity and PhimAIProvider exposes horizontal BXH shelves`() {
        val baseTitle = "Đại Càn Vương Gia, Biên Quan Độc Tự Thăng Cấp"
        val (baseViews, baseRating) = PhimAICatalogParser.computeBaseStats(baseTitle, 3)
        assertEquals(1_431_425L, baseViews)
        assertEquals(9.8, baseRating, 0.001)
        assertEquals(
            181_321_690L,
            PhimAICatalogParser.fnv1a32("Nâu Review::$baseTitle::2026-W52"),
        )
        assertEquals("642K", PhimAICatalogParser.formatCompactViews(642_120L))
        assertEquals("1.4M", PhimAICatalogParser.formatCompactViews(1_410_000L))
        assertEquals("2M", PhimAICatalogParser.formatCompactViews(2_000_000L))

        val nowMs = 1798186800000L // 2026-12-25 UTC+7
        val v1 = PhimAICatalogParser.VideoItem(
            id = "vid_a1234567",
            title = "Phần 1 - END | Phim Một",
            channelName = "Nâu Review",
            channelId = "ch1",
            timestamp = nowMs - 2 * 86_400_000L,
            description = "Tu tiên",
            thumbnail = "",
            seriesGroup = "Phim Một",
            episodeLabel = "Full",
            fbLink = "https://www.facebook.com/watch/?v=1234567890",
            ytLink = "",
        )
        val v2 = PhimAICatalogParser.VideoItem(
            id = "vid_b1234567",
            title = "Phần 1 | Phim Hai",
            channelName = "Nâu TV",
            channelId = "ch2",
            timestamp = nowMs - 40 * 86_400_000L,
            description = "Tu tiên",
            thumbnail = "",
            seriesGroup = "Phim Hai",
            episodeLabel = "Phần 1",
            fbLink = "https://www.facebook.com/watch/?v=1234567891",
            ytLink = "",
        )
        val v3 = PhimAICatalogParser.VideoItem(
            id = "vid_c1234567",
            title = "Phần 2 | Phim Hai",
            channelName = "Nâu TV",
            channelId = "ch2",
            timestamp = nowMs - 38 * 86_400_000L,
            description = "Tu tiên",
            thumbnail = "",
            seriesGroup = "Phim Hai",
            episodeLabel = "Phần 2",
            fbLink = "https://www.facebook.com/watch/?v=1234567892",
            ytLink = "",
        )
        val index = PhimAICatalogParser.buildSeriesIndex(listOf(v1, v2, v3), emptyList())
        assertEquals(2, index.size)

        for (period in PhimAICatalogParser.BXH_PERIODS) {
            val ranked = PhimAICatalogParser.rankSeriesByPeriod(index, period, nowMs)
            assertEquals(2, ranked.size)
            assertEquals(1, ranked[0].rank)
            assertEquals(2, ranked[1].rank)
            assertTrue(ranked[0].periodViews >= ranked[1].periodViews)
        }

        val provider = PhimAIProvider()
        assertEquals("all", provider.mainPage[0].data)
        assertEquals("bxh_week", provider.mainPage[1].data)
        assertEquals("bxh_month", provider.mainPage[2].data)
        assertEquals("bxh_year", provider.mainPage[3].data)
        assertEquals(23, provider.mainPage.size)
        assertTrue(provider.mainPage.all { it.horizontalImages })
    }

    @Test
    fun `PhimAICatalogParser findRelatedSeries groups multi-part franchises naturally`() {
        val mk = { slug: String, title: String ->
            PhimAICatalogParser.SeriesEntry(
                slug = slug,
                title = title,
                channelName = "Nâu Review",
                description = "",
                posterUrl = "",
                isFull = false,
                lastUpdated = 1798000000000L,
                year = 2026,
                episodeCount = 1,
                latestEpisodeLabel = "Tập 1",
                episodeBadge = "1 tập",
                genres = setOf("tu_tien"),
                displayGenreLabels = listOf("Tu Tiên"),
                fbEpisodes = emptyList(),
                ytGroups = emptyMap(),
            )
        }
        val p1 = mk("dau-pha-thuong-khung-phan-1", "Đấu Phá Thương Khung Phần 1")
        val p2 = mk("dau-pha-thuong-khung-phan-2", "Đấu Phá Thương Khung Phần 2")
        val sp = mk("dau-pha-thuong-khung-ngoai-truyen", "Đấu Phá Thương Khung: Ngoại Truyện")
        val other = mk("pham-nhan-tu-tien", "Phàm Nhân Tu Tiên")

        val related = PhimAICatalogParser.findRelatedSeries(p1, listOf(p1, sp, other, p2))
        assertEquals(listOf("dau-pha-thuong-khung-phan-2", "dau-pha-thuong-khung-ngoai-truyen"), related.map { it.slug })
    }
}
