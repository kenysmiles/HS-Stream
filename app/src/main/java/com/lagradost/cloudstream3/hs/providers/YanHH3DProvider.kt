package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SeasonData
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.hs.supabase.HsSupabaseClient
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import okhttp3.Request
import org.json.JSONObject
import java.net.URI
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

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
    // Leave room for a timed-out page, domain discovery, and one request on the new host.
    override val getMainPageTimeoutMs = 30_000L
    override val searchTimeoutMs = 30_000L
    override val loadTimeoutMs = 30_000L

    /**
     * Standard normally uses Cronet with a 15-second read timeout. YANHH3D 4K
     * segments can be much larger than that, so use OkHttp, retry temporary
     * proxy failures, and normalize disguised PNG/MPEG-TS segments before Media3
     * inspects the stream.
     */
    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor =
        Interceptor { chain ->
            val initialRequest = chain.request()
            val requestedUrl = initialRequest.url.toString().substringBefore('#')
            val cachedRefresh = refreshedMediaByStaleUrl[requestedUrl]
            var currentRequest = if (cachedRefresh != null && cachedRefresh.url != initialRequest.url.toString()) {
                initialRequest.newBuilder()
                    .url(cachedRefresh.url)
                    .apply {
                        mediaHeaders(cachedRefresh.referer).forEach { (key, value) -> header(key, value) }
                    }
                    .build()
            } else {
                initialRequest
            }

            var response = chain.proceed(currentRequest)
            var retryCount = 0
            while (
                retryCount < VIDEO_PROXY_RETRY_COUNT &&
                YanHH3DPlayback.shouldRetry(currentRequest.url.toString(), response.code)
            ) {
                response.close()
                response = chain.proceed(currentRequest)
                retryCount += 1
            }

            if (response.code in AUTH_EXPIRED_STATUS_CODES) {
                val wrapperContext = wrapperContextByMediaUrl[requestedUrl]
                val refreshed = wrapperContext?.let { refreshMediaSync(it, extractorLink.type) }
                if (refreshed != null && refreshed.url != currentRequest.url.toString()) {
                    rememberRefreshedMedia(requestedUrl, refreshed)
                    response.close()
                    currentRequest = currentRequest.newBuilder()
                        .url(refreshed.url)
                        .apply {
                            mediaHeaders(refreshed.referer).forEach { (key, value) -> header(key, value) }
                        }
                        .build()
                    response = chain.proceed(currentRequest)
                }
            }

            if (extractorLink.type == ExtractorLinkType.VIDEO) {
                response
            } else {
                YanHH3DPlayback.normalizeMediaResponse(response)
            }
        }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse =
        coroutineScope {
            val episodeTextsDeferred = async { fetchEpisodeTextsNonBlocking() }
            val catalogSitePage = requestCatalogPage(
                urlForDomain = { domain ->
                    "$domain/${request.data}?page=${page.coerceAtLeast(1)}"
                },
                requireNonEmpty = true,
            )
            val parsed = catalogSitePage.catalog
            val items = applyEpisodeTexts(parsed.items, episodeTextsDeferred.await())
            rememberLatestEpisodeHints(items)
            newHomePageResponse(
                listOf(HomePageList(request.name, items.map(::toSearchResponse))),
                hasNext = parsed.hasNext,
            )
        }

    override suspend fun search(query: String, page: Int): SearchResponseList =
        coroutineScope {
            val encodedQuery = URLEncoder.encode(query.trim(), Charsets.UTF_8.name())
            val episodeTextsDeferred = async { fetchEpisodeTextsNonBlocking() }
            val catalogSitePage = requestCatalogPage(
                urlForDomain = { domain ->
                    "$domain/search?keysearch=$encodedQuery&page=${page.coerceAtLeast(1)}"
                },
                requireNonEmpty = false,
            )
            val parsed = catalogSitePage.catalog
            val items = applyEpisodeTexts(parsed.items, episodeTextsDeferred.await())
            rememberLatestEpisodeHints(items)
            newSearchResponseList(items.map(::toSearchResponse), parsed.hasNext)
        }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun load(url: String) = coroutineScope {
        val mediaId = mediaSlugOf(url)
        val hintedEpisode = latestEpisodeHintBySlug[mediaId]

        val speculativeEpisodeDeferred = hintedEpisode?.let { epNumber ->
            async {
                pageOrNull {
                    requestEpisodePage(
                        episodeUrl = "$mainUrl/$mediaId/tap-$epNumber",
                        refererUrl = url,
                        requireSources = false,
                    )
                }
            }
        }

        val detailSitePage = pageOrNull {
            withResolvedDomain { domain ->
                val requestedUrl = YanHH3DDomainResolver.rewriteToActiveDomain(url, domain)
                val response = fetchHtmlResponse(requestedUrl, referer = null)
                val finalUrl = response.okhttpResponse.request.url.toString()
                val finalOrigin = requireNotNull(YanHH3DDomainResolver.originOf(finalUrl))
                val details = YanHH3DHtmlParser.parseDetails(response.text, finalOrigin)
                check(details.title.isNotBlank()) {
                    "YANHH3D detail response did not contain a valid title"
                }
                YanHH3DDomainResolver.remember(finalOrigin)
                mainUrl = finalOrigin
                DetailSitePage(details, finalUrl, finalOrigin)
            }
        } ?: run {
            speculativeEpisodeDeferred?.cancel()
            return@coroutineScope null
        }

        val details = detailSitePage.details
        val speculativeEpisode = speculativeEpisodeDeferred?.await()

        val episodeSitePage = details.watchUrl?.let { watchUrl ->
            if (
                speculativeEpisode != null &&
                episodeKeyOf(speculativeEpisode.url) == episodeKeyOf(watchUrl) &&
                speculativeEpisode.episodePage.episodes.isNotEmpty()
            ) {
                speculativeEpisode
            } else {
                getCachedEpisodePage(watchUrl) ?: pageOrNull {
                    requestEpisodePage(
                        episodeUrl = watchUrl,
                        refererUrl = detailSitePage.url,
                        requireSources = false,
                    )
                }
            }
        }

        val rawEpisodes = episodeSitePage?.episodePage.orEmptyEpisodes()
        val groups = rawEpisodes.map { it.group.ifBlank { "Vietsub" } }.distinct()
        val seasonNames = groups.mapIndexed { idx, grp -> SeasonData(idx + 1, grp, null) }
        val seasonByGroup = groups.withIndex().associate { (idx, grp) -> grp to (idx + 1) }

        val episodes = rawEpisodes.map { item ->
            val groupLabel = item.group.ifBlank { "Vietsub" }
            val seasonNum = seasonByGroup[groupLabel] ?: 1
            val payload = JSONObject()
                .put("schemaVersion", 2)
                .put("providerId", HsBuiltInProviderIdentity.YANHH3D)
                .put("mediaId", mediaId)
                .put("settingsId", mediaId)
                .put("episodeId", item.url.substringBefore('?').trimEnd('/').substringAfterLast('/'))
                .put("dubStatus", normalizeGroup(groupLabel))
                .put("url", item.url)
                .put("referer", detailSitePage.url)
                .put("group", groupLabel)
                .toString()
            newEpisode(payload) {
                name = if (groups.size > 1) "${item.name} • $groupLabel" else item.name
                season = seasonNum
                episode = item.number
                posterUrl = details.posterUrl
            }
        }

        newTvSeriesLoadResponse(details.title, detailSitePage.url, TvType.Anime, episodes) {
            this.seasonNames = seasonNames
            this.uniqueUrl = "${detailSitePage.origin}/$mediaId"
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
    ): Boolean = coroutineScope {
        val payload = JSONObject(data)
        val savedEpisodeUrl = payload.getString("url")
        val savedReferer = payload.optString("referer")

        // An episode opened from history may still carry the old hostname. Revalidate
        // the page before emitting any server URLs instead of reusing obsolete player data.
        val episodeSitePage = requestEpisodePage(
            episodeUrl = savedEpisodeUrl,
            refererUrl = savedReferer,
            requireSources = true,
        )

        val episodeUrl = episodeSitePage.url
        val page = episodeSitePage.episodePage
        var loaded = false

        // Resolve all distinct player wrappers in parallel instead of waiting for slow/dead third-party proxies.
        val resolvedByWrapperUrl = page.sources
            .map { it.url }
            .distinct()
            .associateWith { wrapperUrl ->
                async {
                    try {
                        resolvePlayerWrapperSources(wrapperUrl, episodeUrl)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Exception) {
                        logError(error)
                        emptyList()
                    }
                }
            }
            .mapValues { (_, deferred) -> deferred.await() }

        val emittedUrls = HashSet<String>()
        val unresolvedWrapperSources = mutableListOf<YanHH3DHtmlParser.SourceItem>()

        page.sources.forEach { source ->
            val resolvedSources = resolvedByWrapperUrl[source.url].orEmpty()
            if (resolvedSources.isNotEmpty()) {
                resolvedSources.forEach { (resolvedUrl, mediaReferer) ->
                    rememberWrapperContext(resolvedUrl, source.url, episodeUrl)
                    val type = inferLinkType(resolvedUrl)
                        ?: inferLinkType(source.url)
                        ?: if (YanHH3DPlayback.isProgressiveServer(source)) {
                            ExtractorLinkType.VIDEO
                        } else {
                            ExtractorLinkType.M3U8
                        }
                    val uniqueUrl = if (emittedUrls.add(resolvedUrl)) {
                        resolvedUrl
                    } else {
                        "$resolvedUrl#${source.serverKey}"
                    }
                    val baseHeaders = mediaHeaders(mediaReferer)
                    val requestHeaders = if (type == ExtractorLinkType.VIDEO) {
                        baseHeaders
                    } else {
                        baseHeaders + mapOf("Accept-Encoding" to "identity")
                    }
                    callback(
                        newExtractorLink(name, "YANHH3D ${source.name}", uniqueUrl, type) {
                            quality = qualityFrom(source.name)
                            this.referer = mediaReferer
                            headers = requestHeaders
                        },
                    )
                    loaded = true
                }
                return@forEach
            }

            val type = inferLinkType(source.url)
            if (!YanHH3DPlayback.isProgressiveServer(source) && isKnownPlayerWrapper(source.url)) {
                unresolvedWrapperSources += source
                return@forEach
            }

            if (type != null && type != ExtractorLinkType.M3U8 && !isKnownPlayerWrapper(source.url)) {
                callback(
                    newExtractorLink(name, "YANHH3D ${source.name}", source.url, type) {
                        quality = qualityFrom(source.name)
                        this.referer = episodeUrl
                        headers = mediaHeaders(episodeUrl)
                    },
                )
                loaded = true
            } else {
                loaded = loadExtractor(source.url, episodeUrl, subtitleCallback, callback) || loaded
            }
        }
        if (!loaded) {
            unresolvedWrapperSources.forEach { source ->
                callback(
                    newExtractorLink(
                        name,
                        "YANHH3D ${source.name}",
                        YanHH3DPlayback.proxyUrl(episodeUrl, source),
                        ExtractorLinkType.M3U8,
                    ) {
                        quality = qualityFrom(source.name)
                        headers = mapOf("Accept-Encoding" to "identity")
                    },
                )
                loaded = true
            }
        }
        loaded
    }

    private data class ResolvedMedia(val url: String, val referer: String)

    private suspend fun resolvePlayerWrapperSources(
        wrapperUrl: String,
        episodeUrl: String,
    ): List<ResolvedMedia> {
        repeat(WRAPPER_RESOLVE_ATTEMPTS) {
            val resolved = resolvePlayerWrapperSourcesOnce(wrapperUrl, episodeUrl)
            if (resolved.isNotEmpty()) return resolved
        }
        return emptyList()
    }

    private suspend fun resolvePlayerWrapperSourcesOnce(
        wrapperUrl: String,
        episodeUrl: String,
    ): List<ResolvedMedia> {
        val playerHeaders = mediaHeaders(episodeUrl)
        val response = try {
            app.get(
                wrapperUrl,
                headers = playerHeaders,
                referer = episodeUrl,
                timeout = PLAYER_WRAPPER_TIMEOUT_SECONDS,
            )
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            return emptyList()
        }
        if (!response.okhttpResponse.isSuccessful) return emptyList()
        val effectiveUrl = response.okhttpResponse.request.url.toString()
        val contentType = response.okhttpResponse.header("Content-Type").orEmpty()
        if (contentType.startsWith("video/", ignoreCase = true) &&
            inferLinkType(effectiveUrl) == ExtractorLinkType.VIDEO
        ) {
            response.okhttpResponse.close()
            return listOf(ResolvedMedia(effectiveUrl, episodeUrl))
        }
        val playerHtml = response.text
        if (YanHH3DPlayback.isStandardHlsPlaylist(playerHtml.toByteArray())) {
            return listOf(ResolvedMedia(effectiveUrl, episodeUrl))
        }
        return YanHH3DHtmlParser.parsePlayerSources(playerHtml, effectiveUrl).filter { candidate ->
            if (inferLinkType(candidate) == ExtractorLinkType.VIDEO) return@filter true
            try {
                val playlist = app.get(
                    candidate,
                    headers = mediaHeaders(effectiveUrl),
                    referer = effectiveUrl,
                    timeout = PLAYER_WRAPPER_TIMEOUT_SECONDS,
                )
                playlist.okhttpResponse.use {
                    it.isSuccessful && YanHH3DPlayback.isStandardHlsPlaylist(it.peekBody(8192).bytes())
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                false
            }
        }.map { ResolvedMedia(it, effectiveUrl) }
    }

    private suspend fun requestCatalogPage(
        urlForDomain: (String) -> String,
        requireNonEmpty: Boolean,
    ): CatalogSitePage = withResolvedDomain { domain ->
        val requestedUrl = urlForDomain(domain)
        YanHH3DDomainResolver.consumeProbedCatalog(requestedUrl)?.let { probed ->
            if (!requireNonEmpty || probed.catalog.items.isNotEmpty()) {
                mainUrl = probed.origin
                return@withResolvedDomain CatalogSitePage(
                    catalog = probed.catalog,
                    url = probed.finalUrl,
                    origin = probed.origin,
                )
            }
        }

        val response = fetchHtmlResponse(requestedUrl, referer = null)
        val finalUrl = response.okhttpResponse.request.url.toString()
        val finalOrigin = requireNotNull(YanHH3DDomainResolver.originOf(finalUrl))
        val catalog = YanHH3DHtmlParser.parseCatalog(response.text, finalOrigin)
        if (requireNonEmpty) {
            check(catalog.items.isNotEmpty()) {
                "YANHH3D response did not contain any catalog items"
            }
        }
        // An empty search can be legitimate, but is not proof of a new origin.
        if (catalog.items.isNotEmpty()) {
            YanHH3DDomainResolver.remember(finalOrigin)
            mainUrl = finalOrigin
        }
        CatalogSitePage(catalog, finalUrl, finalOrigin)
    }

    private suspend fun requestEpisodePage(
        episodeUrl: String,
        refererUrl: String,
        requireSources: Boolean,
    ): EpisodeSitePage = withResolvedDomain { domain ->
        val requestedUrl = YanHH3DDomainResolver.rewriteToActiveDomain(episodeUrl, domain)
        val referer = refererUrl.ifBlank { domain }.let {
            YanHH3DDomainResolver.rewriteToActiveDomain(it, domain)
        }
        val response = fetchHtmlResponse(requestedUrl, referer = referer)
        val finalUrl = response.okhttpResponse.request.url.toString()
        val finalOrigin = requireNotNull(YanHH3DDomainResolver.originOf(finalUrl))
        val parsed = YanHH3DHtmlParser.parseEpisodePage(response.text, finalOrigin)
        if (requireSources) {
            check(parsed.sources.isNotEmpty()) {
                "YANHH3D episode page did not contain any playable sources"
            }
        } else {
            check(parsed.episodes.isNotEmpty() || parsed.sources.isNotEmpty()) {
                "YANHH3D response did not contain an episode page"
            }
        }
        YanHH3DDomainResolver.remember(finalOrigin)
        mainUrl = finalOrigin
        EpisodeSitePage(parsed, finalUrl, finalOrigin).also(::cacheEpisodePage)
    }

    private suspend fun fetchHtmlResponse(
        url: String,
        referer: String?,
    ) = app.get(
        url,
        headers = mapOf(
            "User-Agent" to USER_AGENT,
            "Accept" to "text/html,application/xhtml+xml",
        ),
        referer = referer,
        cacheTime = 0,
        allowRedirects = true,
        timeout = PAGE_TIMEOUT_SECONDS,
    ).also { response ->
        check(response.isSuccessful) {
            "YANHH3D returned HTTP ${response.okhttpResponse.code}"
        }
    }

    private suspend fun <T> withResolvedDomain(block: suspend (String) -> T): T =
        YanHH3DDomainResolver.withFailover(
            resolve = YanHH3DDomainResolver::resolve,
            onFailure = YanHH3DDomainResolver::invalidate,
            request = block,
        )

    private suspend fun <T> pageOrNull(block: suspend () -> T): T? =
        try {
            block()
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }

    private fun toSearchResponse(item: YanHH3DHtmlParser.CatalogItem): SearchResponse =
        newAnimeSearchResponse(item.title, item.url, TvType.Anime) {
            posterUrl = item.posterUrl
            episodeText = item.badge
        }.withHsBadges(
            HsSearchCardBadges.parseFromTexts(
                item.badge,
                item.title,
                defaultVietsub = true,
            ),
        )

    private suspend fun fetchEpisodeTextsNonBlocking(): Map<String, String> {
        val fastResult = withTimeoutOrNull(EPISODE_TEXT_BUDGET_MS) {
            HsSupabaseClient.fetchMovieEpisodeTexts(HsBuiltInProviderIdentity.YANHH3D)
        }
        if (fastResult != null) return fastResult

        backgroundScope.launch {
            runCatching {
                HsSupabaseClient.fetchMovieEpisodeTexts(HsBuiltInProviderIdentity.YANHH3D)
            }
        }
        return emptyMap()
    }

    private fun applyEpisodeTexts(
        items: List<YanHH3DHtmlParser.CatalogItem>,
        episodeTexts: Map<String, String>,
    ): List<YanHH3DHtmlParser.CatalogItem> {
        if (items.isEmpty() || episodeTexts.isEmpty()) return items
        return YanHH3DEpisodeText.apply(items, episodeTexts)
    }

    private fun rememberLatestEpisodeHints(items: List<YanHH3DHtmlParser.CatalogItem>) {
        items.forEach { item ->
            val slug = mediaSlugOf(item.url)
            val badge = item.badge ?: return@forEach
            val epNum = extractEpisodeHint(badge) ?: return@forEach
            if (slug.isNotBlank() && epNum > 0) {
                latestEpisodeHintBySlug[slug] = epNum
            }
        }
    }

    private fun cacheEpisodePage(page: EpisodeSitePage) {
        val key = episodeKeyOf(page.url)
        if (key.isNotBlank()) {
            episodePageCache[key] = CachedEpisodePage(
                page = page,
                expiresAtMs = System.currentTimeMillis() + EPISODE_CACHE_TTL_MS,
            )
        }
    }

    private fun getCachedEpisodePage(url: String): EpisodeSitePage? {
        val key = episodeKeyOf(url)
        val cached = episodePageCache[key] ?: return null
        if (System.currentTimeMillis() > cached.expiresAtMs ||
            cached.page.origin != YanHH3DDomainResolver.activeOrigin()
        ) {
            episodePageCache.remove(key, cached)
            return null
        }
        return cached.page
    }

    private fun YanHH3DHtmlParser.EpisodePage?.orEmptyEpisodes(): List<YanHH3DHtmlParser.EpisodeItem> =
        this?.episodes.orEmpty()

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
        val host = URI(url).host.orEmpty()
        host.endsWith("fbcdn.cloud", ignoreCase = true) ||
            host.contains("streamrpt", ignoreCase = true)
    }.getOrDefault(false)

    private data class CatalogSitePage(
        val catalog: YanHH3DHtmlParser.CatalogPage,
        val url: String,
        val origin: String,
    )

    private data class DetailSitePage(
        val details: YanHH3DHtmlParser.Details,
        val url: String,
        val origin: String,
    )

    private data class EpisodeSitePage(
        val episodePage: YanHH3DHtmlParser.EpisodePage,
        val url: String,
        val origin: String,
    )

    private data class CachedEpisodePage(
        val page: EpisodeSitePage,
        val expiresAtMs: Long,
    )

    private fun rememberWrapperContext(
        mediaUrl: String,
        wrapperUrl: String,
        episodeUrl: String,
    ) {
        val cleanUrl = mediaUrl.substringBefore('#')
        if (wrapperContextByMediaUrl.size >= MAX_WRAPPER_CACHE_SIZE) {
            wrapperContextByMediaUrl.clear()
        }
        wrapperContextByMediaUrl[cleanUrl] = WrapperSourceContext(wrapperUrl, episodeUrl)
    }

    private fun rememberRefreshedMedia(staleUrl: String, refreshed: ResolvedMedia) {
        val cleanStaleUrl = staleUrl.substringBefore('#')
        if (refreshedMediaByStaleUrl.size >= MAX_WRAPPER_CACHE_SIZE) {
            refreshedMediaByStaleUrl.clear()
        }
        refreshedMediaByStaleUrl[cleanStaleUrl] = refreshed
    }

    private fun refreshMediaSync(
        ctx: WrapperSourceContext,
        preferredType: ExtractorLinkType,
    ): ResolvedMedia? = runCatching {
        val request = Request.Builder()
            .url(ctx.wrapperUrl)
            .apply {
                mediaHeaders(ctx.episodeUrl).forEach { (key, value) -> header(key, value) }
            }
            .build()
        app.baseClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@runCatching null
            val effectiveUrl = response.request.url.toString()
            val html = response.body.string()
            val candidates = YanHH3DHtmlParser.parsePlayerSources(html, effectiveUrl)
            val chosen = candidates.firstOrNull { inferLinkType(it) == preferredType }
                ?: candidates.firstOrNull()
                ?: return@runCatching null
            ResolvedMedia(chosen, effectiveUrl)
        }
    }.getOrNull()

    private data class WrapperSourceContext(
        val wrapperUrl: String,
        val episodeUrl: String,
    )

    internal companion object {
        private const val VIDEO_PROXY_RETRY_COUNT = 2
        private const val PAGE_TIMEOUT_SECONDS = 8L
        private const val PLAYER_WRAPPER_TIMEOUT_SECONDS = 8L
        private const val WRAPPER_RESOLVE_ATTEMPTS = 2
        private const val MAX_WRAPPER_CACHE_SIZE = 128
        private val AUTH_EXPIRED_STATUS_CODES = setOf(401, 403, 410)
        private const val EPISODE_TEXT_BUDGET_MS = 1_200L
        private const val EPISODE_CACHE_TTL_MS = 10 * 60 * 1_000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36"

        private val episodeHintRegex = Regex("""(?:tập\s*)?(\d{1,4})(?:\s*/\s*\d+)?""", RegexOption.IGNORE_CASE)
        private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val latestEpisodeHintBySlug = ConcurrentHashMap<String, Int>()
        private val episodePageCache = ConcurrentHashMap<String, CachedEpisodePage>()
        private val wrapperContextByMediaUrl = ConcurrentHashMap<String, WrapperSourceContext>()
        private val refreshedMediaByStaleUrl = ConcurrentHashMap<String, ResolvedMedia>()

        internal fun inferLinkType(url: String): ExtractorLinkType? {
            val path = url.substringBefore('#').substringBefore('?').lowercase()
            return when {
                path.endsWith(".m3u8") ||
                    path.contains(".m3u8/") ||
                    path.endsWith("/stream-plain") ||
                    path.endsWith("/stream") -> ExtractorLinkType.M3U8
                path.endsWith(".mpd") -> ExtractorLinkType.DASH
                path.endsWith(".mp4") || path.endsWith(".mkv") || path.endsWith(".webm") -> ExtractorLinkType.VIDEO
                else -> null
            }
        }

        internal fun extractEpisodeHint(badge: String): Int? =
            episodeHintRegex.find(badge)?.groupValues?.getOrNull(1)?.toIntOrNull()

        private fun mediaSlugOf(url: String): String =
            url.substringBefore('?').trimEnd('/').substringAfterLast('/')

        private fun episodeKeyOf(url: String): String =
            runCatching { URI(url).path.orEmpty().trimEnd('/') }
                .getOrDefault(url.substringBefore('?').trimEnd('/'))
    }
}
