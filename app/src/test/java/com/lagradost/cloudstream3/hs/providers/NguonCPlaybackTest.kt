package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NguonCPlaybackTest {
    @Test
    fun `emits visible WebView embed link immediately for streamc embeds`() = runBlocking {
        val provider = NguonCProvider()
        val embedUrl = "https://embed13.streamc.xyz/embed.php?hash=6c60ffb3f16673411b361227d7b7ffdb"
        val payload = JSONObject()
            .put("schemaVersion", 2)
            .put("providerId", HsBuiltInProviderIdentity.NGUONC)
            .put("mediaId", "sample-movie")
            .put("episodeId", "full")
            .put("serverName", "Vietsub #1")
            .put("streamUrl", "")
            .put("embedUrl", embedUrl)
            .toString()

        val emitted = mutableListOf<ExtractorLink>()
        val loaded = provider.loadLinks(
            data = payload,
            isCasting = false,
            subtitleCallback = {},
            callback = { emitted += it },
        )

        assertTrue(loaded)
        assertEquals(1, emitted.size)
        val link = emitted.single()
        assertEquals(embedUrl, link.url)
        assertEquals("Vietsub #1", link.name)
        assertEquals("https://phim.nguonc.com/", link.referer)
        assertTrue(HsEmbedPlayback.isWebViewEmbed(link))
    }

    @Test
    fun `allows streamc and cloudflare main frame navigations while blocking external ad redirects`() {
        val initial = "https://embed13.streamc.xyz/embed.php?hash=abc123"

        assertTrue(HsEmbedPlayback.shouldAllowMainFrameNavigation(initial, initial))
        assertTrue(
            HsEmbedPlayback.shouldAllowMainFrameNavigation(
                initial,
                "https://embed2.streamc.xyz/embed.php?hash=abc123",
            ),
        )
        assertTrue(
            HsEmbedPlayback.shouldAllowMainFrameNavigation(
                initial,
                "https://challenges.cloudflare.com/cdn-cgi/challenge-platform/h/g/turnstile/f/ov2",
            ),
        )
        assertFalse(
            HsEmbedPlayback.shouldAllowMainFrameNavigation(
                initial,
                "https://adserver.example.com/click?id=99",
            ),
        )
        assertFalse(
            HsEmbedPlayback.shouldAllowMainFrameNavigation(
                initial,
                "intent://shopee.vn/#Intent;scheme=https;end",
            ),
        )
    }

    @Test
    fun `parses HTML5 video playback state for history and resume sync`() {
        val playing = HsEmbedPlayback.parseVideoState("\"18500,1440000,0,0\"")
        assertNotNull(playing)
        assertEquals(18_500L, playing?.positionMs)
        assertEquals(1_440_000L, playing?.durationMs)
        assertFalse(playing?.isPaused ?: true)
        assertFalse(playing?.isEnded ?: true)
        assertFalse(playing?.seekCompleted ?: true)

        val seekedToStart = HsEmbedPlayback.parseVideoState("\"0,1440000,1,0,1\"")
        assertEquals(0L, seekedToStart?.positionMs)
        assertTrue(seekedToStart?.seekCompleted == true)

        val ended = HsEmbedPlayback.parseVideoState("1440000,1440000,1,1")
        assertNotNull(ended)
        assertTrue(ended?.isPaused == true)
        assertTrue(ended?.isEnded == true)

        assertNull(HsEmbedPlayback.parseVideoState("\"\""))
        assertNull(HsEmbedPlayback.parseVideoState("0,0,1,0"))
        assertNull(HsEmbedPlayback.parseVideoState("AD"))
        assertNull(HsEmbedPlayback.parseVideoState("VERIFYING"))

        assertEquals(HsEmbedPlayback.PollResult.Verifying, HsEmbedPlayback.parsePollResult("\"VERIFYING\""))
        assertEquals(HsEmbedPlayback.PollResult.SkippingAd, HsEmbedPlayback.parsePollResult("\"AD\""))
        assertEquals(HsEmbedPlayback.PollResult.Idle, HsEmbedPlayback.parsePollResult("\"\""))
    }

    @Test
    fun `embed ad cleaner auto dismisses StreamC ad check notice and resumes playback`() {
        val script = com.lagradost.cloudstream3.ui.player.HsEmbedPlayerController.POLL_AND_SKIP_ADS_JS
        assertTrue(script.contains("đóng thông báo"))
        assertTrue(script.contains("MutationObserver"))
        assertTrue(script.contains("btn.closest('#verification')"))
        assertTrue(!script.contains("p.skipAd()"))

        val allFramesScript = com.lagradost.cloudstream3.ui.player.HsEmbedPlayerController.ALL_FRAMES_EMBED_SCRIPT_JS
        assertTrue(allFramesScript.contains("SubtleCrypto"))
        assertTrue(allFramesScript.contains("#ENC-AESGCM"))
        assertTrue(allFramesScript.contains("onHlsPlaylistCaptured"))
        assertTrue(allFramesScript.contains("onVideoStateReport"))
        assertTrue(allFramesScript.contains("__hsDispatchCmd"))
        assertTrue(allFramesScript.contains("imasdk.googleapis.com"))
        assertTrue(allFramesScript.contains("đóng thông báo"))
        assertTrue(allFramesScript.contains("MutationObserver"))
    }

    @Test
    fun `allows streamc ad probes to avoid anti-adblock lockout while blocking trackers on other embeds`() {
        val streamcEmbed = "https://embed11.streamc.xyz/embed.php?hash=abc"
        val otherEmbed = "https://other.example.com/embed/123"

        // StreamC subresources must pass through untouched so StreamC does not trigger its hard anti-adblock lock.
        assertFalse(HsEmbedPlayback.shouldBlockSubresourceRequest(streamcEmbed, "https://astronautlividlyreformer.com/on.js"))
        assertFalse(HsEmbedPlayback.shouldBlockSubresourceRequest(streamcEmbed, "https://cdn.popads.net/pop.js"))
        assertFalse(HsEmbedPlayback.shouldBlockSubresourceRequest(streamcEmbed, "https://embed11.streamc.xyz/player.js"))
        assertFalse(HsEmbedPlayback.shouldBlockSubresourceRequest(streamcEmbed, "https://ssl.p.jwpcdn.com/player/v/8.37.1/jwplayer.js"))
        assertFalse(HsEmbedPlayback.shouldBlockSubresourceRequest(streamcEmbed, "https://challenges.cloudflare.com/turnstile/v0/api.js"))
        assertFalse(HsEmbedPlayback.shouldBlockSubresourceRequest(streamcEmbed, "https://imasdk.googleapis.com/js/sdkloader/ima3.js"))
        assertFalse(HsEmbedPlayback.shouldBlockSubresourceRequest(streamcEmbed, "https://cdn.example.com/hls/playlist.m3u8"))
        assertFalse(HsEmbedPlayback.shouldBlockSubresourceRequest(streamcEmbed, "https://cdn.example.com/video/seg.mp4"))

        // Non-StreamC embeds continue blocking third-party ad tracker scripts.
        assertTrue(HsEmbedPlayback.shouldBlockSubresourceRequest(otherEmbed, "https://astronautlividlyreformer.com/on.js"))
        assertTrue(HsEmbedPlayback.shouldBlockSubresourceRequest(otherEmbed, "https://cdn.popads.net/pop.js"))
        assertFalse(HsEmbedPlayback.shouldBlockSubresourceRequest(otherEmbed, "https://cdn.example.com/hls/playlist.m3u8"))
    }

    @Test
    fun `routes empty query filters and sorts nguonc search results`() {
        assertEquals(
            "the-loai/hanh-dong",
            NguonCProvider.selectEmptyQueryPath(KKPhimSearchFilter(category = "hanh-dong")),
        )
        assertEquals(
            "ngon-ngu/thuyet-minh",
            NguonCProvider.selectEmptyQueryPath(KKPhimSearchFilter(sortLang = "thuyet-minh")),
        )
        assertEquals(
            "phim-moi-cap-nhat",
            NguonCProvider.selectEmptyQueryPath(KKPhimSearchFilter()),
        )

        val movieOld = JSONObject()
            .put("slug", "phim-a")
            .put("year", 2022)
            .put("language", "Thuyết Minh")
            .put("modified", "2024-01-01")
        val movieNew = JSONObject()
            .put("slug", "phim-b")
            .put("year", 2025)
            .put("language", "Vietsub + Thuyết Minh")
            .put("modified", "2025-05-01")
        val movieVietsubOnly = JSONObject()
            .put("slug", "phim-c")
            .put("year", 2025)
            .put("language", "Vietsub")
            .put("modified", "2025-06-01")

        val filtered = NguonCProvider.filterAndSortSearchItems(
            listOf(movieOld, movieNew, movieVietsubOnly),
            KKPhimSearchFilter(sortLang = "thuyet-minh", sortField = "year", sortType = "desc"),
        )
        assertEquals(listOf("phim-b", "phim-a"), filtered.map { it.getString("slug") })

        val filteredYear = NguonCProvider.filterAndSortSearchItems(
            listOf(movieOld, movieNew, movieVietsubOnly),
            KKPhimSearchFilter(year = "2025", sortField = "_id", sortType = "asc"),
        )
        assertEquals(listOf("phim-b", "phim-c"), filteredYear.map { it.getString("slug") })
    }

    @Test
    fun `wraps streamc unsandboxed and wraps abyss and hydrax embeds inside sandboxed iframe`() {
        val abyssUrl = "https://abyss.rophim12.com/?v=wn6RgGIDm"
        val streamcUrl = "https://embed1.streamc.xyz/embed.php?hash=592230b9c29d0598a1a4b351ad65ced2"
        assertTrue(HsEmbedPlayback.requiresIframeWrapper(abyssUrl))
        assertTrue(HsEmbedPlayback.requiresIframeWrapper("https://hydrax.net/watch?v=abc"))
        assertTrue(HsEmbedPlayback.requiresIframeWrapper(streamcUrl))

        val abyssHtml = HsEmbedPlayback.buildIframeWrapperHtml(abyssUrl)
        assertTrue(abyssHtml.contains("<iframe"))
        assertTrue(abyssHtml.contains("src=\"https://abyss.rophim12.com/?v=wn6RgGIDm\""))
        assertTrue(abyssHtml.contains("referrerpolicy=\"origin\""))
        assertTrue(abyssHtml.contains("sandbox=\"allow-scripts allow-same-origin allow-forms allow-presentation\""))

        val streamcHtml = HsEmbedPlayback.buildIframeWrapperHtml(streamcUrl)
        assertTrue(streamcHtml.contains("<iframe"))
        assertTrue(streamcHtml.contains("src=\"$streamcUrl\""))
        assertTrue(streamcHtml.contains("referrerpolicy=\"origin\""))
        assertTrue(streamcHtml.contains("allowfullscreen"))
        assertFalse(streamcHtml.contains("sandbox="))
    }
}
