package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

class YanHH3DProvider : MainAPI() {
    override var name = "YANHH3D"
    override var mainUrl = "https://yanhh3d.ac"
    override var lang = "vi"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = !BuildConfig.Q10_LITE
    override val hasChromecastSupport = !BuildConfig.Q10_LITE
    override val supportedTypes = setOf(TvType.Anime, TvType.Cartoon, TvType.TvSeries)
    override val mainPage = listOf(MainPageData("Phim mới cập nhật", "moi-cap-nhat", true))
    override val getMainPageTimeoutMs = 20_000L
    override val searchTimeoutMs = 20_000L
    override val loadTimeoutMs = 30_000L

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = "$mainUrl/${request.data}?page=${page.coerceAtLeast(1)}"
        val parsed = YanHH3DHtmlParser.parseCatalog(app.get(url).text, mainUrl)
        return newHomePageResponse(
            listOf(HomePageList(request.name, parsed.items.map(::toSearchResponse))),
            hasNext = parsed.hasNext,
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val encodedQuery = URLEncoder.encode(query.trim(), Charsets.UTF_8.name())
        val url = "$mainUrl/search?keysearch=$encodedQuery&page=${page.coerceAtLeast(1)}"
        val parsed = YanHH3DHtmlParser.parseCatalog(app.get(url).text, mainUrl)
        return newSearchResponseList(parsed.items.map(::toSearchResponse), parsed.hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun load(url: String) = run {
        val details = YanHH3DHtmlParser.parseDetails(app.get(url).text, mainUrl)
        if (details.title.isBlank()) return@run null

        val episodePage = details.watchUrl?.let { watchUrl ->
            YanHH3DHtmlParser.parseEpisodePage(app.get(watchUrl).text, mainUrl)
        }
        val mediaId = url.substringBefore('?').trimEnd('/').substringAfterLast('/')
        val episodes = episodePage.orEmptyEpisodes().map { item ->
            val payload = JSONObject()
                .put("schemaVersion", 2)
                .put("providerId", HsBuiltInProviderIdentity.YANHH3D)
                .put("mediaId", mediaId)
                .put("episodeId", item.url.substringBefore('?').trimEnd('/').substringAfterLast('/'))
                .put("dubStatus", normalizeGroup(item.group))
                .put("url", item.url)
                .put("referer", url)
                .put("group", item.group)
                .toString()
            newEpisode(payload) {
                name = "${item.name} • ${item.group}"
                episode = item.number
                posterUrl = details.posterUrl
            }
        }

        newTvSeriesLoadResponse(details.title, url, TvType.Anime, episodes) {
            posterUrl = details.posterUrl
            backgroundPosterUrl = details.posterUrl
            plot = details.plot
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val payload = JSONObject(data)
        val episodeUrl = payload.getString("url")
        val referer = payload.optString("referer").ifBlank { mainUrl }
        val page = YanHH3DHtmlParser.parseEpisodePage(app.get(episodeUrl, referer = referer).text, mainUrl)
        var loaded = false

        page.sources.forEach { source ->
            val playerHeaders = mediaHeaders(episodeUrl)
            val playerHtml = runCatching {
                app.get(source.url, headers = playerHeaders, referer = episodeUrl).text
            }.getOrNull()
            val resolvedSources = playerHtml?.let(YanHH3DHtmlParser::parsePlayerSources).orEmpty()

            if (resolvedSources.isNotEmpty()) {
                resolvedSources.forEach { resolvedUrl ->
                    val type = inferType(resolvedUrl) ?: inferType(source.url) ?: ExtractorLinkType.VIDEO
                    callback(newExtractorLink(name, "YANHH3D ${source.name}", resolvedUrl, type) {
                        quality = qualityFrom(source.name)
                        this.referer = source.url
                        headers = mediaHeaders(source.url)
                    })
                    loaded = true
                }
            } else {
                val type = inferType(source.url)
                if (type != null && !isKnownPlayerWrapper(source.url)) {
                    callback(newExtractorLink(name, "YANHH3D ${source.name}", source.url, type) {
                        quality = qualityFrom(source.name)
                        this.referer = episodeUrl
                        headers = mediaHeaders(episodeUrl)
                    })
                    loaded = true
                } else {
                    loaded = loadExtractor(source.url, episodeUrl, subtitleCallback, callback) || loaded
                }
            }
        }
        return loaded
    }

    private fun toSearchResponse(item: YanHH3DHtmlParser.CatalogItem): SearchResponse =
        newAnimeSearchResponse(item.title, item.url, TvType.Anime) {
            posterUrl = item.posterUrl
        }

    private fun YanHH3DHtmlParser.EpisodePage?.orEmptyEpisodes(): List<YanHH3DHtmlParser.EpisodeItem> =
        this?.episodes.orEmpty()

    private fun inferType(url: String): ExtractorLinkType? {
        val path = url.substringBefore('?').lowercase()
        return when {
            path.endsWith(".m3u8") -> ExtractorLinkType.M3U8
            path.endsWith(".mpd") -> ExtractorLinkType.DASH
            path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") -> ExtractorLinkType.VIDEO
            else -> null
        }
    }

    private fun qualityFrom(label: String): Int = when {
        label.contains("4k", true) || label.contains("2160") -> 2160
        label.contains("1080") -> 1080
        label.contains("720") || label.contains("hd", true) -> 720
        label.contains("480") -> 480
        else -> 720
    }

    private fun normalizeGroup(group: String): String = when {
        group.contains("thuyết minh", ignoreCase = true) ||
            group.contains("thuyet minh", ignoreCase = true) -> "thuyet-minh"
        group.contains("lồng tiếng", ignoreCase = true) ||
            group.contains("long tieng", ignoreCase = true) -> "long-tieng"
        else -> "vietsub"
    }

    private fun mediaHeaders(refererUrl: String): Map<String, String> = buildMap {
        put("User-Agent", USER_AGENT)
        put("Accept", "*/*")
        put("Referer", refererUrl)
        runCatching {
            val uri = URI(refererUrl)
            if (!uri.scheme.isNullOrBlank() && !uri.host.isNullOrBlank()) {
                put("Origin", "${uri.scheme}://${uri.host}")
            }
        }
    }

    private fun isKnownPlayerWrapper(url: String): Boolean = runCatching {
        URI(url).host?.endsWith("fbcdn.cloud", ignoreCase = true) == true
    }.getOrDefault(false)

    private companion object {
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36"
    }
}
