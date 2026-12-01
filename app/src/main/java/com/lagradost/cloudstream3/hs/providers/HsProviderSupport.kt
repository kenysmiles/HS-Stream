package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

internal object HsProviderSupport {
    fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    fun JSONArray.objects(): List<JSONObject> = buildList(length()) {
        for (index in 0 until length()) optJSONObject(index)?.let(::add)
    }

    fun JSONObject.text(key: String): String? =
        optString(key).trim().takeIf { it.isNotEmpty() && it != "null" }

    fun imageUrl(value: String?): String? {
        val path = value?.trim().orEmpty()
        if (path.isEmpty()) return null
        return if (path.startsWith("http", ignoreCase = true)) path else "https://phimimg.com/$path"
    }

    fun episodeNumber(value: String?, fallback: Int): Int {
        return Regex("\\d+").find(value.orEmpty())?.value?.toIntOrNull() ?: fallback
    }
}

object HsBuiltInProviderIdentity {
    private const val PREFIX = "builtin://hs-stream/"
    const val YANHH3D = "${PREFIX}yanhh3d"
    const val KKPHIM = "${PREFIX}kkphim"
    const val NGUONC = "${PREFIX}nguonc"

    private val providerIds = setOf(YANHH3D, KKPHIM, NGUONC)

    fun providerId(providerName: String): String? = when (providerName.trim().lowercase()) {
        "yanhh3d", "yanhh3dprovider", YANHH3D -> YANHH3D
        "kkphim", "kkphimprovider", KKPHIM -> KKPHIM
        "nguonc", "nguoncprovider", NGUONC -> NGUONC
        else -> null
    }

    /**
     * Converts stable history ids and legacy provider aliases back to the public API name.
     * URL matching is deliberately independent of MainAPI.mainUrl because YANHH3D changes
     * domains frequently and a cold-start history click happens before domain discovery.
     */
    fun providerName(providerIdentity: String?, url: String? = null): String? =
        when (providerId(providerIdentity.orEmpty())) {
            YANHH3D -> "YANHH3D"
            KKPHIM -> "KKPHIM"
            NGUONC -> "NGUONC"
            else -> "YANHH3D".takeIf { YanHH3DDomainResolver.matchesUrl(url) }
        }

    fun handlesPayload(data: String?): Boolean {
        val providerId = runCatching { JSONObject(data.orEmpty()).optString("providerId") }
            .getOrNull()
        return providerId in providerIds
    }
}

object HsBuiltInProviders {
    private var initialized = false
    private val providers by lazy { listOf(YanHH3DProvider(), KKPhimProvider(), NguonCProvider()) }

    @Synchronized
    fun register() {
        providers.forEach { provider ->
            provider.sourcePlugin = requireNotNull(HsBuiltInProviderIdentity.providerId(provider.name))
            if (!initialized) provider.init()

            val activeProvider = APIHolder.allProviders.firstOrNull { existing ->
                existing.sourcePlugin == provider.sourcePlugin
            } ?: provider.also { APIHolder.allProviders.add(it) }

            // APIHolder.apis can be rebuilt while installed plugins are loading.
            // Restore the mapping without creating duplicate built-in providers.
            if (APIHolder.apis.none { existing ->
                    existing.sourcePlugin == activeProvider.sourcePlugin
                }
            ) {
                APIHolder.addPluginMapping(activeProvider)
            }
        }
        initialized = true
    }

    /** Resolve built-ins from account-history ids, aliases, or a moved provider domain. */
    @Synchronized
    fun resolve(apiName: String?, url: String?): MainAPI? {
        register()
        val providerName = HsBuiltInProviderIdentity.providerName(apiName, url) ?: return null
        val providerId = HsBuiltInProviderIdentity.providerId(providerName) ?: return null
        return APIHolder.apis.firstOrNull { it.sourcePlugin == providerId }
            ?: APIHolder.allProviders.firstOrNull { it.sourcePlugin == providerId }
    }
}
