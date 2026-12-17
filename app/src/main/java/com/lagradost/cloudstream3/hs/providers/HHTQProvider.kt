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
import com.lagradost.cloudstream3.newAnimeSearchResponse
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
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

class HHTQProvider : MainAPI() {
    override var name = "HHTQ"
    override var mainUrl = "https://hhhtq.team"
    override var lang = "vi"
    override val hasMainPage = true
    override val hasQuickSearch = true
    override val hasDownloadSupport = !BuildConfig.Q10_LITE
    override val hasChromecastSupport = !BuildConfig.Q10_LITE
    override val supportedTypes = setOf(TvType.Anime, TvType.Movie)
    override val mainPage = listOf(
        MainPageData("Hoạt hình 3D mới", "show/4", true),
        MainPageData("Cổ trang / Tiên hiệp", "show/1", true),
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
            val finalOrigin = HsTxtDomainResolver.normalizeOrigin(
                response.okhttpResponse.request.url.toString(),
            ) ?: HsTxtDomainResolver.activeOrigin(PROVIDER_DOMAIN_ID, mainUrl)
            HsTxtDomainResolver.remember(PROVIDER_DOMAIN_ID, finalOrigin)
            mainUrl = finalOrigin
            finalOrigin to response.text
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Throwable) {
        null
    }

