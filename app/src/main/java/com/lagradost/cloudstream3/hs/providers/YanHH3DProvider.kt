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
import com.lagradost.cloudstream3.hs.supabase.HsSupabaseClient
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder

class YanHH3DProvider : MainAPI() {
    override var name = "YANHH3D"
    override var mainUrl = YanHH3DDomainResolver.DEFAULT_DOMAIN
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
        val sitePage = requestPage(
            urlForDomain = { domain ->
                "$domain/${request.data}?page=${page.coerceAtLeast(1)}"
            },
            isValid = { html, domain ->
                YanHH3DHtmlParser.parseCatalog(html, domain).items.isNotEmpty()
            },
        )
        val parsed = YanHH3DHtmlParser.parseCatalog(sitePage.html, sitePage.origin)
        val items = addEpisodeTexts(parsed.items)
        return newHomePageResponse(
            listOf(HomePageList(request.name, items.map(::toSearchResponse))),
            hasNext = parsed.hasNext,
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val encodedQuery = URLEncoder.encode(query.trim(), Charsets.UTF_8.name())
        val sitePage = requestPage(
            urlForDomain = { domain ->
                "$domain/search?keysearch=$encodedQuery&page=${page.coerceAtLeast(1)}"
            },
        )
        val parsed = YanHH3DHtmlParser.parseCatalog(sitePage.html, sitePage.origin)
        val items = addEpisodeTexts(parsed.items)
        return newSearchResponseList(items.map(::toSearchResponse), parsed.hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun load(url: String) = run {
        val detailPage = runCatching {
            requestPage(
                urlForDomain = { domain ->
                    YanHH3DDomainResolver.rewriteToActiveDomain(url, domain)
                },
                isValid = { html, domain ->
                    YanHH3DHtmlParser.parseDetails(html, domain).title.isNotBlank()
                },
            )
        }.getOrNull() ?: return@run null
        val details = YanHH3DHtmlParser.parseDetails(detailPage.html, detailPage.origin)

        val episodePage = details.watchUrl?.let { watchUrl ->
            val response = requestPage(
                urlForDomain = { domain ->
                    YanHH3DDomainResolver.rewriteToActiveDomain(watchUrl, domain)
                },
                refererForDomain = { domain ->
                    YanHH3DDomainResolver.rewriteToActiveDomain(detailPage.url, domain)
                },
            )
            YanHH3DHtmlParser.parseEpisodePage(response.html, response.origin)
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
                .put("referer", detailPage.url)
                .put("group", item.group)
                .toString()
            newEpisode(payload) {
                name = "${item.name} • ${item.group}"
                episode = item.number
                posterUrl = details.posterUrl
            }
        }

        newTvSeriesLoadResponse(details.title, detailPage.url, TvType.Anime, episodes) {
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
        val savedEpisodeUrl = payload.getString("url")
        val savedReferer = payload.optString("referer")
        val sitePage = requestPage(
            urlForDomain = { domain ->
                YanHH3DDomainResolver.rewriteToActiveDomain(savedEpisodeUrl, domain)
            },
            refererForDomain = { domain ->
                YanHH3DDomainResolver.rewriteToActiveDomain(
                    savedReferer.ifBlank { domain },
                    domain,
                )
            },
            isValid = { html, domain ->
                YanHH3DHtmlParser.parseEpisodePage(html, domain).sources.isNotEmpty()
            },
        )
        val episodeUrl = sitePage.url
        val page = YanHH3DHtmlParser.parseEpisodePage(sitePage.html, sitePage.origin)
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

    private suspend fun requestPage(
        urlForDomain: (String) -> String,
        refererForDomain: ((String) -> String)? = null,
        isValid: (String, String) -> Boolean = { html, _ -> html.isNotBlank() },
    ): SitePage = withResolvedDomain { domain ->
        val requestedUrl = urlForDomain(domain)
        val response = app.get(
            requestedUrl,
            headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "text/html,application/xhtml+xml",
            ),
            referer = refererForDomain?.invoke(domain),
            allowRedirects = true,
            timeout = 12,
        )
        check(response.isSuccessful) {
            "YANHH3D returned HTTP ${response.okhttpResponse.code}"
        }
        val finalUrl = response.okhttpResponse.request.url.toString()
        val finalOrigin = YanHH3DDomainResolver.originOf(finalUrl) ?: domain
        check(isValid(response.text, finalOrigin)) {
            "YANHH3D response did not contain the expected page"
        }
        YanHH3DDomainResolver.remember(finalOrigin)
        mainUrl = finalOrigin
        SitePage(response.text, finalUrl, finalOrigin)
    }

    private suspend fun <T> withResolvedDomain(block: suspend (String) -> T): T {
        var lastError: Throwable? = null
        repeat(DOMAIN_RETRY_COUNT) { attempt ->
            val domain = YanHH3DDomainResolver.resolve(force = attempt > 0)
            mainUrl = domain
            val result = runCatching { block(domain) }
            result.getOrNull()?.let { return it }
            lastError = result.exceptionOrNull()
            YanHH3DDomainResolver.invalidate(domain)
        }
        throw lastError ?: IllegalStateException("Không tìm được tên miền YANHH3D đang hoạt động")
    }

    private fun toSearchResponse(item: YanHH3DHtmlParser.CatalogItem): SearchResponse =
        newAnimeSearchResponse(item.title, item.url, TvType.Anime) {
            posterUrl = item.posterUrl
            episodeText = item.badge
        }

    private suspend fun addEpisodeTexts(
        items: List<YanHH3DHtmlParser.CatalogItem>,
    ): List<YanHH3DHtmlParser.CatalogItem> {
        if (items.isEmpty()) return items
        val episodeTexts =
            HsSupabaseClient.fetchMovieEpisodeTexts(HsBuiltInProviderIdentity.YANHH3D)
        return YanHH3DEpisodeText.apply(items, episodeTexts)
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

    private data class SitePage(
        val html: String,
        val url: String,
        val origin: String,
    )

    private companion object {
        const val DOMAIN_RETRY_COUNT = 2
        const val USER_AGENT = "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36"
    }
}
