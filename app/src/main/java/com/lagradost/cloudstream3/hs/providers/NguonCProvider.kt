package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.MainPageData
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.encode
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.objects
import com.lagradost.cloudstream3.hs.providers.HsProviderSupport.text
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import kotlinx.coroutines.CancellationException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONObject

class NguonCProvider : KKPhimProvider() {
    override var name = "NGUONC"
    override var mainUrl = "https://phim.nguonc.com"
    override val playbackReferer: String
        get() = "${HsApiDomainResolver.activeOrigin(PROVIDER_DOMAIN_ID, mainUrl)}/"
    override val mainPage = listOf(
        MainPageData("Phim mới cập nhật", "phim-moi-cap-nhat", true),
        MainPageData("Phim bộ", "danh-sach/phim-bo", true),
        MainPageData("Phim lẻ", "danh-sach/phim-le", true),
        MainPageData("Hoạt hình", "danh-sach/hoat-hinh", true),
        MainPageData("Phim thuyết minh", "ngon-ngu/thuyet-minh", true),
        MainPageData("Phim lồng tiếng", "ngon-ngu/long-tieng", true),
    )

    private suspend fun tryRequest(origin: String, path: String): JSONObject? = try {
        val response = app.get(
            "$origin/api/$path",
            headers = mapOf(
                "Accept" to "application/json, text/plain, */*",
                "User-Agent" to "Mozilla/5.0 (Android; HS Stream/${BuildConfig.VERSION_NAME})",
                "Referer" to "$origin/",
            ),
            timeout = 10,
        )
        val body = response.text.trim().removePrefix("\uFEFF")
        if (!response.okhttpResponse.isSuccessful || !body.startsWith('{')) {
            null
        } else {
            HsApiDomainResolver.remember(
                PROVIDER_DOMAIN_ID,
                response.okhttpResponse.request.url.toString(),
            )
            JSONObject(body)
        }
    } catch (error: CancellationException) {
        throw error
    } catch (_: Throwable) {
        null
    }

    private suspend fun request(path: String): JSONObject {
        val initialOrigins = HsApiDomainResolver.candidateOrigins(PROVIDER_DOMAIN_ID, mainUrl)
        for (origin in initialOrigins) {
            tryRequest(origin, path)?.let { return it }
        }

        val refreshedOrigins = HsApiDomainResolver.refreshRemoteCandidates(PROVIDER_DOMAIN_ID, mainUrl)
            .filterNot { it in initialOrigins }
        for (origin in refreshedOrigins) {
            tryRequest(origin, path)?.let { return it }
        }

        throw ErrorLoadingException("NGUONC tạm thời không tải được dữ liệu.")
    }

    private fun movies(root: JSONObject) = root.optJSONArray("items")?.objects().orEmpty()
        .filter { it.text("slug") != null }
        .map(::movieResponse)

    private fun hasNext(root: JSONObject, page: Int) =
        page < (root.optJSONObject("paginate")?.optInt("total_page") ?: page)

