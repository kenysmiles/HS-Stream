package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.hs.supabase.HsSupabaseClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jsoup.Jsoup
import java.net.URI

/**
 * Resolves YANHH3D's current domain without requiring an app update every time it moves.
 *
 * Supabase provides the remotely editable candidate order. Built-in candidates keep the
 * provider usable when Supabase is unavailable, while redirects and domain-announcement
 * links allow the resolver to learn another official yanhh3d.* origin automatically.
 */
internal object YanHH3DDomainResolver {
    const val DEFAULT_DOMAIN = "https://yanhh3d.love"

    private val builtInCandidates = listOf(
        DEFAULT_DOMAIN,
        "https://yanhh3d.ac",
        "https://yanhh3d.me",
    )
    private val mutex = Mutex()

    @Volatile
    private var cachedDomain: String? = null

    @Volatile
    private var cachedAtMs: Long = 0L

    suspend fun resolve(force: Boolean = false): String {
        val now = System.currentTimeMillis()
        cachedDomain
            ?.takeIf { !force && now - cachedAtMs < CACHE_TTL_MS }
            ?.let { return it }

        return mutex.withLock {
            val lockedNow = System.currentTimeMillis()
            cachedDomain
                ?.takeIf { !force && lockedNow - cachedAtMs < CACHE_TTL_MS }
                ?.let { return@withLock it }

            val candidates = ArrayDeque<String>()
            val seen = linkedSetOf<String>()
            (HsSupabaseClient.fetchProviderDomains(PROVIDER_ID) + builtInCandidates)
                .mapNotNull(::normalizeOrigin)
                .forEach(candidates::addLast)

            while (candidates.isNotEmpty() && seen.size < MAX_DOMAIN_PROBES) {
                val candidate = candidates.removeFirst()
                if (!seen.add(candidate)) continue

                val probe = probe(candidate) ?: continue
                if (probe.isCatalog) {
                    remember(probe.origin)
                    return@withLock probe.origin
                }
                probe.discoveredOrigins
                    .filterNot(seen::contains)
                    .forEach(candidates::addLast)
            }

            cachedDomain ?: DEFAULT_DOMAIN
        }
    }

    fun invalidate(domain: String? = null) {
        if (domain == null || cachedDomain.equals(normalizeOrigin(domain), ignoreCase = true)) {
            cachedDomain = null
            cachedAtMs = 0L
        }
    }

    fun remember(domain: String) {
        normalizeOrigin(domain)?.let {
            cachedDomain = it
            cachedAtMs = System.currentTimeMillis()
        }
    }

    fun originOf(url: String): String? = normalizeOrigin(url)

    fun rewriteToActiveDomain(url: String, activeDomain: String): String {
        val activeOrigin = normalizeOrigin(activeDomain) ?: return url
        val uri = runCatching { URI(url) }.getOrNull() ?: return url
        val host = uri.host ?: return runCatching { URI(activeOrigin).resolve(url).toString() }
            .getOrDefault(url)
        if (!isYanHH3DHost(host)) return url

        val suffix = buildString {
            append(uri.rawPath?.ifBlank { "/" } ?: "/")
            uri.rawQuery?.let { append('?').append(it) }
            uri.rawFragment?.let { append('#').append(it) }
        }
        return runCatching { URI(activeOrigin).resolve(suffix).toString() }.getOrDefault(url)
    }

    private suspend fun probe(candidate: String): ProbeResult? = runCatching {
        val response = app.get(
            "$candidate/moi-cap-nhat?page=1",
            headers = mapOf(
                "User-Agent" to USER_AGENT,
                "Accept" to "text/html,application/xhtml+xml",
            ),
            allowRedirects = true,
            timeout = DOMAIN_PROBE_TIMEOUT_SECONDS,
        )
        if (!response.isSuccessful) return@runCatching null

        val origin = originOf(response.okhttpResponse.request.url.toString()) ?: candidate
        val parsed = YanHH3DHtmlParser.parseCatalog(response.text, origin)
        ProbeResult(
            origin = origin,
            isCatalog = parsed.items.isNotEmpty(),
            discoveredOrigins = discoverOfficialOrigins(response.text, origin),
        )
    }.getOrNull()

    private fun discoverOfficialOrigins(html: String, baseUrl: String): List<String> =
        runCatching {
            Jsoup.parse(html, baseUrl)
                .select("a[href]")
                .mapNotNull { element -> normalizeOrigin(element.absUrl("href")) }
                .filter { candidate ->
                    runCatching { URI(candidate).host }.getOrNull()?.let(::isYanHH3DHost) == true
                }
                .distinct()
        }.getOrDefault(emptyList())

    private fun normalizeOrigin(value: String): String? = runCatching {
        val uri = URI(value.trim())
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) return null
        val port = if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"
        "https://${uri.host.lowercase()}$port"
    }.getOrNull()

    private fun isYanHH3DHost(host: String): Boolean {
        val normalized = host.lowercase().trimEnd('.')
        return normalized == "yanhh3d.love" ||
            normalized == "yanhh3d.ac" ||
            normalized == "yanhh3d.me" ||
            normalized.startsWith("yanhh3d.")
    }

    private data class ProbeResult(
        val origin: String,
        val isCatalog: Boolean,
        val discoveredOrigins: List<String>,
    )

    private const val PROVIDER_ID = "yanhh3d"
    private const val CACHE_TTL_MS = 6 * 60 * 60 * 1_000L
    private const val DOMAIN_PROBE_TIMEOUT_SECONDS = 7L
    private const val MAX_DOMAIN_PROBES = 8
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/124 Mobile Safari/537.36"
}
