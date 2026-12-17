package com.lagradost.cloudstream3.hs.providers

import android.util.Log
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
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
import okhttp3.Interceptor
import org.json.JSONObject

class VsMovProvider : KKPhimProvider() {
    override var name = "VSMOV"
    override var mainUrl = "https://vsmov.com"
    override val playbackReferer: String
        get() = "${HsTxtDomainResolver.activeOrigin(PROVIDER_DOMAIN_ID, mainUrl)}/"

    override val mainPage = listOf(
        MainPageData("Phim mới cập nhật", "danh-sach/phim-moi-cap-nhat", true),
        MainPageData("Phim bộ", "danh-sach/phim-bo", true),
        MainPageData("Phim lẻ", "danh-sach/phim-le", true),
        MainPageData("Hoạt hình", "the-loai/hoat-hinh", true),
    )

    override fun getVideoInterceptor(extractorLink: ExtractorLink): Interceptor = Interceptor { chain ->
        val sanitized = KKPhimHlsSanitizer.interceptor.intercept(chain)
        if (extractorLink.type == ExtractorLinkType.VIDEO) {
            sanitized
        } else {
            YanHH3DPlayback.normalizeMediaResponse(sanitized)
        }
    }

    private suspend fun tryRequest(origin: String, path: String): Pair<String, JSONObject>? = try {
        val response = app.get(
            "$origin/api/$path",
            headers = mapOf(
                "Accept" to "application/json, text/plain, */*",
                "User-Agent" to "Mozilla/5.0 (Android; HS Stream/${BuildConfig.VERSION_NAME})",
                "Referer" to "$origin/",
            ),
            allowRedirects = true,
            timeout = 10,
        )
        val body = response.text.trim().removePrefix("\uFEFF")
        if (!response.okhttpResponse.isSuccessful || !body.startsWith('{')) {
            null
        } else {
            val finalOrigin = HsTxtDomainResolver.normalizeOrigin(
                response.okhttpResponse.request.url.toString(),
            ) ?: origin
            HsTxtDomainResolver.remember(PROVIDER_DOMAIN_ID, finalOrigin)
            mainUrl = finalOrigin
            finalOrigin to JSONObject(body)
        }
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        Log.w(TAG, "VSMOV request failed for $origin/api/$path", error)
        null
    }

    private suspend fun request(path: String): Pair<String, JSONObject> {
        val initialOrigins = HsTxtDomainResolver.candidateOrigins(PROVIDER_DOMAIN_ID, mainUrl)
        for (origin in initialOrigins) {
            tryRequest(origin, path)?.let { return it }
        }
        val refreshed = HsTxtDomainResolver.resolveRemoteCandidates(PROVIDER_DOMAIN_ID, mainUrl)
            .filterNot { it in initialOrigins }
        for (origin in refreshed) {
            tryRequest(origin, path)?.let { return it }
        }
        throw ErrorLoadingException("VSMOV tạm thời không tải được dữ liệu.")
    }

    private fun normalizeMovieImages(movie: JSONObject, origin: String): JSONObject {
        for (key in listOf("poster_url", "thumb_url")) {
            val raw = movie.text(key) ?: continue
            if (!raw.startsWith("http://", true) && !raw.startsWith("https://", true)) {
                val abs = if (raw.startsWith("//")) "https:$raw" else "${origin.trimEnd('/')}/${raw.trimStart('/')}"
                movie.put(key, abs)
            }
        }
        return movie
    }

    private fun movies(root: JSONObject, origin: String) =
        root.optJSONArray("items")?.objects().orEmpty()
            .filter { it.text("slug") != null }
            .map { movieResponse(normalizeMovieImages(it, origin)) }