    private fun toSearchResponse(item: HHTQHtmlParser.CatalogItem, origin: String): SearchResponse =
        newAnimeSearchResponse(item.title, "$origin/phim/${item.slug}", TvType.Anime) {
            posterUrl = item.posterUrl.ifEmpty { null }
            episodeText = item.episodeBadge.ifBlank { null }
        }.withHsBadges(
            HsSearchCardBadges.parseFromTexts(
                item.episodeBadge,
                item.title,
                defaultVietsub = true,
            ),
        )

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val showId = if (request.data == "show/1") "1" else "4"
        val (origin, html) = fetchHtmlWithFailover("/show/${showId}--------${page.coerceAtLeast(1)}---/")
            ?: throw ErrorLoadingException("HHTQ tạm thời không tải được dữ liệu.")
        val parsed = HHTQHtmlParser.parseCatalog(html, origin)
        return newHomePageResponse(
            request,
            parsed.items.map { toSearchResponse(it, origin) },
            parsed.hasNext,
        )
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val trimmed = query.trim()
        val path = if (trimmed.isEmpty()) {
            "/show/4--------${page.coerceAtLeast(1)}---/"
        } else {
            "/vod/search/?wd=${encode(trimmed)}&page=${page.coerceAtLeast(1)}"
        }
        val (origin, html) = fetchHtmlWithFailover(path)
            ?: throw ErrorLoadingException("HHTQ không tải được kết quả tìm kiếm.")
        val parsed = HHTQHtmlParser.parseCatalog(html, origin)
        return newSearchResponseList(
            parsed.items.map { toSearchResponse(it, origin) },
            hasNext = parsed.hasNext,
        )
    }

    override suspend fun load(url: String): LoadResponse? {
        val cleanId = HsBuiltInProviderIdentity.extractSettingsSlug(HsBuiltInProviderIdentity.HHTQ, url)
            ?: return null
        val (origin, html) = fetchHtmlWithFailover("/phim/$cleanId/") ?: return null
        val detail = HHTQHtmlParser.parseDetail(html, origin, cleanId) ?: return null

        val seasonNames = mutableListOf<SeasonData>()
        val episodes = detail.servers.flatMapIndexed { svIdx, sv ->
            val season = svIdx + 1
            seasonNames += SeasonData(season, sv.name, null)
            sv.episodes.map { ep ->
                val payload = JSONObject()
                    .put("schemaVersion", 2)
                    .put("providerId", HsBuiltInProviderIdentity.HHTQ)
                    .put("mediaId", cleanId)
                    .put("settingsId", cleanId)
                    .put("episodeId", ep.slug)
                    .put("dubStatus", "vietsub")
                    .put("serverName", sv.name)
                    .put("url", ep.url)
                    .put("referer", "$origin/phim/$cleanId")
                    .toString()
                newEpisode(payload) {
                    name = ep.name
                    this.season = season
                    this.episode = ep.number
                    posterUrl = detail.posterUrl.ifEmpty { null }
                }
            }
        }

        return newTvSeriesLoadResponse(detail.title, "$origin/phim/$cleanId", TvType.Anime, episodes) {
            this.seasonNames = seasonNames
            this.uniqueUrl = "$origin/phim/$cleanId"
            posterUrl = detail.posterUrl.ifEmpty { null }
            backgroundPosterUrl = detail.posterUrl.ifEmpty { null }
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
        val origin = HsTxtDomainResolver.activeOrigin(PROVIDER_DOMAIN_ID, mainUrl)
        val epUrl = HsTxtDomainResolver.rewriteOrigin(payload.optString("url"), origin)
        val (_, mainHtml) = fetchHtml(epUrl, "$origin/") ?: return@coroutineScope false
        val parsedMain = HHTQHtmlParser.parseWatchPage(mainHtml, origin)

        val candidates = mutableListOf<Pair<String, String>>()
        parsedMain.playerUrl?.let { candidates += "Server Chính" to it }

        val backupPlayers = parsedMain.backupLinks
            .filter { it.url != epUrl }
            .map { link ->
                async {
                    val bHtml = fetchHtml(link.url, "$origin/")?.second ?: return@async null
                    val parsedBackup = HHTQHtmlParser.parseWatchPage(bHtml, origin)
                    parsedBackup.playerUrl?.let { link.label to it }
                }
            }
            .awaitAll()
            .filterNotNull()
        candidates += backupPlayers

        val resolved = candidates.distinctBy { it.second }.map { (label, rawPlayerUrl) ->
            async { emitHhtqPlayerUrl(rawPlayerUrl, label, origin, subtitleCallback, callback) }
        }.awaitAll()

        resolved.any { it }
    }

    private suspend fun emitHhtqPlayerUrl(
        rawPlayerUrl: String,
        serverLabel: String,
        origin: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        var playerUrl = HHTQHtmlParser.absolutize(rawPlayerUrl, origin)
        if (playerUrl.isEmpty()) return false
        if ("dailymotion.com/video/" in playerUrl) {
            playerUrl = playerUrl.replace("/video/", "/embed/video/")
        }

        if ("embed.cliphub.tv" in playerUrl) {
            val playlist = runCatching {
                val html = app.get(
                    playerUrl,
                    headers = mapOf("User-Agent" to USER_AGENT, "Referer" to "$origin/"),
                    timeout = 5,
                ).takeIf { it.okhttpResponse.isSuccessful }?.text.orEmpty()
                Regex("""let\s+playlist\s*=\s*`([^`]+)`""").find(html)?.groupValues?.getOrNull(1)?.trim()
            }.getOrNull()
            if (!playlist.isNullOrBlank() && playlist.startsWith("http", true)) {
                callback(
                    newExtractorLink(name, "$serverLabel • HLS", playlist, ExtractorLinkType.M3U8) {
                        quality = if (BuildConfig.Q10_LITE) 720 else 1080
                        referer = playerUrl
                        headers = mapOf("User-Agent" to USER_AGENT)
                    },
                )
                return true
            }
        }

        val rumbleMatch = Regex("""embed/v([^/?]+)""").find(playerUrl)
        if ("rumble.com" in playerUrl && rumbleMatch != null) {
            val rumbleHls = "https://rumble.com/hls-vod/${rumbleMatch.groupValues[1]}/playlist.m3u8?u=0&b=0"
            callback(
                newExtractorLink(name, "$serverLabel • Rumble HLS", rumbleHls, ExtractorLinkType.M3U8) {
                    quality = if (BuildConfig.Q10_LITE) 720 else 1080
                    referer = playerUrl
                    headers = mapOf("User-Agent" to USER_AGENT)
                },
            )
            return true
        }

        if (loadExtractor(playerUrl, origin, subtitleCallback, callback)) return true

        val hostTag = when {
            "dailymotion.com" in playerUrl -> "Dailymotion"
            "abyssplayer.com" in playerUrl || "abyss." in playerUrl -> "Abyss"
            "ok.ru" in playerUrl -> "OK.ru"
            "cliphub.tv" in playerUrl -> "Cliphub"
            else -> "Embed"
        }
        callback(
            newExtractorLink(name, "$serverLabel ($hostTag)", playerUrl, ExtractorLinkType.VIDEO) {
                quality = 720
                referer = "$origin/"
                headers = HsEmbedPlayback.embedHeaders("$origin/")
            },
        )
        return true
    }

    private companion object {
        const val PROVIDER_DOMAIN_ID = "hhtq"
        const val USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0.0.0 Safari/537.36"
    }
}
