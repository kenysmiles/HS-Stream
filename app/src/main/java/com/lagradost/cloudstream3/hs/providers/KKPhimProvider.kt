package com.lagradost.cloudstream3.hs.providers

import android.util.Log
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageList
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
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.encode
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.imageUrl
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.objects
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.text
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Interceptor
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.text.Normalizer

open class KKPhimProvider : MainAPI() {
    override var name = "KKPHIM"
    override var mainUrl = "https://phimapi.com"
    override var lang = "vi"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = !BuildConfig.Q10_LITE
    override val hasChromecastSupport = !BuildConfig.Q10_LITE
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)
    override val mainPage = listOf(
        MainPageData("Phim mới cập nhật", "new", true),
        MainPageData("Phim bộ", "phim-bo", true),
        MainPageData("Phim lẻ", "phim-le", true),
        MainPageData("Hoạt hình", "hoat-hinh", true),
        MainPageData("Phim thuyết minh", "lang:thuyet-minh", true),
        MainPageData("Phim lồng tiếng", "lang:long-tieng", true),
    )
    override val getMainPageTimeoutMs = 30_000L
    override val searchTimeoutMs = 30_000L
    override val loadTimeoutMs = 30_000L
    protected open val playbackReferer = "https://www.kkphim.com/"

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor =
        KKPhimHlsSanitizer.interceptor

    private val apiHeaders
        get() = mapOf(
            "Accept" to "application/json, text/plain, */*",
            "User-Agent" to "Mozilla/5.0 (Android; HS Stream/${BuildConfig.VERSION_NAME})",
            "Referer" to "https://www.kkphim.com/"
        )

    private suspend fun fetchJson(url: String): JSONObject? = try {
        val response = app.get(
            url,
            headers = apiHeaders,
            allowRedirects = true,
            timeout = 7
        )
        val body = response.text.trim().removePrefix("\uFEFF")
        if (!response.okhttpResponse.isSuccessful || !body.startsWith('{')) {
            Log.w(
                TAG,
                "KKPHIM returned HTTP ${response.okhttpResponse.code} or non-JSON content for $url"
            )
            null
        } else {
            HsApiDomainResolver.remember(PROVIDER_DOMAIN_ID, response.okhttpResponse.request.url.toString())
            JSONObject(body)
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        Log.w(TAG, "KKPHIM request failed for $url", error)
        null
    }

    /**
     * Hedge fallback endpoints after a short delay, and refresh remote domain candidates from
     * Supabase if all known local endpoints fail.
     */
    private suspend fun json(vararg urls: String): JSONObject {
        val initialOrigins = HsApiDomainResolver.candidateOrigins(PROVIDER_DOMAIN_ID, mainUrl)
        val expandedInitial = expandOrigins(urls.toList(), initialOrigins)
        raceJsonUrls(expandedInitial)?.let { return it }

        val refreshedOrigins = HsApiDomainResolver.refreshRemoteCandidates(PROVIDER_DOMAIN_ID, mainUrl)
            .filterNot { it in initialOrigins }
        if (refreshedOrigins.isNotEmpty()) {
            val expandedRetry = expandOrigins(urls.toList(), refreshedOrigins)
            raceJsonUrls(expandedRetry)?.let { return it }
        }

        throw ErrorLoadingException(
            "KKPHIM đang tạm thời không trả về dữ liệu hợp lệ. Anh vui lòng thử kết nối lại."
        )
    }

    private fun expandOrigins(baseUrls: List<String>, origins: List<String>): List<String> =
        origins.flatMap { origin ->
            baseUrls.map { url -> HsApiDomainResolver.rewriteOrigin(url, origin) }
        }.distinct()

    private suspend fun raceJsonUrls(candidates: List<String>): JSONObject? = coroutineScope {
        if (candidates.isEmpty()) return@coroutineScope null
        val results = Channel<JSONObject?>(candidates.size)
        val jobs = candidates.mapIndexed { index, url ->
            launch {
                if (index > 0) delay(index * FALLBACK_HEDGE_DELAY_MS)
                results.send(fetchJson(url))
            }
        }
        repeat(candidates.size) {
            val result = results.receive()
            if (result != null) {
                jobs.forEach { job -> job.cancel() }
                return@coroutineScope result
            }
        }
        null
    }

    private fun dataObject(root: JSONObject): JSONObject = root.optJSONObject("data") ?: root

    private fun itemArray(root: JSONObject): JSONArray =
        dataObject(root).optJSONArray("items") ?: root.optJSONArray("items") ?: JSONArray()

    protected fun movieResponse(movie: JSONObject): SearchResponse {
        val slug = movie.text("slug").orEmpty()
        val title = movie.text("name") ?: "Không rõ tên"
        val type = if (movie.text("type") == "single" ||
            movie.optJSONObject("tmdb")?.text("type") == "movie"
        ) TvType.Movie else TvType.TvSeries
        val url = "$mainUrl/phim/${encode(slug)}"
        val badgeInfo = HsSearchCardBadges.parseFromTexts(
            movie.text("lang"),
            movie.text("language"),
            episodeBadge = movie.text("episode_current"),
        )
        return if (type == TvType.Movie) {
            newMovieSearchResponse(title, url, type) {
                posterUrl = imageUrl(movie.text("poster_url") ?: movie.text("thumb_url"))
                year = movie.optInt("year").takeIf { it > 0 }
            }
        } else {
            newTvSeriesSearchResponse(title, url, type) {
                posterUrl = imageUrl(movie.text("poster_url") ?: movie.text("thumb_url"))
                year = movie.optInt("year").takeIf { it > 0 }
            }
        }.withHsBadges(badgeInfo)
    }

    private suspend fun htmlHomePage(page: Int, request: MainPageRequest): HomePageResponse {
        val language = request.data.takeIf { it.startsWith(LANGUAGE_ROUTE_PREFIX) }
            ?.substringAfter(LANGUAGE_ROUTE_PREFIX)
        val siteUrl = if (language != null) {
            "https://img.phimapi.com/?sort_lang=${encode(language)}&page=$page"
        } else {
            val listSlug = if (request.data == "new") "phim-moi" else request.data
            "https://img.phimapi.com/danh-sach/$listSlug?page=$page"
        }
        val response = app.get(
            siteUrl,
            headers = apiHeaders,
            allowRedirects = true,
            timeout = 10
        )
        if (!response.okhttpResponse.isSuccessful) {
            throw ErrorLoadingException("KKPHIM đang bảo trì danh sách phim. Anh vui lòng thử lại sau.")
        }
        val document = Jsoup.parse(response.text, siteUrl)
        val type = if (request.data == "phim-le") TvType.Movie else TvType.TvSeries
        val items = document.select("tbody tr").mapNotNull { row ->
            val anchor = row.selectFirst("a.info-title") ?: return@mapNotNull null
            val slug = anchor.attr("href").substringBefore('?').substringAfterLast('/').trim()
            if (slug.isBlank()) return@mapNotNull null
            newMovieSearchResponse(anchor.text().trim(), "$mainUrl/phim/${encode(slug)}", type) {
                posterUrl = row.selectFirst(".poster-wrap img")?.absUrl("src")?.takeIf(String::isNotBlank)
                year = row.select("td").getOrNull(1)?.text()?.trim()?.toIntOrNull()
            }.withHsBadges(
                HsSearchCardBadges.parseFromTexts(
                    language,
                    row.select("td").getOrNull(2)?.text(),
                    defaultVietsub = language == null,
                ),
            )
        }.take(24)
        if (items.isEmpty()) {
            throw ErrorLoadingException("KKPHIM chưa trả về danh sách phim. Anh vui lòng thử lại sau.")
        }
        Log.i(TAG, "Using the KKPHIM website fallback for ${request.data}, page $page")
        return newHomePageResponse(
            listOf(HomePageList(request.name, items)),
            document.selectFirst(".pagination a[rel=next]") != null
        )
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val root = try {
            when {
                request.data == "new" -> json(
                    "$mainUrl/danh-sach/phim-moi-cap-nhat?page=$page",
                    "$mainUrl/v1/api/danh-sach?page=$page&limit=24"
                )
                request.data.startsWith(LANGUAGE_ROUTE_PREFIX) -> {
                    val language = request.data.substringAfter(LANGUAGE_ROUTE_PREFIX)
                    json("$mainUrl/v1/api/danh-sach?page=$page&limit=24&sort_lang=${encode(language)}")
                }
                else -> json("$mainUrl/v1/api/danh-sach/${request.data}?page=$page&limit=24")
            }
        } catch (_: ErrorLoadingException) {
            return htmlHomePage(page, request)
        }
        val items = itemArray(root).objects().map(::movieResponse)
        val pagination = dataObject(root).optJSONObject("params")?.optJSONObject("pagination")
            ?: root.optJSONObject("pagination")
        val currentPage = pagination?.optInt("currentPage", page) ?: page
        val totalPages = pagination?.optInt("totalPages", 0)?.takeIf { it > 0 }
        val hasNext = totalPages?.let { currentPage < it } ?: items.isNotEmpty()
        return newHomePageResponse(listOf(HomePageList(request.name, items)), hasNext)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val filters = KKPhimSearchFilters.current
        val url = "$mainUrl/v1/api/tim-kiem?keyword=${encode(query.trim())}&page=$page&limit=24" +
            "&sort_field=${encode(filters.sortField)}&sort_type=${encode(filters.sortType)}" +
            filters.category.takeIf(String::isNotBlank)?.let { "&category=${encode(it)}" }.orEmpty() +
            filters.country.takeIf(String::isNotBlank)?.let { "&country=${encode(it)}" }.orEmpty() +
            filters.year.takeIf(String::isNotBlank)?.let { "&year=${encode(it)}" }.orEmpty() +
            filters.sortLang.takeIf(String::isNotBlank)?.let { "&sort_lang=${encode(it)}" }.orEmpty()
        val root = json(url)
        val items = itemArray(root).objects().map(::movieResponse)
        val pagination = dataObject(root).optJSONObject("params")?.optJSONObject("pagination")
        val total = pagination?.optInt("totalItems", 0) ?: 0
        val perPage = pagination?.optInt("totalItemsPerPage", 24)?.coerceAtLeast(1) ?: 24
        return newSearchResponseList(items, hasNext = page * perPage < total || items.size == 24)
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items
    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query, 1).items.take(15)

    override suspend fun load(url: String) = run {
        val slug = java.net.URLDecoder.decode(url.substringAfterLast('/'), Charsets.UTF_8.name())
        val detail = fetchDetailBySlugOrNull(slug) ?: return@run null
        buildLoadResponse(url, slug, detail)
    }

    internal open suspend fun fetchDetailBySlugOrNull(slug: String): KKPhimDetail? = try {
        val root = json(
            "$mainUrl/v1/api/phim/${encode(slug)}",
            "$mainUrl/phim/${encode(slug)}"
        )
        KKPhimDetailParser.parse(root)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    internal open suspend fun findMatchingSlugByTitle(title: String, year: Int): String? = try {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return null
        val root = json("$mainUrl/v1/api/tim-kiem?keyword=${encode(cleanTitle)}&page=1&limit=10")
        pickBestSlugMatch(itemArray(root).objects(), cleanTitle, year)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    internal suspend fun buildLoadResponse(
        url: String,
        slug: String,
        detail: KKPhimDetail,
    ): LoadResponse {
        val movie = detail.movie
        val mediaId = movie.text("_id") ?: slug
        val title = movie.text("name") ?: "Không rõ tên"
        val movieYear = movie.optInt("year").takeIf { it > 0 } ?: 0
        val seasonNames = mutableListOf<SeasonData>()
        val episodes = detail.servers.flatMapIndexed { serverIndex, server ->
            val season = serverIndex + 1
            val serverName = server.name
            seasonNames += SeasonData(season, serverName, null)
            server.episodes.mapIndexed { episodeIndex, episodeData ->
                val episodeName = episodeData.name ?: "Tập ${episodeIndex + 1}"
                val episodeId = episodeData.id ?: "$season-${episodeIndex + 1}"
                val epNum = HsProviderSupport.episodeNumber(episodeName, episodeIndex + 1)
                val payload = streamPayload(
                    slug = slug,
                    mediaId = mediaId,
                    episodeId = episodeId,
                    serverName = serverName,
                    streamUrl = episodeData.streamUrl,
                    embedUrl = episodeData.embedUrl,
                    movieTitle = title,
                    movieYear = movieYear,
                    episodeNumber = epNum,
                ).toString()
                newEpisode(payload) {
                    name = episodeName
                    this.season = season
                    episode = epNum
                    posterUrl = imageUrl(movie.text("thumb_url") ?: movie.text("poster_url"))
                }
            }
        }
        return if (detail.isSeries) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                applyMovieMetadata(this, movie, slug)
                this.seasonNames = seasonNames
            }
        } else {
            val streams = JSONArray()
            detail.servers.forEach { server ->
                server.episodes.forEachIndexed { episodeIndex, episodeData ->
                    streams.put(
                        streamPayload(
                            slug = slug,
                            mediaId = mediaId,
                            episodeId = episodeData.id ?: "movie-${episodeIndex + 1}",
                            serverName = server.name,
                            streamUrl = episodeData.streamUrl,
                            embedUrl = episodeData.embedUrl,
                            movieTitle = title,
                            movieYear = movieYear,
                            episodeNumber = 0,
                        )
                    )
                }
            }
            val payload = JSONObject()
                .put("schemaVersion", 2)
                .put("providerId", HsBuiltInProviderIdentity.providerId(name))
                .put("mediaId", mediaId)
                .put("settingsId", slug)
                .put("movieTitle", title)
                .put("movieYear", movieYear)
                .put("episodeNumber", 0)
                .put("streams", streams)
                .toString()
            newMovieLoadResponse(title, url, TvType.Movie, payload) {
                applyMovieMetadata(this, movie, slug)
            }
        }
    }

    private fun streamPayload(
        slug: String,
        mediaId: String,
        episodeId: String,
        serverName: String,
        streamUrl: String?,
        embedUrl: String?,
        movieTitle: String,
        movieYear: Int,
        episodeNumber: Int,
    ): JSONObject {
        val legacyChannelId = listOf(name.lowercase(), slug, episodeId, serverName)
            .joinToString(":") { encode(it).replace("+", "%20") }
        return JSONObject()
            .put("schemaVersion", 2)
            .put("providerId", HsBuiltInProviderIdentity.providerId(name))
            .put("mediaId", mediaId)
            .put("settingsId", slug)
            .put("episodeId", episodeId)
            .put("legacyChannelId", legacyChannelId)
            .put("dubStatus", normalizeServer(serverName))
            .put("serverName", serverName)
            .put("streamUrl", streamUrl.orEmpty())
            .put("embedUrl", embedUrl.orEmpty())
            .put("movieTitle", movieTitle)
            .put("movieYear", movieYear)
            .put("episodeNumber", episodeNumber)
    }

    private fun applyMovieMetadata(response: LoadResponse, movie: JSONObject, slug: String) {
        response.posterUrl = imageUrl(movie.text("poster_url") ?: movie.text("thumb_url"))
        response.backgroundPosterUrl = imageUrl(movie.text("thumb_url") ?: movie.text("poster_url"))
        response.plot = movie.text("content") ?: movie.text("description")
        response.year = movie.optInt("year").takeIf { it > 0 }
        response.tags = movie.optJSONArray("category")?.objects()?.mapNotNull { it.text("name") }
        response.actors = movie.optJSONArray("actor")?.let { array ->
            (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
        }?.map { com.lagradost.cloudstream3.ActorData(com.lagradost.cloudstream3.Actor(it)) }
        response.uniqueUrl = "$mainUrl/phim/$slug"
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = JSONObject(data)
        var loaded = emitPayloadLinks(payload, sourcePrefix = null, subtitleCallback, callback)

        val siblingName = when (name) {
            "KKPHIM" -> "NGUONC"
            "NGUONC" -> "KKPHIM"
            else -> null
        }
        val sibling = siblingName?.let { HsBuiltInProviders.resolve(it, null) as? KKPhimProvider }
        if (sibling != null) {
            val merged = loadSiblingServers(payload, sibling, subtitleCallback, callback)
            loaded = loaded || merged
        }
        return loaded
    }

    internal suspend fun emitPayloadLinks(
        payload: JSONObject,
        sourcePrefix: String?,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val streams = payload.optJSONArray("streams")?.objects() ?: listOf(payload)
        var loaded = false
        streams.forEach { stream ->
            val direct = stream.optString("streamUrl")
            val embed = stream.optString("embedUrl")
            val rawServer = stream.optString("serverName", name)
            val displayServer = if (sourcePrefix.isNullOrBlank()) {
                rawServer
            } else {
                "$sourcePrefix • $rawServer"
            }
            if (direct.isNotBlank()) {
                callback(newExtractorLink(name, displayServer, direct, inferType(direct)) {
                    quality = if (BuildConfig.Q10_LITE) 720 else 1080
                    referer = playbackReferer
                    headers = mapOf("User-Agent" to "Mozilla/5.0 (Android; HS Stream)")
                })
                loaded = true
            }
            if (embed.isNotBlank()) {
                loaded = loadEmbed(embed, displayServer, subtitleCallback, callback) || loaded
            }
        }
        return loaded
    }

    private suspend fun loadSiblingServers(
        payload: JSONObject,
        sibling: KKPhimProvider,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = withTimeoutOrNull(SIBLING_MERGE_TIMEOUT_MS) {
        val slug = payload.optString("settingsId").takeIf(String::isNotBlank)
        val movieTitle = payload.optString("movieTitle")
        val movieYear = payload.optInt("movieYear", 0)
        val episodeNumber = payload.optInt("episodeNumber", -1)

        var detail = slug?.let { sibling.fetchDetailBySlugOrNull(it) }?.takeIf { candidate ->
            movieTitle.isBlank() || titlesMatch(movieTitle, candidate.movie.text("name").orEmpty())
        }
        if (detail == null && movieTitle.isNotBlank()) {
            val matchedSlug = sibling.findMatchingSlugByTitle(movieTitle, movieYear)
            if (!matchedSlug.isNullOrBlank()) {
                detail = sibling.fetchDetailBySlugOrNull(matchedSlug)
            }
        }
        val resolvedDetail = detail ?: return@withTimeoutOrNull false

        val siblingStreams = JSONArray()
        resolvedDetail.servers.forEach { server ->
            val match = if (!resolvedDetail.isSeries || episodeNumber <= 0) {
                server.episodes.firstOrNull()
            } else {
                server.episodes.withIndex().firstOrNull { (idx, ep) ->
                    HsProviderSupport.episodeNumber(ep.name, idx + 1) == episodeNumber
                }?.value
            }
            if (match != null) {
                siblingStreams.put(
                    JSONObject()
                        .put("serverName", server.name)
                        .put("streamUrl", match.streamUrl.orEmpty())
                        .put("embedUrl", match.embedUrl.orEmpty())
                )
            }
        }
        if (siblingStreams.length() == 0) return@withTimeoutOrNull false
        val siblingPayload = JSONObject().put("streams", siblingStreams)
        sibling.emitPayloadLinks(siblingPayload, sourcePrefix = sibling.name, subtitleCallback, callback)
    } ?: false

    protected open suspend fun loadEmbed(
        url: String,
        serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = loadExtractor(url, mainUrl, subtitleCallback, callback)

    private fun normalizeServer(server: String): String {
        val value = server.lowercase()
        return when {
            "lồng tiếng" in value || "long tieng" in value -> "long-tieng"
            "thuyết minh" in value || "thuyet minh" in value -> "thuyet-minh"
            else -> "vietsub"
        }
    }

    private fun inferType(url: String): ExtractorLinkType = when {
        url.substringBefore('?').endsWith(".m3u8", true) -> ExtractorLinkType.M3U8
        url.substringBefore('?').endsWith(".mpd", true) -> ExtractorLinkType.DASH
        else -> ExtractorLinkType.VIDEO
    }

    internal companion object {
        const val TAG = "KKPhimProvider"
        private const val PROVIDER_DOMAIN_ID = "kkphim"
        const val FALLBACK_HEDGE_DELAY_MS = 350L
        private const val SIBLING_MERGE_TIMEOUT_MS = 4_500L
        const val LANGUAGE_ROUTE_PREFIX = "lang:"

        internal fun normalizeTitleForMatch(value: String): String {
            val folded = Normalizer.normalize(value.trim(), Normalizer.Form.NFD)
                .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
                .replace('đ', 'd')
                .replace('Đ', 'd')
                .lowercase()
            return folded
                .replace(Regex("[^a-z0-9\\s]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        internal fun titlesMatch(titleA: String, titleB: String): Boolean {
            val a = normalizeTitleForMatch(titleA)
            val b = normalizeTitleForMatch(titleB)
            return a.isNotEmpty() && b.isNotEmpty() && (a == b || a.contains(b) || b.contains(a))
        }

        internal fun pickBestSlugMatch(
            items: List<JSONObject>,
            targetTitle: String,
            targetYear: Int,
        ): String? {
            val normalizedTarget = normalizeTitleForMatch(targetTitle)
            if (normalizedTarget.isBlank()) return null
            val exactTitleMatches = items.filter {
                normalizeTitleForMatch(it.optString("name")) == normalizedTarget ||
                    normalizeTitleForMatch(it.optString("original_name")) == normalizedTarget
            }
            val chosen = if (targetYear > 0) {
                exactTitleMatches.firstOrNull { it.optInt("year") == targetYear }
                    ?: exactTitleMatches.firstOrNull()
            } else {
                exactTitleMatches.firstOrNull()
            }
            return chosen?.text("slug")
        }
    }
}
