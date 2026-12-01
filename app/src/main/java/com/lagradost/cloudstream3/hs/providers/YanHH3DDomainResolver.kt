package com.lagradost.cloudstream3.hs.providers

import androidx.preference.PreferenceManager
import com.google.common.net.InternetDomainName
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.hs.supabase.HsSupabaseClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Learn a new YANHH3D origin from redirects, announcements or the remote candidate list.
 * Only a successful, parseable catalog is enough to persist a discovered origin.
 */
internal object YanHH3DDomainResolver {
    const val DEFAULT_DOMAIN = "https://yanhh3d.you"
    private const val BOOTSTRAP_DOMAIN = "https://yanhh3d.now"

    private val builtInCandidates = listOf(
        "https://yanhh3d.pw",
        "https://yanhh3d.love",
        "https://yanhh3d.ac",
        "https://yanhh3d.me",
        "https://yanhh3d.de",
    )
    private val mutex = Mutex()

    @Volatile
    private var cachedDomain: CachedDomain? = null

    @Volatile
    private var cachedCatalogProbe: ProbedCatalogPage? = null

    internal data class ProbedCatalogPage(
        val requestedUrl: String,
        val finalUrl: String,
        val origin: String,
        val catalog: YanHH3DHtmlParser.CatalogPage,
        val cachedAtMs: Long,
    )

    suspend fun resolve(excludedOrigins: Set<String>): String? {
        activeOrigin()?.takeUnless(excludedOrigins::contains)?.let { return it }
        return mutex.withLock {
            activeOrigin()?.takeUnless(excludedOrigins::contains)
                ?.let { return@withLock it }

            val probe = findCatalog(
                localOrigins = listOfNotNull(manualDomain(), lastWorkingDomain(), DEFAULT_DOMAIN, BOOTSTRAP_DOMAIN),
                excludedOrigins = excludedOrigins,
                fetch = ::fetchDiscoveryPage,
                fallbackOrigins = { HsSupabaseClient.fetchProviderDomains(PROVIDER_ID) + builtInCandidates },
            ) ?: return@withLock null
            cachedCatalogProbe = probe
            remember(probe.origin)
            probe.origin
        }
    }

    fun activeOrigin(): String? = cachedDomain
        ?.takeIf { System.currentTimeMillis() - it.cachedAtMs < CACHE_TTL_MS }
        ?.origin

    /** A catalog may be healthy while the requested detail/episode fails. Retry a distinct origin. */
    internal suspend fun <T> withFailover(
        resolve: suspend (Set<String>) -> String?,
        onFailure: (String) -> Unit,
        request: suspend (String) -> T,
    ): T {
        val failed = linkedSetOf<String>()
        var lastError: Exception? = null
        for (attempt in 0 until MAX_REQUEST_ATTEMPTS) {
            val origin = resolve(failed.toSet()) ?: break
            if (origin in failed) break
            try {
                return request(origin)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                lastError = error
                failed.add(origin)
                onFailure(origin)
            }
        }
        throw lastError ?: IllegalStateException("Không tìm được tên miền YANHH3D đang hoạt động")
    }

    /**
     * Returns and clears the catalog page already downloaded during domain discovery if it
     * matches [requestedUrl] and is still fresh, avoiding a duplicate request on startup.
     */
    fun consumeProbedCatalog(requestedUrl: String): ProbedCatalogPage? {
        val probe = cachedCatalogProbe ?: return null
        val now = System.currentTimeMillis()
        if (now - probe.cachedAtMs > PROBED_CATALOG_TTL_MS) {
            cachedCatalogProbe = null
            return null
        }
        if (!probe.requestedUrl.equals(requestedUrl, ignoreCase = true)) {
            return null
        }
        cachedCatalogProbe = null
        return probe
    }

    @Synchronized
    fun invalidate(domain: String? = null) {
        if (domain == null || cachedDomain?.origin == originOf(domain)) {
            cachedDomain = null
            cachedCatalogProbe = null
        }
    }

    @Synchronized
    fun remember(domain: String) {
        val origin = originOf(domain) ?: return
        cachedDomain = CachedDomain(origin, System.currentTimeMillis())
        preferences()?.let { prefs ->
            if (prefs.getString(LAST_WORKING_DOMAIN_KEY, null) != origin) {
                prefs.edit().putString(LAST_WORKING_DOMAIN_KEY, origin).apply()
            }
        }
    }

