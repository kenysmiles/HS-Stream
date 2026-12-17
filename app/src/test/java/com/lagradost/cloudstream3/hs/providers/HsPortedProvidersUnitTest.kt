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
}
