package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SeasonData
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.encode
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import okhttp3.Interceptor
import org.json.JSONObject

class PhimLongTiengProvider : MainAPI() {
    override var name = "PHIMLONGTIENG"
    override var mainUrl = "https://www.baprangtv.com"
    override var lang = "vi"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = !BuildConfig.Q10_LITE
    override val hasChromecastSupport = !BuildConfig.Q10_LITE
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)
    override val mainPage = listOf(
        MainPageData("Phim mới cập nhật", "/phim-moi-page-", true),
        MainPageData("Phim bộ", "/phim-bo/", true),
        MainPageData("Phim lẻ", "/phim-le/", true),
        MainPageData("Phim lồng tiếng", "/search/long-tieng/", true),
        MainPageData("Phim thuyết minh", "/search/thuyet-minh/", true),
    )
    override val getMainPageTimeoutMs = 30_000L
    override val searchTimeoutMs = 30_000L
    override val loadTimeoutMs = 30_000L

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor = Interceptor { chain ->
        val sanitized = KKPhimHlsSanitizer.interceptor.intercept(chain)
        if (extractorLink.type == ExtractorLinkType.VIDEO) {
            sanitized
        } else {
            YanHH3DPlayback.normalizeMediaResponse(sanitized)
        }
    }

    private suspend fun fetchHtmlWithFailover(pathAndQuery: String): Pair<String, String>? {
        val cleanPath = if (pathAndQuery.startsWith('/')) pathAndQuery else "/$pathAndQuery"
        val initial = HsTxtDomainResolver.candidateOrigins(PROVIDER_DOMAIN_ID, mainUrl)
        for (origin in initial) {
            fetchHtml("$origin$cleanPath", "$origin/")?.let { return it }
        }
        val refreshed = HsTxtDomainResolver.resolveRemoteCandidates(PROVIDER_DOMAIN_ID, mainUrl)
            .filterNot { it in initial }
        for (origin in refreshed) {
            fetchHtml("$origin$cleanPath", "$origin/")?.let { return it }
        }
        HsTxtDomainResolver.markCircuitOpen(PROVIDER_DOMAIN_ID)
        return null
    }

    private suspend fun fetchHtml(url: String, referer: String): Pair<String, String>? = try {
        val response = app.get(
            url,
            headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "text/html,application/xhtml+xml,*/*",
                "Referer" to referer,
            ),
            allowRedirects = true,
            timeout = 8,
        )
        if (!response.okhttpResponse.isSuccessful) {
            null
        } else {
            val body = response.text
            if ('<' !in body) return null
            val finalOrigin = HsTxtDomainResolver.normalizeOrigin(
                response.okhttpResponse.request.url.toString(),
            ) ?: HsTxtDomainResolver.activeOrigin(PROVIDER_DOMAIN_ID, mainUrl)
            HsTxtDomainResolver.remember(PROVIDER_DOMAIN_ID, finalOrigin)
            mainUrl = finalOrigin
            finalOrigin to body
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Throwable) {
        null
    }

    private fun buildPagePath(basePath: String, page: Int): String = when {
        '?' in basePath -> if (page <= 1) basePath else "$basePath&page=$page"
        basePath.endsWith("-page-") || basePath.endsWith("page=") ->
            "$basePath$page" + if ("page=" in basePath) "" else "/"
        page <= 1 -> basePath
        else -> "${basePath.trimEnd('/')}/$page"
    }

    private fun toSearchResponse(item: PhimLongTiengHtmlParser.CatalogItem, origin: String): SearchResponse {
        val movieUrl = "$origin${PhimLongTiengHtmlParser.pathFromSlug(item.slug)}"
        return newTvSeriesSearchResponse(item.title, movieUrl, TvType.TvSeries) {
            posterUrl = item.posterUrl.ifEmpty { null }
        }.withHsBadges(
            HsSearchCardBadges.parseFromTexts(
                *item.langBadges.toTypedArray(),
                episodeBadge = item.episodeBadge,
                defaultVietsub = false,
            ),
        )
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = buildPagePath(request.data, page.coerceAtLeast(1))
        val (origin, html) = fetchHtmlWithFailover(path)
            ?: throw ErrorLoadingException("Phim Lồng Tiếng tạm thời không kết nối được.")
        val parsed = PhimLongTiengHtmlParser.parseCatalog(html, origin)
        return newHomePageResponse(
            request,
            parsed.items.map { toSearchResponse(it, origin) },
            parsed.hasNext,
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val filters = KKPhimSearchFilters.current
        val trimmed = query.trim()
        val basePath = if (trimmed.isNotEmpty()) {
            "/?keyword=${encode(trimmed)}&do=phim&act=search"
        } else {
            when {
                filters.category.isNotBlank() -> "/the-loai/${encode(filters.category)}/"
                filters.country.isNotBlank() -> "/quoc-gia/${encode(filters.country)}/"
                filters.sortLang == "thuyet-minh" -> "/search/thuyet-minh/"
                filters.sortLang == "long-tieng" -> "/search/long-tieng/"
                filters.year.isNotBlank() -> "/phim-bo/${encode(filters.year)}/"
                else -> "/phim-moi-page-"
            }
        }
        val (origin, html) = fetchHtmlWithFailover(buildPagePath(basePath, page.coerceAtLeast(1)))
            ?: throw ErrorLoadingException("Phim Lồng Tiếng không tải được kết quả tìm kiếm.")
        val parsed = PhimLongTiengHtmlParser.parseCatalog(html, origin)
        val requiredBadge = when (filters.sortLang) {
            "long-tieng" -> "L.Tiếng"
            "thuyet-minh" -> "T.Minh"
            "vietsub" -> "P.Đề"
            else -> null
        }
        val rows = if (requiredBadge != null) {
            parsed.items.filter { requiredBadge in it.langBadges }
        } else {
            parsed.items
        }
        return newSearchResponseList(
            rows.map { toSearchResponse(it, origin) },
            hasNext = parsed.hasNext,
        )
    }

    override suspend fun load(url: String): LoadResponse? {
        val cleanSlug = HsBuiltInProviderIdentity.extractSettingsSlug(HsBuiltInProviderIdentity.PHIMLONGTIENG, url)
            ?: return null
        val moviePath = PhimLongTiengHtmlParser.pathFromSlug(cleanSlug)
        val (origin, html) = fetchHtmlWithFailover(moviePath) ?: return null
        val detail = PhimLongTiengHtmlParser.parseDetail(html, origin, cleanSlug) ?: return null

        var episodes = detail.inlineEpisodes
        if (episodes.isEmpty() && detail.watchUrl.isNotEmpty()) {
            val watchHtml = fetchHtml(detail.watchUrl, "$origin/")?.second
            if (!watchHtml.isNullOrBlank()) {
                episodes = PhimLongTiengHtmlParser.parseWatchEpisodes(watchHtml, origin)
            }
        }
        if (episodes.isEmpty() && detail.watchUrl.isNotEmpty()) {
            val epSlug = PhimLongTiengHtmlParser.slugFromUrl(detail.watchUrl).ifEmpty { "full" }
            episodes = listOf(PhimLongTiengHtmlParser.EpisodeEntry("Full", epSlug, 1, detail.watchUrl))
        }
        if (episodes.isEmpty()) return null

        val dubStatus = PhimLongTiengHtmlParser.normalizeDubStatus(detail.episodeCurrent)
        val seasonNames = listOf(SeasonData(1, "Server VIP", null))
        val mappedEpisodes = episodes.map { ep ->
            val payload = JSONObject()
                .put("schemaVersion", 2)
                .put("providerId", HsBuiltInProviderIdentity.PHIMLONGTIENG)
                .put("mediaId", cleanSlug)
                .put("settingsId", cleanSlug)
                .put("episodeId", ep.slug)
                .put("dubStatus", dubStatus)
                .put("serverName", "Server VIP")
                .put("url", ep.url)
                .put("referer", "$origin$moviePath")
                .toString()
            newEpisode(payload) {
                name = ep.name
                season = 1
                episode = ep.number
                posterUrl = detail.posterUrl.ifEmpty { null }
            }
        }

        val canonicalMovieUrl = "$origin$moviePath"
        return newTvSeriesLoadResponse(detail.title, canonicalMovieUrl, TvType.TvSeries, mappedEpisodes) {
            this.seasonNames = seasonNames
            this.uniqueUrl = canonicalMovieUrl
            posterUrl = detail.posterUrl.ifEmpty { null }
            backgroundPosterUrl = detail.backdropUrl.ifEmpty { null }
            plot = detail.plot.ifEmpty { null }
            year = detail.year
            tags = detail.categories.takeIf { it.isNotEmpty() }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = coroutineScope {
        val payload = JSONObject(data)
        val activeOrigin = HsTxtDomainResolver.activeOrigin(PROVIDER_DOMAIN_ID, mainUrl)
        val epUrl = HsTxtDomainResolver.rewriteOrigin(payload.optString("url"), activeOrigin)
        val (epOrigin, watchHtml) = fetchHtml(epUrl, "$activeOrigin/") ?: return@coroutineScope false
        val encrypted = PhimLongTiengHtmlParser.parseWatchEncryptedPayload(watchHtml)
        var emittedAny = false
        val seenUrls = HashSet<String>()

        if (encrypted.encryptedJson != null) {
            val iframeRaw = HsCryptoJsAes.decryptCryptoJsAes("Encrypt", encrypted.encryptedJson)
            val iframeUrl = iframeRaw?.let { PhimLongTiengHtmlParser.absolutize(it, epOrigin) }.orEmpty()
            if (iframeUrl.isNotEmpty()) {
                val iframeOrigin = HsCryptoJsAes.originOf(iframeUrl) ?: epOrigin
                val iframeHtml = fetchHtml(iframeUrl, "$epOrigin/")?.second
                if (!iframeHtml.isNullOrBlank()) {
                    val resolvedVars = mutableMapOf<String, String>()
                    for ((varName, fn) in PhimLongTiengHtmlParser.parseIframeEncryptedFunctions(iframeHtml)) {
                        HsCryptoJsAes.decryptCryptoJsAes(fn.passphrase, fn.json)?.let { decoded ->
                            resolvedVars[varName] = decoded
                        }
                    }
                    val spanServers = PhimLongTiengHtmlParser.parseIframeServerSpans(
                        iframeHtml,
                        iframeOrigin,
                        resolvedVars,
                    )
                    val spanJobs = spanServers.map { srv ->
                        async {
                            srv to resolveSpanServer(srv, iframeOrigin)
                        }
                    }.awaitAll()

                    for ((srv, extracted) in spanJobs) {
                        if (extracted != null && seenUrls.add(extracted.url)) {
                            if (extracted.isM3u8) {
                                callback(
                                    newExtractorLink(name, "${srv.label} • HLS", extracted.url, ExtractorLinkType.M3U8) {
                                        quality = if (BuildConfig.Q10_LITE) 720 else 1080
                                        referer = extracted.referer
                                        headers = mapOf("User-Agent" to USER_AGENT)
                                    },
                                )
                                emittedAny = true
                            } else {
                                val extractorMatched = loadExtractor(
                                    extracted.url,
                                    extracted.referer,
                                    subtitleCallback,
                                    callback,
                                )
                                if (!extractorMatched) {
                                    callback(
                                        newExtractorLink(name, "${srv.label} • Embed", extracted.url, ExtractorLinkType.VIDEO) {
                                            quality = 720
                                            referer = extracted.referer
                                            headers = HsEmbedPlayback.embedHeaders(extracted.referer)
                                        },
                                    )
                                }
                                emittedAny = true
                            }
                        }
                    }
                }
            }
        }

        if (encrypted.s2Src != null) {
            val s2Abs = PhimLongTiengHtmlParser.absolutize(encrypted.s2Src, epOrigin)
            val s2Target = HsCryptoJsAes.decodePltPlay2Hash(s2Abs) ?: s2Abs
            if (s2Target.isNotEmpty() && seenUrls.add(s2Target)) {
                callback(
                    newExtractorLink(name, "S2 • HLS Sạch QC", s2Target, ExtractorLinkType.M3U8) {
                        quality = if (BuildConfig.Q10_LITE) 720 else 1080
                        referer = "$epOrigin/"
                        headers = mapOf("User-Agent" to USER_AGENT)
                    },
                )
                emittedAny = true
            }
        }

        emittedAny
    }

    private suspend fun resolveSpanServer(
        srv: PhimLongTiengHtmlParser.IframeServerSpan,
        iframeOrigin: String,
    ): HsCryptoJsAes.PltExtractedStream? {
        HsCryptoJsAes.decodePltPlay2Hash(srv.url)?.let { direct ->
            return HsCryptoJsAes.PltExtractedStream(direct, "$iframeOrigin/", isM3u8 = true)
        }
        val lower = srv.url.lowercase()
        if ("abyss." in lower || "hydrax." in lower) {
            return HsCryptoJsAes.PltExtractedStream(srv.url, "$iframeOrigin/", isM3u8 = false)
        }
        val body = fetchHtml(srv.url, "$iframeOrigin/")?.second ?: return null
        return HsCryptoJsAes.extractPltEmbedStream(srv.url, body)
    }

    private companion object {
        const val PROVIDER_DOMAIN_ID = "phimlongtieng"
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36"
    }
}
