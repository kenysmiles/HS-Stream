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
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.encode
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.objects
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.text
import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer

class YanHH3DProvider : MainAPI() {
    override var name = "YANHH3D"
    override var mainUrl = "https://hsstream.local/yanhh3d"
    override var lang = "vi"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = !BuildConfig.Q10_LITE
    override val hasChromecastSupport = !BuildConfig.Q10_LITE
    override val supportedTypes = setOf(TvType.Anime, TvType.Cartoon, TvType.TvSeries)
    override val mainPage = listOf(MainPageData("Phim mới cập nhật", "latest", true))
    override val getMainPageTimeoutMs = 15_000L
    override val searchTimeoutMs = 15_000L
    override val loadTimeoutMs = 20_000L

    private val apiRoot: String get() = BuildConfig.SUPABASE_URL.trimEnd('/') + "/rest/v1"
    private val headers: Map<String, String> get() = mapOf(
        "apikey" to BuildConfig.SUPABASE_ANON_KEY,
        "Authorization" to "Bearer ${BuildConfig.SUPABASE_ANON_KEY}",
        "Accept" to "application/json"
    )

    private fun ensureConfigured() {
        check(BuildConfig.SUPABASE_URL.isNotBlank() && BuildConfig.SUPABASE_ANON_KEY.isNotBlank()) {
            "YANHH3D chưa được cấu hình Supabase publishable/anon key"
        }
    }

    private suspend fun getArray(pathAndQuery: String): JSONArray {
        ensureConfigured()
        return JSONArray(app.get("$apiRoot/$pathAndQuery", headers = headers).text)
    }

    private fun movieResponse(movie: JSONObject): SearchResponse {
        val id = movie.opt("id")?.toString().orEmpty()
        val title = movie.text("title") ?: "Không rõ tên"
        return newMovieSearchResponse(title, "$mainUrl/movie/${encode(id)}", TvType.Anime) {
            posterUrl = movie.text("image")
        }
    }

    private suspend fun catalog(page: Int, search: String? = null, pageSize: Int): List<SearchResponse> {
        val offset = (page.coerceAtLeast(1) - 1) * pageSize
        val normalized = search?.let(::normalizeSearch)
        val query = buildString {
            append("movies?source=eq.yanhh3d")
            if (!normalized.isNullOrBlank()) append("&search_title=ilike.*${encode(normalized)}*")
            append("&select=id,title,image,ep_text,lang")
            append("&order=last_seen.desc,id.asc&limit=$pageSize&offset=$offset")
        }
        return getArray(query).objects().map(::movieResponse)
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val items = catalog(page, pageSize = 15)
        return newHomePageResponse(
            listOf(HomePageList("Phim mới cập nhật", items)),
            hasNext = items.size == 15
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val items = catalog(page, search = query, pageSize = 24)
        return newSearchResponseList(items, hasNext = items.size == 24)
    }

    override suspend fun search(query: String): List<SearchResponse> = search(query, 1).items

    override suspend fun quickSearch(query: String): List<SearchResponse> =
        catalog(1, search = query, pageSize = 15)

    override suspend fun load(url: String) = run {
        val movieId = java.net.URLDecoder.decode(url.substringAfterLast('/'), Charsets.UTF_8.name())
        val movie = getArray("movies?id=eq.${encode(movieId)}&select=*&limit=1").objects().firstOrNull()
            ?: return@run null
        val episodeRows = getArray(
            "episodes?movie_id=eq.${encode(movieId)}" +
                "&select=id,tvg_id,tvg_name,group_title,group_logo,tvg_logo,stream_url,sort_order" +
                "&order=sort_order.asc,id.asc&limit=1000"
        ).objects()
        val episodes = episodeRows.mapIndexedNotNull { index, row ->
            val streamUrl = row.text("stream_url") ?: return@mapIndexedNotNull null
            val episodeId = row.text("tvg_id") ?: row.opt("id")?.toString() ?: "episode-$index"
            val episodeName = row.text("tvg_name") ?: "Tập ${index + 1}"
            val payload = JSONObject()
                .put("schemaVersion", 2)
                .put("providerId", name)
                .put("mediaId", movieId)
                .put("episodeId", episodeId)
                .put("legacyChannelId", episodeId)
                .put("dubStatus", "thuyet-minh")
                .put("streamUrl", streamUrl)
                .toString()
            newEpisode(payload) {
                name = episodeName
                episode = HsProviderSupport.episodeNumber(episodeName, index + 1)
                posterUrl = row.text("tvg_logo") ?: row.text("group_logo") ?: movie.text("image")
            }
        }
        val title = movie.text("title") ?: "Không rõ tên"
        newTvSeriesLoadResponse(title, url, TvType.Anime, episodes) {
            posterUrl = movie.text("image")
            backgroundPosterUrl = movie.text("image")
            plot = movie.text("content") ?: movie.text("description")
            uniqueUrl = "$mainUrl/movie/$movieId"
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = JSONObject(data)
        val streamUrl = payload.getString("streamUrl")
        callback(newExtractorLink(name, "YANHH3D", streamUrl, inferType(streamUrl)) {
            quality = if (BuildConfig.Q10_LITE) 720 else 1080
            headers = mapOf(
                "User-Agent" to "Mozilla/5.0 (Android; HS Stream)",
                "Accept" to "*/*"
            )
        })
        return true
    }

    private fun inferType(url: String): ExtractorLinkType = when {
        url.substringBefore('?').endsWith(".m3u8", true) -> ExtractorLinkType.M3U8
        url.substringBefore('?').endsWith(".mpd", true) -> ExtractorLinkType.DASH
        // YANHH3D serves HLS playlists through playlist.php, so the file suffix
        // cannot be used to infer a progressive video stream.
        url.substringBefore('?').endsWith(".php", true) -> ExtractorLinkType.M3U8
        else -> ExtractorLinkType.VIDEO
    }

    private fun normalizeSearch(value: String): String = Normalizer
        .normalize(value.lowercase().trim(), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
        .replace('đ', 'd')
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
        .replace(Regex("\\s+"), " ")
}
