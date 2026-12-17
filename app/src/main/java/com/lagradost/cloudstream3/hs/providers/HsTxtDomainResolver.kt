package com.lagradost.cloudstream3.hs.providers

import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.hs.supabase.HsSupabaseClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Runtime domain resolver for text/HTML-backed built-in providers
 * (`vsmov`, `phimhdc`, `hhtq`, `phimlongtieng`), backed by GitHub `.txt` feeds,
 * Supabase `hs_provider_domains`, static fallbacks, and SharedPreferences cache.
 */
internal object HsTxtDomainResolver {
    private const val CACHE_TTL_MS = 6 * 60 * 60 * 1_000L
    private const val PREF_PREFIX = "hs_txt_last_domain_"
    private const val CIRCUIT_TTL_MS = 5 * 60 * 1_000L

    private data class ProviderDomainSpec(
        val defaultOrigin: String,
        val txtUrl: String,
        val fallbacks: List<String>,
    )

    private data class CachedList(val domains: List<String>, val cachedAtMs: Long)

    private val specs = mapOf(
        "vsmov" to ProviderDomainSpec(
            defaultOrigin = "https://vsmov.com",
            txtUrl = "https://raw.githubusercontent.com/Datj0000/domain/refs/heads/main/vsmov.txt",
            fallbacks = listOf("https://vsmov.com"),
        ),
        "phimhdc" to ProviderDomainSpec(
            defaultOrigin = "https://phimhdcss.com",
            txtUrl = "https://raw.githubusercontent.com/Datj0000/domain/refs/heads/main/phimhdc.txt",
            fallbacks = listOf("https://phimhdcss.com", "https://phimhdc.com"),
        ),
        "hhtq" to ProviderDomainSpec(
            defaultOrigin = "https://hhhtq.team",
            txtUrl = "https://raw.githubusercontent.com/Datj0000/domain/refs/heads/main/hhtq.txt",
            fallbacks = listOf("https://hhhtq.team"),
        ),
        "phimlongtieng" to ProviderDomainSpec(
            defaultOrigin = "https://www.baprangtv.com",
            txtUrl = "https://raw.githubusercontent.com/Datj0000/domain/refs/heads/main/phimlongtieng.txt",
            fallbacks = listOf("https://www.baprangtv.com", "https://phimlongtieng.link"),
        ),
    )

    private val mutex = Mutex()
    private val activeOriginByProvider = ConcurrentHashMap<String, String>()
    private val remoteDomainsByProvider = ConcurrentHashMap<String, CachedList>()
    private val circuitOpenUntilByProvider = ConcurrentHashMap<String, Long>()

    fun defaultOrigin(providerKey: String): String =
        specs[providerKey]?.defaultOrigin ?: "https://vsmov.com"

    fun activeOrigin(providerKey: String, defaultOrigin: String = defaultOrigin(providerKey)): String =
        activeOriginByProvider[providerKey]
            ?: savedOrigin(providerKey)
            ?: normalizeOrigin(defaultOrigin)
            ?: defaultOrigin

    fun candidateOrigins(
        providerKey: String,
        defaultOrigin: String = defaultOrigin(providerKey),
    ): List<String> {
        val now = System.currentTimeMillis()
        val cachedRemote = remoteDomainsByProvider[providerKey]
            ?.takeIf { now - it.cachedAtMs < CACHE_TTL_MS }
            ?.domains
            .orEmpty()
        val spec = specs[providerKey]
        return buildList {
            activeOriginByProvider[providerKey]?.let(::add)
            savedOrigin(providerKey)?.let(::add)
            addAll(cachedRemote)
            normalizeOrigin(defaultOrigin)?.let(::add)
            spec?.fallbacks?.mapNotNull(::normalizeOrigin)?.let(::addAll)
        }.distinct()
    }

    suspend fun resolveRemoteCandidates(
        providerKey: String,
        defaultOrigin: String = defaultOrigin(providerKey),
    ): List<String> {
        mutex.withLock {
            val now = System.currentTimeMillis()
            val cached = remoteDomainsByProvider[providerKey]
            if (cached == null || now - cached.cachedAtMs >= CACHE_TTL_MS) {
                val spec = specs[providerKey]
                val fetched = buildList {
                    spec?.txtUrl?.takeIf(String::isNotBlank)?.let { txtUrl ->
                        fetchTxtDomains(txtUrl).forEach(::add)
                    }
                    runCatching { HsSupabaseClient.fetchProviderDomains(providerKey) }
                        .getOrDefault(emptyList())
                        .forEach(::add)
                }.mapNotNull(::normalizeOrigin).distinct()
                remoteDomainsByProvider[providerKey] = CachedList(fetched, now)
                fetched.firstOrNull()?.let { remember(providerKey, it) }
            }
        }
        return candidateOrigins(providerKey, defaultOrigin)
    }

    private suspend fun fetchTxtDomains(txtUrl: String): List<String> = runCatching {
        val response = app.get(txtUrl, timeout = 5)
        if (!response.okhttpResponse.isSuccessful) return@runCatching emptyList()
        response.text
            .lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
            .toList()
    }.getOrDefault(emptyList())

    fun remember(providerKey: String, originOrUrl: String) {
        val origin = normalizeOrigin(originOrUrl) ?: return
        activeOriginByProvider[providerKey] = origin
        circuitOpenUntilByProvider.remove(providerKey)
        prefs()?.let { preferences ->
            val key = PREF_PREFIX + providerKey
            if (preferences.getString(key, null) != origin) {
                preferences.edit().putString(key, origin).apply()
            }
        }
    }

    fun isCircuitOpen(providerKey: String): Boolean {
        val until = circuitOpenUntilByProvider[providerKey] ?: return false
        if (System.currentTimeMillis() >= until) {
            circuitOpenUntilByProvider.remove(providerKey)
            return false
        }
        return true
    }

    fun markCircuitOpen(providerKey: String) {
        circuitOpenUntilByProvider[providerKey] = System.currentTimeMillis() + CIRCUIT_TTL_MS
    }

    fun rewriteOrigin(url: String, targetOrigin: String): String {
        val parsed = url.toHttpUrlOrNull() ?: return url
        val target = targetOrigin.toHttpUrlOrNull() ?: return url
        return parsed.newBuilder()
            .scheme(target.scheme)
            .host(target.host)
            .port(target.port)
            .build()
            .toString()
    }

    internal fun normalizeOrigin(url: String): String? = url.trim().toHttpUrlOrNull()
        ?.takeIf { it.isHttps && it.username.isEmpty() && it.password.isEmpty() }
        ?.let { "https://${it.host}" + if (it.port == 443) "" else ":${it.port}" }

    private fun savedOrigin(providerKey: String): String? =
        prefs()?.getString(PREF_PREFIX + providerKey, null)?.let(::normalizeOrigin)

    private fun prefs() = CloudStreamApp.context?.let {
        PreferenceManager.getDefaultSharedPreferences(it)
    }
}
