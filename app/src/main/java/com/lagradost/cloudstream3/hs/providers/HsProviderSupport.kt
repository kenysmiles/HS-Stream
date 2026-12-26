package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.APIHolder
import com.lagradost.cloudstream3.MainAPI
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
    const val PHIMAI = "${PREFIX}phimai"
    const val KKPHIM = "${PREFIX}kkphim"
    const val NGUONC = "${PREFIX}nguonc"
    const val VSMOV = "${PREFIX}vsmov"
    const val PHIMHDC = "${PREFIX}phimhdc"
    const val HHTQ = "${PREFIX}hhtq"
    const val PHIMLONGTIENG = "${PREFIX}phimlongtieng"

    private val providerIds = setOf(
        YANHH3D,
        PHIMAI,
        KKPHIM,
        NGUONC,
        VSMOV,
        PHIMHDC,
        HHTQ,
        PHIMLONGTIENG,
    )

    fun providerId(providerName: String): String? = when (providerName.trim().lowercase()) {
        "yanhh3d", "yanhh3dprovider", YANHH3D -> YANHH3D
        "phimai", "phim-ai", "phim ai", "phimaiprovider", "daoanhtong", PHIMAI -> PHIMAI
        "kkphim", "kkphimprovider", KKPHIM -> KKPHIM
        "nguonc", "nguoncprovider", NGUONC -> NGUONC
        "vsmov", "vsmovprovider", VSMOV -> VSMOV
        "phimhdc", "phimhdcprovider", PHIMHDC -> PHIMHDC
        "hhtq", "hhtqprovider", HHTQ -> HHTQ
        "phimlongtieng", "phimlongtiengprovider", "baprangtv", PHIMLONGTIENG -> PHIMLONGTIENG
        else -> null
    }

    /**
     * Converts stable history ids and legacy provider aliases back to the public API name.
     * URL matching is deliberately independent of MainAPI.mainUrl because providers change
     * domains frequently and a cold-start history click happens before domain discovery.
     */
    fun providerName(providerIdentity: String?, url: String? = null): String? =
        when (providerId(providerIdentity.orEmpty())) {
            YANHH3D -> "YANHH3D"
            PHIMAI -> "PHIM AI"
            KKPHIM -> "KKPHIM"
            NGUONC -> "NGUONC"
            VSMOV -> "VSMOV"
            PHIMHDC -> "PHIMHDC"
            HHTQ -> "HHTQ"
            PHIMLONGTIENG -> "PHIMLONGTIENG"
            else -> {
                val lowerUrl = url.orEmpty().lowercase()
                when {
                    YanHH3DDomainResolver.matchesUrl(url) -> "YANHH3D"
                    "daoanhtong" in lowerUrl || lowerUrl.startsWith("/phimai/") || "/phimai/" in lowerUrl -> "PHIM AI"
                    "vsmov" in lowerUrl -> "VSMOV"
                    "phimhdc" in lowerUrl -> "PHIMHDC"
                    "hhhtq" in lowerUrl || "hhtq" in lowerUrl -> "HHTQ"
                    "baprang" in lowerUrl || "phimlongtieng" in lowerUrl -> "PHIMLONGTIENG"
                    "phimapi" in lowerUrl || "kkphim" in lowerUrl -> "KKPHIM"
                    "nguonc" in lowerUrl -> "NGUONC"
                    else -> null
                }
            }
        }

    fun extractSettingsSlug(providerIdOrName: String?, url: String): String? {
        val cleanUrl = url.trim()
        val resolvedId = providerId(providerIdOrName.orEmpty())
            ?: providerName(null, cleanUrl)?.let(::providerId)
        if (cleanUrl.isEmpty()) return null

        return when (resolvedId) {
            PHIMAI -> {
                val parsed = cleanUrl.toHttpUrlOrNull()
                    ?: "${PhimAICatalogParser.DEFAULT_ORIGIN}/${cleanUrl.trimStart('/')}".toHttpUrlOrNull()
                val seriesQuery = parsed?.queryParameter("series")?.trim().orEmpty()
                if (seriesQuery.isNotEmpty()) {
                    PhimAICatalogParser.slugFromBaseName(seriesQuery).takeIf(String::isNotBlank)
                } else {
                    cleanUrl.substringBefore('?').substringBefore('#').trimEnd('/')
                        .substringAfterLast('/')
                        .takeIf { it.isNotBlank() && !it.contains('.') }
                }
            }

            PHIMLONGTIENG -> {
                val slug = PhimLongTiengHtmlParser.slugFromUrl(cleanUrl)
                when {
                    slug.isBlank() -> null
                    "--" in slug || slug.endsWith(".html", ignoreCase = true) -> slug
                    else -> "phim--$slug"
                }
            }

            HHTQ -> {
                cleanUrl.substringBefore('?').substringBefore('#').trimEnd('/')
                    .substringAfterLast('/')
                    .removePrefix("phim-")
                    .takeIf(String::isNotBlank)
            }

            else -> {
                cleanUrl.substringBefore('?').substringBefore('#').trimEnd('/')
                    .substringAfterLast('/')
                    .takeIf(String::isNotBlank)
            }
        }
    }

    fun rewriteToActiveDomain(providerIdOrName: String?, url: String): String {
        val cleanUrl = url.trim()
        if (cleanUrl.isEmpty()) return cleanUrl
        val resolvedId = providerId(providerIdOrName.orEmpty())
            ?: providerName(null, cleanUrl)?.let(::providerId)
        return when (resolvedId) {
            PHIMAI -> {
                val slug = extractSettingsSlug(PHIMAI, cleanUrl)
                if (!slug.isNullOrBlank()) {
                    "${PhimAICatalogParser.DEFAULT_ORIGIN.trimEnd('/')}/phimai/$slug"
                } else if (cleanUrl.startsWith("/")) {
                    "${PhimAICatalogParser.DEFAULT_ORIGIN.trimEnd('/')}$cleanUrl"
                } else {
                    cleanUrl
                }
            }
            YANHH3D -> {
                val active = YanHH3DDomainResolver.activeOrigin() ?: YanHH3DDomainResolver.DEFAULT_DOMAIN
                YanHH3DDomainResolver.rewriteToActiveDomain(cleanUrl, active)
            }
            VSMOV -> HsTxtDomainResolver.rewriteOrigin(cleanUrl, HsTxtDomainResolver.activeOrigin("vsmov"))
            PHIMHDC -> HsTxtDomainResolver.rewriteOrigin(cleanUrl, HsTxtDomainResolver.activeOrigin("phimhdc"))
            HHTQ -> HsTxtDomainResolver.rewriteOrigin(cleanUrl, HsTxtDomainResolver.activeOrigin("hhtq"))
            PHIMLONGTIENG -> HsTxtDomainResolver.rewriteOrigin(cleanUrl, HsTxtDomainResolver.activeOrigin("phimlongtieng"))
            else -> cleanUrl
        }
    }

    fun handlesPayload(data: String?): Boolean {
        val providerId = runCatching { JSONObject(data.orEmpty()).optString("providerId") }
            .getOrNull()
        return providerId in providerIds
    }
}

object HsBuiltInProviders {
    private var initialized = false
    private val providers by lazy {
        listOf(
            YanHH3DProvider(),
            PhimAIProvider(),
            KKPhimProvider(),
            NguonCProvider(),
            VsMovProvider(),
            PhimHDCProvider(),
            HHTQProvider(),
            PhimLongTiengProvider(),
        )
    }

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
