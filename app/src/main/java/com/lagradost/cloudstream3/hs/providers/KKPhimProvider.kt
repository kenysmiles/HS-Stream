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
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.encode
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.imageUrl
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.objects
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.text
import org.json.JSONArray
import org.json.JSONObject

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
        MainPageData("Hoạt hình", "hoat-hinh", true)
    )
    override val getMainPageTimeoutMs = 15_000L
    override val searchTimeoutMs = 15_000L
    override val loadTimeoutMs = 20_000L

    private suspend fun json(url: String): JSONObject = JSONObject(app.get(url).text)

    private fun dataObject(root: JSONObject): JSONObject = root.optJSONObject("data") ?: root

    private fun itemArray(root: JSONObject): JSONArray =
        dataObject(root).optJSONArray("items") ?: root.optJSONArray("items") ?: JSONArray()

    private fun movieResponse(movie: JSONObject): SearchResponse {
        val slug = movie.text("slug").orEmpty()
        val title = movie.text("name") ?: "Không rõ tên"
        val type = if (movie.text("type") == "single") TvType.Movie else TvType.TvSeries
        return newMovieSearchResponse(title, "$mainUrl/phim/${encode(slug)}", type) {
            posterUrl = imageUrl(movie.text("poster_url") ?: movie.text("thumb_url"))
            this.year = movie.optInt("year").takeIf { it > 0 }
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val url = if (request.data == "new") {
            "$mainUrl/v1/api/danh-sach?page=$page&limit=24"
        } else {
            "$mainUrl/v1/api/danh-sach/${request.data}?page=$page&limit=24"
        }
        val root = json(url)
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
        val root = json("$mainUrl/v1/api/phim/${encode(slug)}")
        val responseData = dataObject(root)
        val movie = responseData.optJSONObject("item")
            ?: root.optJSONObject("movie")
            ?: root.optJSONObject("item")
            ?: return@run null
        val mediaId = movie.text("_id") ?: slug
        val servers = movie.optJSONArray("episodes")
            ?: responseData.optJSONArray("episodes")
            ?: root.optJSONArray("episodes")
            ?: JSONArray()
        val seasonNames = mutableListOf<SeasonData>()
        val episodes = servers.objects().flatMapIndexed { serverIndex, server ->
            val season = serverIndex + 1
            val serverName = server.text("server_name") ?: "Máy chủ $season"
            seasonNames += SeasonData(season, serverName, null)
            (server.optJSONArray("server_data") ?: JSONArray()).objects().mapIndexedNotNull { episodeIndex, row ->
                val m3u8 = row.text("link_m3u8")
                val embed = row.text("link_embed")
                if (m3u8 == null && embed == null) return@mapIndexedNotNull null
                val episodeName = row.text("name") ?: "Tập ${episodeIndex + 1}"
                val episodeId = row.text("slug") ?: "$season-${episodeIndex + 1}"
                val legacyChannelId = listOf("kkphim", slug, episodeId, serverName)
                    .joinToString(":") { encode(it).replace("+", "%20") }
                val payload = JSONObject()
                    .put("schemaVersion", 2)
                    .put("providerId", name)
                    .put("mediaId", mediaId)
                    .put("episodeId", episodeId)
                    .put("legacyChannelId", legacyChannelId)
                    .put("dubStatus", normalizeServer(serverName))
                    .put("serverName", serverName)
                    .put("streamUrl", m3u8 ?: "")
                    .put("embedUrl", embed ?: "")
                    .toString()
                newEpisode(payload) {
                    name = episodeName
                    this.season = season
                    episode = HsProviderSupport.episodeNumber(episodeName, episodeIndex + 1)
                    posterUrl = imageUrl(movie.text("thumb_url") ?: movie.text("poster_url"))
                }
            }
        }
        val title = movie.text("name") ?: "Không rõ tên"
        val type = if (movie.text("type") == "single") TvType.Movie else TvType.TvSeries
        newTvSeriesLoadResponse(title, url, type, episodes) {
            posterUrl = imageUrl(movie.text("poster_url") ?: movie.text("thumb_url"))
            backgroundPosterUrl = imageUrl(movie.text("thumb_url") ?: movie.text("poster_url"))
            plot = movie.text("content")
            year = movie.optInt("year").takeIf { it > 0 }
            tags = movie.optJSONArray("category")?.objects()?.mapNotNull { it.text("name") }
            actors = movie.optJSONArray("actor")?.let { array ->
                (0 until array.length()).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }
            }?.map { com.lagradost.cloudstream3.ActorData(com.lagradost.cloudstream3.Actor(it)) }
            this.seasonNames = seasonNames
            uniqueUrl = "$mainUrl/phim/$slug"
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = JSONObject(data)
        val direct = payload.optString("streamUrl")
        val embed = payload.optString("embedUrl")
        val serverName = payload.optString("serverName", name)
        if (direct.isNotBlank()) {
            callback(newExtractorLink(name, serverName, direct, inferType(direct)) {
                quality = if (BuildConfig.Q10_LITE) 720 else 1080
                referer = "https://www.kkphim.com/"
                headers = mapOf("User-Agent" to "Mozilla/5.0 (Android; HS Stream)")
            })
            return true
        }
        return embed.isNotBlank() && loadExtractor(embed, mainUrl, subtitleCallback, callback)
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
}
