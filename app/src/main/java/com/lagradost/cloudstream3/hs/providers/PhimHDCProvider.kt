package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.Actor
import com.lagradost.cloudstream3.ActorData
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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import org.json.JSONObject

class PhimHDCProvider : MainAPI() {
    override var name = "PHIMHDC"
    override var mainUrl = "https://phimhdcss.com"
    override var lang = "vi"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = !BuildConfig.Q10_LITE
    override val hasChromecastSupport = !BuildConfig.Q10_LITE
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries, TvType.Anime)
    override val mainPage = listOf(
        MainPageData("Phim bộ mới", "danh-sach/phim-bo", true),
        MainPageData("Phim lẻ mới", "danh-sach/phim-le", true),
        MainPageData("Hoạt hình", "the-loai/hoat-hinh", true),
        MainPageData("Phim thuyết minh", "lang:thuyet-minh", true),
        MainPageData("Phim lồng tiếng", "lang:long-tieng", true),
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
            val res = fetchHtml("$origin$cleanPath", "$origin/")
            if (res != null) return res
        }
        val refreshed = HsTxtDomainResolver.resolveRemoteCandidates(PROVIDER_DOMAIN_ID, mainUrl)
            .filterNot { it in initial }
        for (origin in refreshed) {
            val res = fetchHtml("$origin$cleanPath", "$origin/")
            if (res != null) return res
        }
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
            timeout = 10,
        )
        if (!response.okhttpResponse.isSuccessful) {
            null
        } else {
            val body = response.text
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

    private fun toSearchResponse(item: PhimHDCHtmlParser.CatalogItem, origin: String): SearchResponse =
        newTvSeriesSearchResponse(item.title, "$origin/${item.slug}", TvType.TvSeries) {
            posterUrl = item.posterUrl.ifEmpty { null }
        }.withHsBadges(
            HsSearchCardBadges.parseFromTexts(
                *item.langBadges.toTypedArray(),
                episodeBadge = item.episodeBadge,
                defaultVietsub = true,
            ),
        )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val path = when (request.data) {
            "lang:thuyet-minh" -> "/?filter[language]=${encode("Thuyết Minh")}&filter[sort]=update&page=$page"
            "lang:long-tieng" -> "/?filter[language]=${encode("Lồng Tiếng")}&filter[sort]=update&page=$page"
            else -> "/${request.data}?page=$page"
        }
        val (origin, html) = fetchHtmlWithFailover(path)
            ?: throw ErrorLoadingException("PHIMHDC tạm thời không tải được dữ liệu.")
        val parsed = PhimHDCHtmlParser.parseCatalog(html, origin)
        return newHomePageResponse(
            request,
            parsed.items.map { toSearchResponse(it, origin) },
            parsed.hasNext,
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val filters = KKPhimSearchFilters.current
        val trimmed = query.trim()
        val langParam = when (filters.sortLang) {
            "vietsub" -> "Vietsub"
            "thuyet-minh" -> "Thuyết Minh"
            "long-tieng" -> "Lồng Tiếng"
            else -> ""
        }
        val path = if (trimmed.isNotEmpty()) {
            "/?search=${encode(trimmed)}&page=$page"
        } else {
            val categoryId = CATEGORY_ID_MAP[filters.category] ?: ""
            val regionId = COUNTRY_ID_MAP[filters.country] ?: ""
            val params = listOfNotNull(
                categoryId.takeIf(String::isNotEmpty)?.let { "filter[category]=$it" },
                regionId.takeIf(String::isNotEmpty)?.let { "filter[region]=$it" },
                filters.year.trim().takeIf(String::isNotEmpty)?.let { "filter[year]=${encode(it)}" },
                langParam.takeIf(String::isNotEmpty)?.let { "filter[language]=${encode(it)}" },
                "filter[sort]=update",
                "page=$page",
            ).joinToString("&")
            "/?$params"
        }

        val (origin, html) = fetchHtmlWithFailover(path)
            ?: throw ErrorLoadingException("PHIMHDC không tải được kết quả tìm kiếm.")
        val parsed = PhimHDCHtmlParser.parseCatalog(html, origin)
        val requiredBadge = when (filters.sortLang) {
            "vietsub" -> "P.Đề"
            "thuyet-minh" -> "T.Minh"
            "long-tieng" -> "L.Tiếng"
            else -> null
        }
        val filtered = if (requiredBadge != null) {
            parsed.items.filter { requiredBadge in it.langBadges }
        } else {
            parsed.items
        }
        return newSearchResponseList(
            filtered.map { toSearchResponse(it, origin) },
            hasNext = parsed.hasNext,
        )
    }

    override suspend fun load(url: String): LoadResponse? = coroutineScope {
        val slug = PhimHDCHtmlParser.slugFromUrl(url)
        if (slug.isEmpty()) return@coroutineScope null
        val (origin, html) = fetchHtmlWithFailover("/$slug") ?: return@coroutineScope null
        val detail = PhimHDCHtmlParser.parseDetail(html, origin, slug) ?: return@coroutineScope null
        val hydratedServers = hydrateMissingEpisodes(detail.servers, detail.ajaxEndpoint, origin, "$origin/$slug")

        val seasonNames = mutableListOf<SeasonData>()
        val episodes = hydratedServers.flatMapIndexed { svIdx, sv ->
            val season = svIdx + 1
            seasonNames += SeasonData(season, sv.name, null)
            sv.episodes.map { ep ->
                val payload = JSONObject()
                    .put("schemaVersion", 2)
                    .put("providerId", HsBuiltInProviderIdentity.PHIMHDC)
                    .put("mediaId", slug)
                    .put("settingsId", slug)
                    .put("episodeId", ep.slug)
                    .put("dubStatus", sv.dubStatus)
                    .put("serverName", sv.name)
                    .put("url", ep.url)
                    .put("referer", "$origin/$slug")
                    .toString()
                newEpisode(payload) {
                    name = ep.name
                    this.season = season
                    this.episode = ep.number
                    posterUrl = detail.posterUrl.ifEmpty { null }
                }
            }
        }

        newTvSeriesLoadResponse(detail.title, "$origin/$slug", TvType.TvSeries, episodes) {
            this.seasonNames = seasonNames
            this.uniqueUrl = "$origin/$slug"
            posterUrl = detail.posterUrl.ifEmpty { null }
            backgroundPosterUrl = detail.backdropUrl.ifEmpty { null }
            plot = detail.plot.ifEmpty { null }
            year = detail.year
            tags = detail.categories.takeIf { it.isNotEmpty() }
            actors = detail.countries.takeIf { it.isNotEmpty() }?.map { ActorData(Actor(it)) }
        }
    }

    private suspend fun hydrateMissingEpisodes(
        servers: List<PhimHDCHtmlParser.ServerEntry>,
        ajaxEndpoint: String,
        origin: String,
        referer: String,
    ): List<PhimHDCHtmlParser.ServerEntry> = coroutineScope {
        if (ajaxEndpoint.isBlank()) return@coroutineScope servers
        val jobs = servers.mapIndexedNotNull { idx, sv ->
            if (sv.total > sv.episodes.size) {
                idx to async {
                    runCatching {
                        val url = "$ajaxEndpoint?server=${encode(sv.ajaxServer)}&offset=0&limit=500"
                        val resp = app.get(
                            url,
                            headers = mapOf(
                                "User-Agent" to USER_AGENT,
                                "X-Requested-With" to "XMLHttpRequest",
                                "Referer" to referer,
                            ),
                            timeout = 6,
                        )
                        if (!resp.okhttpResponse.isSuccessful) return@runCatching null
                        val root = JSONObject(resp.text)
                        val arr = root.optJSONArray("episodes") ?: return@runCatching null
                        (0 until arr.length()).mapNotNull { i ->
                            val row = arr.optJSONObject(i) ?: return@mapNotNull null
                            val epUrl = PhimHDCHtmlParser.absolutize(row.optString("url"), origin)
                            if (epUrl.isEmpty()) return@mapNotNull null
                            val rawName = row.optString("name").trim().ifEmpty { (i + 1).toString() }
                            val epName = if (rawName.matches(Regex("^\\d+$"))) "Tập $rawName" else rawName
                            val epNum = HsProviderSupport.episodeNumber(epName, i + 1)
                            val epSlug = PhimHDCHtmlParser.slugFromUrl(epUrl).ifEmpty { "tap-$epNum" }
                            PhimHDCHtmlParser.EpisodeEntry(epName, epSlug, epNum, epUrl)
                        }.sortedBy(PhimHDCHtmlParser.EpisodeEntry::number)
                    }.getOrNull()
                }
            } else {
                null
            }
        }.toMap()

        if (jobs.isEmpty()) return@coroutineScope servers
        servers.mapIndexed { idx, sv ->
            val hydrated = jobs[idx]?.await()
            if (!hydrated.isNullOrEmpty()) sv.copy(episodes = hydrated) else sv
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean = coroutineScope {
        val payload = JSONObject(data)
        val rawEpUrl = payload.optString("url")
        val origin = HsTxtDomainResolver.activeOrigin(PROVIDER_DOMAIN_ID, mainUrl)
        val epUrl = HsTxtDomainResolver.rewriteOrigin(rawEpUrl, origin)
        val (_, html) = fetchHtml(epUrl, "$origin/") ?: return@coroutineScope false
        val servers = PhimHDCHtmlParser.parseWatchEncryptedServers(html)
        if (servers.isEmpty()) return@coroutineScope false

        val resolvedAll = servers.map { sv ->
            async { resolveSingleWatchServer(sv, origin, subtitleCallback, callback) }
        }.awaitAll()

        resolvedAll.any { it }
    }

    private suspend fun resolveSingleWatchServer(
        sv: PhimHDCHtmlParser.WatchServerLink,
        origin: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val url = sv.url.trim()
        val lowerUrl = url.lowercase()
        val host = url.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
        val label = sv.label
        val upperLabel = label.uppercase()

        if ("streamvsmov." in host || "VSM" in upperLabel) {
            val embedOrigin = HsCryptoJsAes.originOf(url) ?: "https://v8.streamvsmov.com"
            val html = runCatching {
                app.get(
                    url,
                    headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$embedOrigin/"),
                    timeout = 5,
                ).takeIf { it.okhttpResponse.isSuccessful }?.text
            }.getOrNull()
            val fallbackHash = Regex("""/video/([a-zA-Z0-9-]+)""").find(url)?.groupValues?.getOrNull(1).orEmpty()
            val master = html?.let { HsCryptoJsAes.extractVsMovMasterUrl(it, embedOrigin, fallbackHash) }
            if (!master.isNullOrBlank()) {
                callback(
                    newExtractorLink(name, "$label • HLS Sạch QC", master, ExtractorLinkType.M3U8) {
                        quality = if (BuildConfig.Q10_LITE) 720 else 1080
                        referer = "$embedOrigin/"
                        headers = mapOf("User-Agent" to USER_AGENT)
                    },
                )
            } else if (!isFrameBlockedHost(host)) {
                callback(
                    newExtractorLink(name, "$label • Embed", url, ExtractorLinkType.VIDEO) {
                        quality = 720
                        referer = "$embedOrigin/"
                        headers = HsEmbedPlayback.embedHeaders("$embedOrigin/")
                    },
                )
            }
            return true
        }

        if ("streamc.xyz" in host || upperLabel == "NC") {
            val embedOrigin = HsCryptoJsAes.originOf(url) ?: "https://embed13.streamc.xyz"
            val html = runCatching {
                app.get(
                    url,
                    headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$embedOrigin/"),
                    timeout = 5,
                ).takeIf { it.okhttpResponse.isSuccessful }?.text
            }.getOrNull()
            val directM3u8 = html?.replace("\\/", "/")?.let {
                Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""", RegexOption.IGNORE_CASE).find(it)?.value
            }
            if (!directM3u8.isNullOrBlank()) {
                callback(
                    newExtractorLink(name, "$label • HLS", directM3u8, ExtractorLinkType.M3U8) {
                        quality = if (BuildConfig.Q10_LITE) 720 else 1080
                        referer = "$embedOrigin/"
                        headers = mapOf("User-Agent" to USER_AGENT)
                    },
                )
            }
            callback(
                newExtractorLink(name, "$label • Embed", url, ExtractorLinkType.VIDEO) {
                    quality = 720
                    referer = "$embedOrigin/"
                    headers = HsEmbedPlayback.embedHeaders("$embedOrigin/")
                },
            )
            return true
        }

        if ("/player.php" in lowerUrl || ".m3u8" in lowerUrl || upperLabel in setOf("HD", "OP", "KK")) {
            val m3u8Url = resolvePlayerPhpUrl(url, origin)
            if (!m3u8Url.isNullOrBlank()) {
                val m3u8Origin = HsCryptoJsAes.originOf(m3u8Url) ?: origin
                callback(
                    newExtractorLink(name, "$label • HLS Sạch QC", m3u8Url, ExtractorLinkType.M3U8) {
                        quality = if (BuildConfig.Q10_LITE) 720 else 1080
                        referer = "$m3u8Origin/"
                        headers = mapOf("User-Agent" to USER_AGENT)
                    },
                )
                return true
            }
        }

        if (!isFrameBlockedHost(host)) {
            if (loadExtractor(url, origin, subtitleCallback, callback)) return true
            callback(
                newExtractorLink(name, "$label • Embed", url, ExtractorLinkType.VIDEO) {
                    quality = 720
                    referer = "$origin/"
                    headers = HsEmbedPlayback.embedHeaders("$origin/")
                },
            )
            return true
        }
        return false
    }

    private suspend fun resolvePlayerPhpUrl(url: String, origin: String): String? {
        val parsed = url.toHttpUrlOrNull() ?: return null
        if (parsed.encodedPath.endsWith(".m3u8", ignoreCase = true)) return url
        for (key in listOf("link", "url")) {
            val cand = parsed.queryParameter(key)?.trim().orEmpty()
            if (".m3u8" in cand.lowercase()) return cand
        }
        if ("/player.php" in parsed.encodedPath.lowercase()) {
            val html = fetchHtml(url, "$origin/")?.second ?: return null
            val norm = html.replace("\\/", "/")
            return Regex("""\burl\s*=\s*["'](https?://[^"']+\.m3u8[^"']*)["']""", RegexOption.IGNORE_CASE)
                .find(norm)?.groupValues?.getOrNull(1)?.trim()
        }
        return null
    }

    private fun isFrameBlockedHost(host: String): Boolean =
        FRAME_BLOCKED_HOSTS.any { blocked -> host == blocked || host.endsWith(".$blocked") }

    private companion object {
        const val PROVIDER_DOMAIN_ID = "phimhdc"
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36"
        val FRAME_BLOCKED_HOSTS = listOf(
            "tiktok.phimhdc.com",
            "tk.phimhdc.com",
            "streamxemphimhd.site",
            "phimhdc.com",
            "phimhdcss.com",
        )
        val CATEGORY_ID_MAP = mapOf(
            "chinh-kich" to "1", "tinh-cam" to "2", "gia-dinh" to "3", "hoat-hinh" to "4",
            "hai-huoc" to "5", "tam-ly" to "6", "tai-lieu" to "7", "phieu-luu" to "9",
            "hanh-dong" to "10", "kinh-di" to "12", "bi-an" to "13", "vien-tuong" to "14",
            "co-trang" to "15", "am-nhac" to "16", "khoa-hoc" to "17", "chien-tranh" to "18",
            "the-thao" to "19", "hoc-duong" to "20", "vo-thuat" to "21", "kinh-dien" to "22",
            "than-thoai" to "23", "hinh-su" to "37",
        )
        val COUNTRY_ID_MAP = mapOf(
            "thai-lan" to "1", "au-my" to "2", "nhat-ban" to "4", "trung-quoc" to "5",
            "han-quoc" to "6", "anh" to "7", "an-do" to "8", "phap" to "10",
            "nga" to "18", "dai-loan" to "22", "hong-kong" to "26", "viet-nam" to "79",
        )
    }
}
