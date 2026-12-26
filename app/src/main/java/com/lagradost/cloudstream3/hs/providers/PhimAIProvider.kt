package com.lagradost.cloudstream3.hs.providers

import android.util.Log
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.Episode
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
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.loadExtractor
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.ceil

/**
 * Built-in `PHIM AI` provider backed by `https://daoanhtong.com`.
 *
 * Exposes all 20 exact genres from `daoanhtong.com` as shelves, automatically merges
 * live RSS + cloud-bootstrap updates every 5 minutes, and keeps deterministic
 * cross-platform slugs matching `HS-Phim-Web` (`PhimAICatalogParser.php`).
 */
class PhimAIProvider : MainAPI() {
    override var name = PhimAICatalogParser.API_NAME
    override var mainUrl = PhimAICatalogParser.DEFAULT_ORIGIN
    override var lang = "vi"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = !BuildConfig.Q10_LITE
    override val hasChromecastSupport = !BuildConfig.Q10_LITE
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Anime, TvType.Movie)

    override val mainPage: List<MainPageData> = buildList {
        add(MainPageData("Tất cả • Mới cập nhật", "all", true))
        add(MainPageData("BXH Theo Tuần", "bxh_week", true))
        add(MainPageData("BXH Theo Tháng", "bxh_month", true))
        add(MainPageData("BXH Theo Năm", "bxh_year", true))
        for (cat in PhimAICatalogParser.CATEGORIES) {
            if (cat.id != "all") {
                add(MainPageData(cat.chipLabel, cat.id, true))
            }
        }
    }

    private data class ChannelInfo(val id: String, val name: String)

    private data class OverlayData(
        val videos: List<PhimAICatalogParser.VideoItem>,
        val overrides: Map<String, PhimAICatalogParser.SeriesOverride>,
        val fullSeriesSlugs: Set<String>,
    )

    private data class CachedEntry<T>(val data: T, val expiresAtMs: Long)

    private val mutex = Mutex()
    private var baseVideosCache: CachedEntry<List<PhimAICatalogParser.VideoItem>>? = null
    private var overlayCache: CachedEntry<OverlayData>? = null
    private var seriesCache: CachedEntry<List<PhimAICatalogParser.SeriesEntry>>? = null
    private val fbSourcesCache = LinkedHashMap<String, CachedEntry<List<Pair<String, String>>>>()

    private fun headers(): Map<String, String> = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "application/json, text/plain, */*",
        "Referer" to "${mainUrl.trimEnd('/')}/",
    )

    private suspend fun getSeriesIndex(): List<PhimAICatalogParser.SeriesEntry> = coroutineScope {
        val now = System.currentTimeMillis()
        mutex.withLock {
            seriesCache?.takeIf { it.expiresAtMs > now && it.data.isNotEmpty() }?.let {
                return@coroutineScope it.data
            }
        }

        val baseDef = async { fetchBaseVideos() }
        val overlayDef = async { fetchLiveOverlay() }
        val base = baseDef.await()
        val overlay = overlayDef.await()

        val built = PhimAICatalogParser.buildSeriesIndex(
            baseVideos = base,
            overlayVideos = overlay.videos,
            seriesOverrides = overlay.overrides,
            fullSeriesSlugs = overlay.fullSeriesSlugs,
            origin = mainUrl,
        )

        if (built.isNotEmpty()) {
            mutex.withLock {
                seriesCache = CachedEntry(built, System.currentTimeMillis() + INDEX_TTL_MS)
            }
        }
        built
    }

    private suspend fun fetchBaseVideos(): List<PhimAICatalogParser.VideoItem> {
        val now = System.currentTimeMillis()
        mutex.withLock {
            baseVideosCache?.takeIf { it.expiresAtMs > now && it.data.isNotEmpty() }?.let {
                return it.data
            }
        }

        val origin = mainUrl.trimEnd('/')
        for (path in listOf("/data/initialVideos.json", "/data/initialVideos_head.json")) {
            try {
                val resp = app.get("$origin$path", headers = headers(), timeout = 12)
                if (!resp.okhttpResponse.isSuccessful) continue
                val body = resp.text.trim().removePrefix("\uFEFF")
                if (!body.startsWith('[')) continue
                val arr = JSONArray(body)
                val items = ArrayList<PhimAICatalogParser.VideoItem>(arr.length())
                for (i in 0 until arr.length()) {
                    arr.optJSONObject(i)?.let(PhimAICatalogParser::parseVideoObject)?.let(items::add)
                }
                if (items.isNotEmpty()) {
                    val ttl = if (path == "/data/initialVideos.json") BASE_TTL_MS else 180_000L
                    mutex.withLock {
                        baseVideosCache = CachedEntry(items, System.currentTimeMillis() + ttl)
                    }
                    return items
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                Log.w(TAG, "PHIM AI base fetch failed for $path", error)
            }
        }

        return mutex.withLock { baseVideosCache?.data.orEmpty() }
    }

    private suspend fun fetchLiveOverlay(): OverlayData = coroutineScope {
        val now = System.currentTimeMillis()
        mutex.withLock {
            overlayCache?.takeIf { it.expiresAtMs > now }?.let {
                return@coroutineScope it.data
            }
        }

        val origin = mainUrl.trimEnd('/')
        val videos = mutableListOf<PhimAICatalogParser.VideoItem>()
        val overrides = HashMap<String, PhimAICatalogParser.SeriesOverride>()
        val fullSlugs = HashSet<String>()
        var channels = DEFAULT_CHANNELS

        try {
            val resp = app.get("$origin/api/public/cloud-bootstrap", headers = headers(), timeout = 6)
            if (resp.okhttpResponse.isSuccessful) {
                val root = JSONObject(resp.text.trim().removePrefix("\uFEFF"))
                root.optJSONArray("customVideos")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.let(PhimAICatalogParser::parseVideoObject)?.let(videos::add)
                    }
                }
                root.optJSONArray("seriesOverrides")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val ov = arr.optJSONObject(i) ?: continue
                        val sName = ov.optString("seriesName").trim()
                        if (sName.isNotEmpty()) {
                            overrides[PhimAICatalogParser.slugFromBaseName(sName)] =
                                PhimAICatalogParser.SeriesOverride(
                                    coverUrl = ov.optString("coverUrl").trim(),
                                    isFull = ov.optBoolean("isFull", false),
                                )
                        }
                    }
                }
                root.optJSONObject("settings")?.let { settings ->
                    settings.optJSONArray("fullSeriesNames")?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val sName = arr.optString(i).trim()
                            if (sName.isNotEmpty()) fullSlugs.add(PhimAICatalogParser.slugFromBaseName(sName))
                        }
                    }
                    settings.optJSONArray("channels")?.let { arr ->
                        val parsed = mutableListOf<ChannelInfo>()
                        for (i in 0 until arr.length()) {
                            val ch = arr.optJSONObject(i) ?: continue
                            val cid = ch.optString("id").trim()
                            val cname = ch.optString("name").trim()
                            val autoSync = ch.optBoolean("autoSync", true)
                            if (cid.isNotEmpty() && cname.isNotEmpty() && autoSync) {
                                parsed.add(ChannelInfo(cid, cname))
                            }
                        }
                        if (parsed.isNotEmpty()) channels = parsed
                    }
                }
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Log.w(TAG, "PHIM AI bootstrap failed, falling back to default channels", error)
        }

        val rssLists = channels.map { ch ->
            async<List<PhimAICatalogParser.VideoItem>> {
                try {
                    val url = "$origin/api/sync/rss?channelId=${encode(ch.id)}&channelName=${encode(ch.name)}"
                    val resp = app.get(url, headers = headers(), timeout = 5)
                    if (!resp.okhttpResponse.isSuccessful) return@async emptyList()
                    val root = JSONObject(resp.text.trim().removePrefix("\uFEFF"))
                    val arr = root.optJSONArray("videos") ?: return@async emptyList()
                    buildList(arr.length()) {
                        for (i in 0 until arr.length()) {
                            val obj = arr.optJSONObject(i) ?: continue
                            if (obj.optString("channelName").isBlank()) obj.put("channelName", ch.name)
                            if (obj.optString("channelId").isBlank()) obj.put("channelId", ch.id)
                            PhimAICatalogParser.parseVideoObject(obj)?.let(::add)
                        }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    emptyList()
                }
            }
        }.awaitAll()

        for (list in rssLists) videos.addAll(list)

        val result = OverlayData(videos, overrides, fullSlugs)
        mutex.withLock {
            overlayCache = CachedEntry(result, System.currentTimeMillis() + OVERLAY_TTL_MS)
        }
        result
    }

    private fun PhimAICatalogParser.SeriesEntry.toSearchResponse(rankPrefix: String? = null): SearchResponse {
        val originClean = mainUrl.trimEnd('/')
        val displayTitle = if (rankPrefix.isNullOrBlank()) title else "$rankPrefix $title"
        return newTvSeriesSearchResponse(
            name = displayTitle,
            url = "$originClean/phimai/$slug",
            type = if (episodeCount > 1) TvType.TvSeries else TvType.Movie,
        ) {
            posterUrl = this@toSearchResponse.posterUrl.ifBlank { null }
            year = this@toSearchResponse.year
        }
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val catId = PhimAICatalogParser.resolveCategorySlug(request.data)
        val index = getSeriesIndex()
        val safePage = page.coerceAtLeast(1)

        if (PhimAICatalogParser.isBxhCategory(catId)) {
            val period = when (catId) {
                "bxh_month" -> "month"
                "bxh_year" -> "year"
                else -> "week"
            }
            val ranked = PhimAICatalogParser.rankSeriesByPeriod(index, period)
            val totalPages = ceil(ranked.size / PER_PAGE.toDouble()).toInt().coerceAtLeast(1)
            val start = (safePage - 1) * PER_PAGE
            val slice = if (start >= ranked.size) emptyList() else ranked.subList(start, minOf(start + PER_PAGE, ranked.size))
            return newHomePageResponse(
                data = request,
                list = slice.map { r -> r.entry.toSearchResponse("#${r.rank}") },
                hasNext = safePage < totalPages,
            )
        }

        val filtered = if (catId == "all") index else index.filter { catId in it.genres }
        val totalPages = ceil(filtered.size / PER_PAGE.toDouble()).toInt().coerceAtLeast(1)
        val start = (safePage - 1) * PER_PAGE
        val slice = if (start >= filtered.size) emptyList() else filtered.subList(start, minOf(start + PER_PAGE, filtered.size))
        return newHomePageResponse(
            data = request,
            list = slice.map { it.toSearchResponse() },
            hasNext = safePage < totalPages,
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val needle = PhimAICatalogParser.foldText(query)
        val index = getSeriesIndex()
        val filtered = if (needle.isEmpty()) index else index.filter { PhimAICatalogParser.matchesQuery(it, needle) }
        val safePage = page.coerceAtLeast(1)
        val totalPages = ceil(filtered.size / PER_PAGE.toDouble()).toInt().coerceAtLeast(1)
        val start = (safePage - 1) * PER_PAGE
        val slice = if (start >= filtered.size) emptyList() else filtered.subList(start, minOf(start + PER_PAGE, filtered.size))
        return newSearchResponseList(
            list = slice.map { it.toSearchResponse() },
            hasNext = safePage < totalPages,
        )
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> =
        search(query, 1).items.take(10)

    override suspend fun load(url: String): LoadResponse? {
        val index = getSeriesIndex()
        if (index.isEmpty()) return null

        val httpUrl = url.toHttpUrlOrNull()
        val targetSlug = when {
            httpUrl != null && httpUrl.queryParameter("series")?.isNotBlank() == true ->
                PhimAICatalogParser.slugFromBaseName(httpUrl.queryParameter("series").orEmpty())
            else ->
                url.substringBefore('?').substringBefore('#').trimEnd('/').substringAfterLast('/')
        }.trim()

        val series = index.firstOrNull { it.slug == targetSlug }
            ?: index.firstOrNull { targetSlug.isNotEmpty() && it.slug.startsWith(targetSlug) }
            ?: return null

        val originClean = mainUrl.trimEnd('/')
        val serverEntries = mutableListOf<Pair<String, List<PhimAICatalogParser.EpisodeEntry>>>()
        if (series.fbEpisodes.isNotEmpty()) {
            serverEntries.add("Server FB (MP4)" to series.fbEpisodes)
        }
        for ((chName, eps) in series.ytGroups) {
            if (eps.isNotEmpty()) {
                serverEntries.add(chName.ifBlank { "YouTube" } to eps)
            }
        }

        val seasonNames = serverEntries.mapIndexed { idx, (label, _) ->
            SeasonData(idx + 1, label, null)
        }

        val episodes = mutableListOf<Episode>()
        serverEntries.forEachIndexed { svIdx, (svLabel, eps) ->
            val seasonNum = svIdx + 1
            eps.forEach { ep ->
                val payload = JSONObject()
                    .put("schemaVersion", 2)
                    .put("providerId", HsBuiltInProviderIdentity.PHIMAI)
                    .put("mediaId", series.slug)
                    .put("settingsId", series.slug)
                    .put("episodeId", ep.id)
                    .put("dubStatus", "thuyet-minh")
                    .put("fbUrl", ep.fbUrl.orEmpty())
                    .put("ytId", ep.ytId.orEmpty())
                    .put("referer", "$originClean/")
                    .toString()

                episodes.add(
                    newEpisode(payload) {
                        name = if (serverEntries.size > 1) "${ep.label} • $svLabel" else ep.label
                        season = seasonNum
                        episode = ep.number
                        posterUrl = series.posterUrl.ifBlank { null }
                    },
                )
            }
        }

        val detailUrl = "$originClean/phimai/${series.slug}"
        val plotText = series.description.ifBlank {
            "Phim hoạt hình 3D / Phim AI thuyết minh tiếng Việt cập nhật tự động từ ${series.channelName}."
        }
        val tagLabels = series.genres
            .filter { it != "all" }
            .mapNotNull { PhimAICatalogParser.categoryLabel(it).takeIf(String::isNotBlank) }
            .distinct()

        return newTvSeriesLoadResponse(
            name = series.title,
            url = detailUrl,
            type = if (series.episodeCount > 1) TvType.TvSeries else TvType.Movie,
            episodes = episodes,
        ) {
            this.seasonNames = seasonNames
            this.uniqueUrl = detailUrl
            posterUrl = series.posterUrl.ifBlank { null }
            backgroundPosterUrl = series.posterUrl.ifBlank { null }
            plot = plotText
            year = series.year
            tags = tagLabels
            val related = PhimAICatalogParser.findRelatedSeries(series, index)
            if (related.isNotEmpty()) {
                this.recommendations = related.map { it.toSearchResponse() }
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val payload = runCatching { JSONObject(data) }.getOrNull() ?: return false
        val fbUrl = payload.optString("fbUrl").trim()
        val ytId = payload.optString("ytId").trim()
        val originClean = mainUrl.trimEnd('/')
        var loaded = false

        if (fbUrl.startsWith("http", ignoreCase = true)) {
            val resolved = resolveFbMp4Sources(fbUrl)
            for ((label, mp4Url) in resolved) {
                val q = if ("HD" in label) Qualities.P720.value else Qualities.P480.value
                callback(
                    newExtractorLink(name, label, mp4Url, ExtractorLinkType.VIDEO) {
                        quality = q
                        this.referer = "$originClean/"
                        headers = mapOf("User-Agent" to USER_AGENT)
                    },
                )
                loaded = true
            }
        }

        if (ytId.isNotEmpty()) {
            val ytUrl = "https://www.youtube.com/watch?v=$ytId"
            loaded = loadExtractor(ytUrl, "$originClean/", subtitleCallback, callback) || loaded
        }

        return loaded
    }

    private suspend fun resolveFbMp4Sources(fbUrl: String): List<Pair<String, String>> {
        val now = System.currentTimeMillis()
        mutex.withLock {
            fbSourcesCache[fbUrl]?.takeIf { it.expiresAtMs > now && it.data.isNotEmpty() }?.let {
                return it.data
            }
        }

        val originClean = mainUrl.trimEnd('/')
        val out = mutableListOf<Pair<String, String>>()
        try {
            val resp = app.get(
                "$originClean/api/video/resolve-fb?url=${encode(fbUrl)}",
                headers = headers(),
                timeout = 10,
            )
            if (resp.okhttpResponse.isSuccessful) {
                val root = JSONObject(resp.text.trim().removePrefix("\uFEFF"))
                val hd = root.optString("hdSrc").trim()
                val sd = root.optString("sdSrc").trim()
                if (hd.startsWith("http", ignoreCase = true)) out.add("PHIM AI • HD MP4" to hd)
                if (sd.startsWith("http", ignoreCase = true) && sd != hd) out.add("PHIM AI • SD MP4" to sd)
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            Log.w(TAG, "PHIM AI resolve-fb failed for $fbUrl", error)
        }

        if (out.isNotEmpty()) {
            mutex.withLock {
                if (fbSourcesCache.size >= 80) {
                    val oldest = fbSourcesCache.keys.firstOrNull()
                    if (oldest != null) fbSourcesCache.remove(oldest)
                }
                fbSourcesCache[fbUrl] = CachedEntry(out, System.currentTimeMillis() + FB_CACHE_TTL_MS)
            }
        }
        return out
    }

    companion object {
        private const val TAG = "PhimAIProvider"
        private const val PER_PAGE = 24
        private const val INDEX_TTL_MS = 5 * 60 * 1000L
        private const val OVERLAY_TTL_MS = 5 * 60 * 1000L
        private const val BASE_TTL_MS = 30 * 60 * 1000L
        private const val FB_CACHE_TTL_MS = 25 * 60 * 1000L
        private const val USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        private val DEFAULT_CHANNELS = listOf(
            ChannelInfo("UCZEwVlZsAYVCcCpE_cWuBpA", "Nâu Review"),
            ChannelInfo("UCFn9cKlGGfXLJLbTutk3CxA", "Nâu TV"),
            ChannelInfo("UCP0FzR9sme0lqUrM3OL_GIQ", "Mễ Lạc Review"),
            ChannelInfo("UCoygEVORiacAS8QvzBzzMFA", "Tiểu Hồ Review"),
            ChannelInfo("UCiXQa_qC9De8MxARRn6LZng", "Bụt Mê Phim"),
            ChannelInfo("UCzt_v3sW-kKEyokXZMrZ1YQ", "MyHope"),
            ChannelInfo("UC_VK0Fxfea_bMj-2SXwhbCA", "Lan Anh TV"),
            ChannelInfo("100075854061661", "2 Bee - True Honey"),
            ChannelInfo("UCHUdzeYtm8tttRXw_q6KZtg", "Tiểu Sói Hajiyue"),
        )
    }
}
