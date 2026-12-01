package com.lagradost.cloudstream3.hs.providers

import android.content.Context
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.CloudStreamApp
import com.lagradost.cloudstream3.hs.supabase.HsSupabaseClient
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.ConcurrentHashMap

/**
 * Runtime domain failover cache for API-based built-in providers (`kkphim`, `nguonc`)
 * backed by Supabase `hs_provider_domains`.
 */
internal object HsApiDomainResolver {
    private const val CACHE_TTL_MS = 6 * 60 * 60 * 1_000L
    private const val PREF_PREFIX = "hs_api_last_domain_"

    private data class CachedList(val domains: List<String>, val cachedAtMs: Long)

    private val mutex = Mutex()
    private val activeOriginByProvider = ConcurrentHashMap<String, String>()
    private val remoteDomainsByProvider = ConcurrentHashMap<String, CachedList>()

    fun activeOrigin(providerId: String, defaultOrigin: String): String =
        activeOriginByProvider[providerId]
            ?: savedOrigin(providerId)
            ?: normalizeOrigin(defaultOrigin)
            ?: defaultOrigin

    fun candidateOrigins(providerId: String, defaultOrigin: String): List<String> {
        val now = System.currentTimeMillis()
        val cachedRemote = remoteDomainsByProvider[providerId]
            ?.takeIf { now - it.cachedAtMs < CACHE_TTL_MS }
            ?.domains
            .orEmpty()
        return buildList {
            activeOriginByProvider[providerId]?.let(::add)
            savedOrigin(providerId)?.let(::add)
            addAll(cachedRemote)
            normalizeOrigin(defaultOrigin)?.let(::add)
        }.distinct()
    }

    suspend fun refreshRemoteCandidates(providerId: String, defaultOrigin: String): List<String> {
        mutex.withLock {
            val now = System.currentTimeMillis()
            val cached = remoteDomainsByProvider[providerId]
            if (cached == null || now - cached.cachedAtMs >= CACHE_TTL_MS) {
                val fetched = HsSupabaseClient.fetchProviderDomains(providerId)
                    .mapNotNull(::normalizeOrigin)
                    .distinct()
                remoteDomainsByProvider[providerId] = CachedList(fetched, now)
            }
        }
        return candidateOrigins(providerId, defaultOrigin)
    }

    fun remember(providerId: String, originOrUrl: String) {
        val origin = normalizeOrigin(originOrUrl) ?: return
        activeOriginByProvider[providerId] = origin
        prefs()?.let { preferences ->
            val key = PREF_PREFIX + providerId
            if (preferences.getString(key, null) != origin) {
                preferences.edit().putString(key, origin).apply()
            }
        }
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

    private fun savedOrigin(providerId: String): String? =
        prefs()?.getString(PREF_PREFIX + providerId, null)?.let(::normalizeOrigin)

    private fun prefs() = CloudStreamApp.context?.let {
        PreferenceManager.getDefaultSharedPreferences(it)
    }
}
