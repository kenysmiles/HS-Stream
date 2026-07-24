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

    private val providerIds = setOf(YANHH3D, KKPHIM)

    fun providerId(providerName: String): String? = when (providerName) {
        "YANHH3D" -> YANHH3D
        "KKPHIM" -> KKPHIM
        else -> null
    }

    fun handlesPayload(data: String?): Boolean {
        val providerId = runCatching { JSONObject(data.orEmpty()).optString("providerId") }
            .getOrNull()
        return providerId in providerIds
    }
}

object HsBuiltInProviders {
    private var registered = false

    @Synchronized
    fun register() {
        if (registered) return
        registered = true
        listOf(YanHH3DProvider(), KKPhimProvider()).forEach { provider ->
            provider.sourcePlugin = requireNotNull(HsBuiltInProviderIdentity.providerId(provider.name))
            provider.init()
            APIHolder.allProviders.add(provider)
            APIHolder.addPluginMapping(provider)
        }
    }
}
