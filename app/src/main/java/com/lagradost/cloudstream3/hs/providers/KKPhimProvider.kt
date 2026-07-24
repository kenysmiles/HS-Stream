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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup

class KKPhimProvider : MainAPI() {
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
            JSONObject(body)
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        Log.w(TAG, "KKPHIM request failed for $url", error)
        null
    }

    /**
     * Hedge fallback endpoints after a short delay. A degraded endpoint can no longer make
     * detail loading wait for its full timeout before the healthy endpoint is attempted.
     */
    private suspend fun json(vararg urls: String): JSONObject = coroutineScope {
        val candidates = urls.distinct()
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
        throw ErrorLoadingException(
            "KKPHIM đang tạm thời không trả về dữ liệu hợp lệ. Anh vui lòng thử kết nối lại."
        )
    }

    private fun dataObject(root: JSONObject): JSONObject = root.optJSONObject("data") ?: root

    private fun itemArray(root: JSONObject): JSONArray =
        dataObject(root).optJSONArray("items") ?: root.optJSONArray("items") ?: JSONArray()

    private fun movieResponse(movie: JSONObject): SearchResponse {
        val slug = movie.text("slug").orEmpty()
        val title = movie.text("name") ?: "Không rõ tên"
        val type = if (movie.text("type") == "single") TvType.Movie else TvType.TvSeries
        val url = "$mainUrl/phim/${encode(slug)}"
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
        }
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
            }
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
        val root = json(
            "$mainUrl/v1/api/phim/${encode(slug)}",
            "$mainUrl/phim/${encode(slug)}"
        )
        val detail = KKPhimDetailParser.parse(root) ?: return@run null
        buildLoadResponse(url, slug, detail)
    }

    internal suspend fun buildLoadResponse(
        url: String,
        slug: String,
        detail: KKPhimDetail,
    ): LoadResponse {
        val movie = detail.movie
        val mediaId = movie.text("_id") ?: slug
        val seasonNames = mutableListOf<SeasonData>()
        val episodes = detail.servers.flatMapIndexed { serverIndex, server ->
            val season = serverIndex + 1
            val serverName = server.name
            seasonNames += SeasonData(season, serverName, null)
            server.episodes.mapIndexed { episodeIndex, episodeData ->
                val episodeName = episodeData.name ?: "Tập ${episodeIndex + 1}"
                val episodeId = episodeData.id ?: "$season-${episodeIndex + 1}"
                val payload = streamPayload(
                    slug = slug,
                    mediaId = mediaId,
                    episodeId = episodeId,
                    serverName = serverName,
                    streamUrl = episodeData.streamUrl,
                    embedUrl = episodeData.embedUrl,
                ).toString()
                newEpisode(payload) {
                    name = episodeName
                    this.season = season
                    episode = HsProviderSupport.episodeNumber(episodeName, episodeIndex + 1)
                    posterUrl = imageUrl(movie.text("thumb_url") ?: movie.text("poster_url"))
                }
            }
        }
        val title = movie.text("name") ?: "Không rõ tên"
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
                        )
                    )
                }
            }
            val payload = JSONObject()
                .put("schemaVersion", 2)
                .put("providerId", HsBuiltInProviderIdentity.KKPHIM)
                .put("mediaId", mediaId)
                .put("settingsId", slug)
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
    ): JSONObject {
        val legacyChannelId = listOf("kkphim", slug, episodeId, serverName)
            .joinToString(":") { encode(it).replace("+", "%20") }
        return JSONObject()
            .put("schemaVersion", 2)
            .put("providerId", HsBuiltInProviderIdentity.KKPHIM)
            .put("mediaId", mediaId)
            .put("settingsId", slug)
            .put("episodeId", episodeId)
            .put("legacyChannelId", legacyChannelId)
            .put("dubStatus", normalizeServer(serverName))
            .put("serverName", serverName)
            .put("streamUrl", streamUrl.orEmpty())
            .put("embedUrl", embedUrl.orEmpty())
    }

    private fun applyMovieMetadata(response: LoadResponse, movie: JSONObject, slug: String) {
        response.posterUrl = imageUrl(movie.text("poster_url") ?: movie.text("thumb_url"))
        response.backgroundPosterUrl = imageUrl(movie.text("thumb_url") ?: movie.text("poster_url"))
        response.plot = movie.text("content")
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
        val streams = payload.optJSONArray("streams")?.objects() ?: listOf(payload)
        var loaded = false
        streams.forEach { stream ->
            val direct = stream.optString("streamUrl")
            val embed = stream.optString("embedUrl")
            val serverName = stream.optString("serverName", name)
            if (direct.isNotBlank()) {
                callback(newExtractorLink(name, serverName, direct, inferType(direct)) {
                    quality = if (BuildConfig.Q10_LITE) 720 else 1080
                    referer = "https://www.kkphim.com/"
                    headers = mapOf("User-Agent" to "Mozilla/5.0 (Android; HS Stream)")
                })
                loaded = true
            }
            if (embed.isNotBlank()) {
                loaded = loadExtractor(embed, mainUrl, subtitleCallback, callback) || loaded
            }
        }
        return loaded
    }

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

    private companion object {
        const val TAG = "KKPhimProvider"
        const val FALLBACK_HEDGE_DELAY_MS = 350L
        const val LANGUAGE_ROUTE_PREFIX = "lang:"
    }
}