    private fun hasNextPage(root: JSONObject, page: Int): Boolean {
        val pag = root.optJSONObject("pagination") ?: return false
        val current = pag.optInt("currentPage", page)
        val total = pag.optInt("totalPages", 1)
        return current < total
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val sep = if ('?' in request.data) '&' else '?'
        val (origin, root) = request("${request.data}${sep}page=${page.coerceAtLeast(1)}")
        return newHomePageResponse(request, movies(root, origin), hasNextPage(root, page))
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val filters = KKPhimSearchFilters.current
        val trimmed = query.trim()
        val endpoint = when {
            trimmed.isNotEmpty() -> "tim-kiem?keyword=${encode(trimmed)}&page=$page"
            filters.category.isNotBlank() -> "the-loai/${encode(filters.category)}?page=$page"
            filters.country.isNotBlank() -> "quoc-gia/${encode(filters.country)}?page=$page"
            else -> "danh-sach/phim-moi-cap-nhat?page=$page"
        }
        val (origin, root) = request(endpoint)
        val items = NguonCProvider.filterAndSortSearchItems(
            root.optJSONArray("items")?.objects().orEmpty(),
            filters,
        ).filter { it.text("slug") != null }
            .map { movieResponse(normalizeMovieImages(it, origin)) }
        return newSearchResponseList(items, hasNext = hasNextPage(root, page))
    }

    override suspend fun load(url: String): LoadResponse? {
        val slug = url.toHttpUrlOrNull()?.pathSegments?.lastOrNull()?.takeIf(String::isNotBlank)
            ?: return null
        val (origin, root) = runCatching { request("phim/${encode(slug)}") }.getOrNull() ?: return null
        val detail = KKPhimDetailParser.parse(root) ?: return null
        normalizeMovieImages(detail.movie, origin)
        return buildLoadResponse(url, slug, detail)
    }

    override suspend fun fetchDetailBySlugOrNull(slug: String): KKPhimDetail? = try {
        val (origin, root) = request("phim/${encode(slug)}")
        val detail = KKPhimDetailParser.parse(root) ?: return null
        normalizeMovieImages(detail.movie, origin)
        detail
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    override suspend fun findMatchingSlugByTitle(title: String, year: Int): String? = try {
        val cleanTitle = title.trim()
        if (cleanTitle.isBlank()) return null
        val (_, root) = request("tim-kiem?keyword=${encode(cleanTitle)}&page=1")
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
        val clean = url.trim()
        if (clean.isEmpty()) return false
        val parsed = clean.toHttpUrlOrNull() ?: return super.loadEmbed(clean, serverName, subtitleCallback, callback)
        if ("streamvsmov." in parsed.host.lowercase()) {
            val embedOrigin = "${parsed.scheme}://${parsed.host}"
            val html = runCatching {
                app.get(
                    clean,
                    headers = mapOf(
                        "User-Agent" to "Mozilla/5.0 (Android; HS Stream/${BuildConfig.VERSION_NAME})",
                        "Accept" to "text/html,application/xhtml+xml,*/*",
                        "Referer" to "$embedOrigin/",
                    ),
                    timeout = 6,
                ).takeIf { it.okhttpResponse.isSuccessful }?.text
            }.getOrNull()

            if (!html.isNullOrBlank()) {
                val fallbackHash = Regex("""/video/([a-zA-Z0-9-]+)""").find(clean)?.groupValues?.getOrNull(1).orEmpty()
                val masterUrl = HsCryptoJsAes.extractVsMovMasterUrl(html, embedOrigin, fallbackHash)
                if (!masterUrl.isNullOrBlank()) {
                    callback(
                        newExtractorLink(name, "$serverName • HLS Sạch QC", masterUrl, ExtractorLinkType.M3U8) {
                            quality = if (BuildConfig.Q10_LITE) 720 else 1080
                            referer = "$embedOrigin/"
                            headers = mapOf("User-Agent" to "Mozilla/5.0 (Android; HS Stream)")
                        },
                    )
                }
            }

            callback(
                newExtractorLink(name, "$serverName • Embed", clean, ExtractorLinkType.VIDEO) {
                    quality = if (BuildConfig.Q10_LITE) 720 else 1080
                    referer = "$embedOrigin/"
                    headers = HsEmbedPlayback.embedHeaders("$embedOrigin/")
                },
            )
            return true
        }
        return super.loadEmbed(clean, serverName, subtitleCallback, callback)
    }

    private companion object {
        const val TAG = "VsMovProvider"
        const val PROVIDER_DOMAIN_ID = "vsmov"
    }
}