    override suspend fun getMainPage(page: Int, request: MainPageRequest) =
        request("films/${request.data}?page=$page").let { root ->
            newHomePageResponse(request, movies(root), hasNext(root, page))
        }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val filters = KKPhimSearchFilters.current
        val trimmed = query.trim()
        val root = if (trimmed.isBlank()) {
            request("films/${selectEmptyQueryPath(filters)}?page=$page")
        } else {
            request("films/search?keyword=${encode(trimmed)}&page=$page")
        }
        val filtered = filterAndSortSearchItems(
            root.optJSONArray("items")?.objects().orEmpty(),
            filters,
        ).filter { it.text("slug") != null }
        return newSearchResponseList(filtered.map(::movieResponse), hasNext = hasNext(root, page))
    }

    override suspend fun load(url: String): com.lagradost.cloudstream3.LoadResponse? {
        val slug = url.toHttpUrlOrNull()?.pathSegments?.lastOrNull()?.takeIf(String::isNotBlank)
            ?: return null
        val detail = fetchDetailBySlugOrNull(slug) ?: return null
        return buildLoadResponse(url, slug, detail)
    }

    override suspend fun fetchDetailBySlugOrNull(slug: String): KKPhimDetail? = try {
        val root = request("film/${encode(slug)}")
        val detail = KKPhimDetailParser.parse(root) ?: return null
        val movie = detail.movie
        val isMovie = movie.optJSONObject("tmdb")?.text("type") == "movie" ||
            (movie.optInt("total_episodes") == 1 && movie.text("current_episode").equals("full", true))
        if (isMovie) movie.put("type", "single")
        detail
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    override suspend fun findMatchingSlugByTitle(title: String, year: Int): String? = try {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return null
        val root = request("films/search?keyword=${encode(cleanTitle)}&page=1")
        pickBestSlugMatch(root.optJSONArray("items")?.objects().orEmpty(), cleanTitle, year)
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    override suspend fun loadEmbed(
        url: String,
        serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        if (!HsEmbedPlayback.isDirectEmbedWebViewHost(parsed.host)) {
            if (super.loadEmbed(url, serverName, subtitleCallback, callback)) {
                return true
            }
        }
        // StreamC (embed*.streamc.xyz) runs JWPlayer behind Stream Guard R25 + Cloudflare Turnstile
        // and feeds media via an internal JS loader rather than exposing a standalone .m3u8 URL.
        // Emit an embedded-WebView link so GeneratorPlayer renders it in a visible WebView UI.
        callback(
            newExtractorLink(name, serverName, url, ExtractorLinkType.VIDEO) {
                quality = if (BuildConfig.Q10_LITE) 720 else 1080
                referer = playbackReferer
                headers = HsEmbedPlayback.embedHeaders(playbackReferer)
            },
        )
        return true
    }

    internal companion object {
        private const val PROVIDER_DOMAIN_ID = "nguonc"

        internal fun selectEmptyQueryPath(filter: KKPhimSearchFilter): String = when {
            filter.category.isNotBlank() -> "the-loai/${encode(filter.category)}"
            filter.country.isNotBlank() -> "quoc-gia/${encode(filter.country)}"
            filter.year.isNotBlank() -> "nam-phat-hanh/${encode(filter.year)}"
            filter.sortLang.isNotBlank() -> "ngon-ngu/${encode(filter.sortLang)}"
            else -> "phim-moi-cap-nhat"
        }

        internal fun filterAndSortSearchItems(
            items: List<JSONObject>,
            filter: KKPhimSearchFilter,
        ): List<JSONObject> {
            val yearFilter = filter.year.trim().toIntOrNull()
            val langFilter = filter.sortLang.trim()
            val filtered = items.filter { item ->
                val matchesYear = yearFilter == null || item.optInt("year") == yearFilter
                val matchesLang = langFilter.isBlank() || matchesLanguage(item.optString("language"), langFilter)
                matchesYear && matchesLang
            }
            val comparator = when (filter.sortField) {
                "year" -> compareBy<JSONObject> { it.optInt("year", 0) }
                "_id" -> compareBy<JSONObject> { it.optString("slug") }
                else -> compareBy<JSONObject> { it.optString("modified") }
            }
            return if (filter.sortType.equals("asc", ignoreCase = true)) {
                filtered.sortedWith(comparator)
            } else {
                filtered.sortedWith(comparator.reversed())
            }
        }

        private fun matchesLanguage(rawLanguage: String, targetSlug: String): Boolean {
            val normalized = normalizeTitleForMatch(rawLanguage)
            if (normalized.isBlank()) return true
            return when (targetSlug.lowercase()) {
                "thuyet-minh" -> "thuyet minh" in normalized
                "long-tieng" -> "long tieng" in normalized
                "vietsub" -> "vietsub" in normalized
                else -> normalizeTitleForMatch(targetSlug) in normalized
            }
        }
    }
}