    fun originOf(url: String): String? = url.trim().toHttpUrlOrNull()
        ?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.isProviderHost() }
        ?.let { "https://${it.host}" + if (it.port == 443) "" else ":${it.port}" }

    /** Matches saved detail/history URLs even before the active domain has been resolved. */
    fun matchesUrl(url: String?): Boolean =
        url?.trim()?.toHttpUrlOrNull()?.isProviderHost() == true

    /** Accepts either a host name or a complete HTTPS origin from the settings screen. */
    fun normalizeUserDomain(value: String): String? {
        val trimmed = value.trim()
        if (trimmed.isBlank()) return null
        val withScheme = if ("://" in trimmed) trimmed else "https://$trimmed"
        return originOf(withScheme)
    }

    fun rewriteToActiveDomain(url: String, activeDomain: String): String {
        val activeOrigin = originOf(activeDomain) ?: return url
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        if (uri.host == null && uri.scheme == null && uri.rawAuthority == null) {
            return runCatching { URI("$activeOrigin/").resolve(uri).toString() }.getOrDefault(url)
        }
        if (!matchesUrl(url)) return url

        val suffix = buildString {
            append(uri.rawPath?.ifBlank { "/" } ?: "/")
            uri.rawQuery?.let { append('?').append(it) }
            uri.rawFragment?.let { append('#').append(it) }
        }
        return activeOrigin + suffix
    }

    internal data class DiscoveryPage(val code: Int, val location: String? = null, val html: String = "")

    /** Race the independent discovery sources under one budget, not a timeout per source. */
    internal suspend fun findCatalog(
        localOrigins: List<String>,
        excludedOrigins: Set<String>,
        fetch: suspend (String) -> DiscoveryPage?,
        fallbackOrigins: suspend () -> List<String>,
    ): ProbedCatalogPage? = withTimeoutOrNull(DISCOVERY_BUDGET_MS) {
        val visitedUrls = ConcurrentHashMap.newKeySet<String>()

        suspend fun probe(url: String, allowExcludedSeed: Boolean = false): ProbedCatalogPage? =
            probeCatalog(url, excludedOrigins, allowExcludedSeed, visitedUrls, fetch)

        val localCandidates = localOrigins.distinctProviderOrigins(emptySet())
        raceCatalogs(
            localCandidates.mapIndexed { index, origin ->
                suspend {
                    delay(index * HEDGE_DELAY_MS)
                    // The failed host can still tell us where it moved, but cannot win again.
                    probe(origin + CATALOG_PATH, allowExcludedSeed = true)
                }
            } + listOf<suspend () -> ProbedCatalogPage?>(
                {
                    delay(if (excludedOrigins.isEmpty()) HEDGE_DELAY_MS else 0L)
                    resolveShortLinkOrigin(fetch)?.let { probe(it + CATALOG_PATH) }
                },
                {
                    delay(REMOTE_HEDGE_DELAY_MS)
                    val candidates = fallbackOrigins()
                        .distinctProviderOrigins(excludedOrigins)
                        .take(MAX_FALLBACK_DOMAIN_PROBES)
                    raceCatalogs(candidates.map { origin -> suspend { probe(origin + CATALOG_PATH) } })
                },
            ),
        )
    }

    private suspend fun raceCatalogs(
        probes: List<suspend () -> ProbedCatalogPage?>,
    ): ProbedCatalogPage? = coroutineScope {
        val results = Channel<ProbedCatalogPage?>(probes.size)
        val jobs = probes.map { probe ->
            launch { results.send(probe()) }
        }
        try {
            repeat(probes.size) {
                results.receive()?.let { return@coroutineScope it }
            }
            null
        } finally {
            jobs.forEach { it.cancel() }
        }
    }

    private suspend fun probeCatalog(
        initialUrl: String,
        excluded: Set<String>,
        allowExcludedSeed: Boolean,
        visitedUrls: MutableSet<String>,
        fetch: suspend (String) -> DiscoveryPage?,
    ): ProbedCatalogPage? {
        val pending = ArrayDeque(listOf(initialUrl))
        val localVisited = HashSet<String>()
        repeat(MAX_DISCOVERY_HOPS) {
            val url = pending.removeFirstOrNull() ?: return null
            val origin = originOf(url) ?: return@repeat
            if (origin in excluded && !(allowExcludedSeed && url == initialUrl)) return@repeat
            if (!localVisited.add(url) || !visitedUrls.add(url)) return@repeat
            val page = try {
                fetch(url)
            } catch (error: CancellationException) {
                visitedUrls.remove(url)
                throw error
            }
            if (page == null) {
                // Release timed-out/failed URLs so another hedged discovery path can retry them.
                visitedUrls.remove(url)
                return@repeat
            }

            if (page.code in REDIRECT_CODES) {
                val redirected = redirectedUrl(url, page.location) ?: return@repeat
                val redirectedOrigin = originOf(redirected) ?: return@repeat
                // A redirect to a new host may go to its front page. Check the catalog there.
                pending.addFirst(if (redirectedOrigin == origin) redirected else redirectedOrigin + CATALOG_PATH)
            } else if (page.code in 200..299) {
                val catalog = YanHH3DHtmlParser.parseCatalog(page.html, url)
                if (origin !in excluded && catalog.items.isNotEmpty()) {
                    return ProbedCatalogPage(
                        requestedUrl = origin + CATALOG_PATH,
                        finalUrl = url,
                        origin = origin,
                        catalog = catalog,
                        cachedAtMs = System.currentTimeMillis(),
                    )
                }
                discoverOfficialOrigins(page.html, url)
                    .filterNot { it == origin || it in excluded }
                    .take(MAX_DISCOVERY_HOPS)
                    .forEach { pending.addLast(it + CATALOG_PATH) }
            }
        }
        return null
    }

    private suspend fun resolveShortLinkOrigin(fetch: suspend (String) -> DiscoveryPage?): String? {
        var url = DOMAIN_DISCOVERY_URL
        val visited = hashSetOf(url)
        repeat(MAX_DISCOVERY_HOPS) {
            val page = fetch(url) ?: return null
            if (page.code !in REDIRECT_CODES) return null
            val target = redirectedUrl(url, page.location) ?: return null
            // Read Location before contacting the target. A dead destination must not hide it.
            originOf(target)?.let { return it }
            val next = target.toHttpUrlOrNull() ?: return null
            if (!next.isHttps || next.host != "bit.ly" || next.port != 443 ||
                next.username.isNotEmpty() || next.password.isNotEmpty() || !visited.add(target)
            ) return null
            url = target
        }
        return null
    }

    private fun redirectedUrl(url: String, location: String?): String? =
        location?.takeIf(String::isNotBlank)?.let { url.toHttpUrlOrNull()?.resolve(it) }
            ?.newBuilder()?.fragment(null)?.build()?.toString()

    private suspend fun fetchDiscoveryPage(url: String): DiscoveryPage? = try {
        val response = app.get(
            url,
            headers = mapOf("User-Agent" to USER_AGENT, "Accept" to "text/html,application/xhtml+xml"),
            cacheTime = 0,
            allowRedirects = false,
            timeout = DOMAIN_PROBE_TIMEOUT_SECONDS,
        )
        DiscoveryPage(
            code = response.okhttpResponse.code,
            location = response.okhttpResponse.header("Location"),
            html = if (response.isSuccessful) response.text else "",
        )
    } catch (error: CancellationException) {
        throw error
    } catch (_: Exception) {
        null
    }

    private fun manualDomain(): String? = preferences()
        ?.getString(CloudStreamApp.context?.getString(R.string.yanhh3d_manual_domain_key), null)
        ?.let(::normalizeUserDomain)

    private fun lastWorkingDomain(): String? = preferences()
        ?.getString(LAST_WORKING_DOMAIN_KEY, null)
        ?.let(::originOf)

    private fun preferences() = CloudStreamApp.context?.let {
        PreferenceManager.getDefaultSharedPreferences(it)
    }

    private fun discoverOfficialOrigins(html: String, baseUrl: String): List<String> =
        runCatching {
            Jsoup.parse(html, baseUrl)
                .select("a[href], link[rel=canonical][href]")
                .mapNotNull { element -> originOf(element.absUrl("href")) }
                .distinct()
        }.getOrDefault(emptyList())

    private fun HttpUrl.isProviderHost(): Boolean {
        val domain = host.removePrefix("www.")
        if (!domain.startsWith("yanhh3d.")) return false
        return runCatching {
            val name = InternetDomainName.from(domain)
            // Single-level TLDs may be newer than the registry list bundled with the app.
            name.parts().size == 2 || name.isTopDomainUnderRegistrySuffix
        }.getOrDefault(false)
    }

    private fun List<String>.distinctProviderOrigins(excluded: Set<String>): List<String> =
        mapNotNull(::originOf).distinct().filterNot(excluded::contains)

    private data class CachedDomain(val origin: String, val cachedAtMs: Long)
    private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    private const val PROVIDER_ID = "yanhh3d"
    private const val DOMAIN_DISCOVERY_URL = "https://bit.ly/yanhh3d"
    private const val CATALOG_PATH = "/moi-cap-nhat?page=1"
    private const val LAST_WORKING_DOMAIN_KEY = "yanhh3d_last_working_domain"
    private const val CACHE_TTL_MS = 6 * 60 * 60 * 1_000L
    private const val PROBED_CATALOG_TTL_MS = 15_000L
    private const val DOMAIN_PROBE_TIMEOUT_SECONDS = 7L
    private const val HEDGE_DELAY_MS = 350L
    private const val REMOTE_HEDGE_DELAY_MS = 800L
    private const val DISCOVERY_BUDGET_MS = 12_000L
    private const val MAX_REQUEST_ATTEMPTS = 2
    private const val MAX_FALLBACK_DOMAIN_PROBES = 8
    private const val MAX_DISCOVERY_HOPS = 6
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36"
}
