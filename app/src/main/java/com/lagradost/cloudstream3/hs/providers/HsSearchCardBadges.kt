package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.SearchResponse
import java.text.Normalizer
import java.util.Collections

/**
 * Lightweight, thread-safe registry carrying Vietnamese audio/subtitle badges
 * (`Vietsub`, `Thuyết Minh`, `Lồng Tiếng`) for search & catalog cards across
 * Movie / TvSeries / Anime `SearchResponse` subclasses without changing library ABIs.
 */
object HsSearchCardBadges {
    data class BadgeInfo(
        val dubBadge: String? = null,
        val subBadge: String? = null,
        val episodeBadge: String? = null,
    )

    private const val MAX_CACHE_ENTRIES = 4096

    private val cache: MutableMap<String, BadgeInfo> = Collections.synchronizedMap(
        object : LinkedHashMap<String, BadgeInfo>(512, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BadgeInfo>?): Boolean =
                size > MAX_CACHE_ENTRIES
        },
    )

    private val diacriticsRegex = Regex("\\p{Mn}+")

    private fun cacheKey(apiName: String, url: String): String =
        "${apiName.trim().lowercase()}|${url.trim()}"

    fun put(apiName: String, url: String, info: BadgeInfo) {
        if (url.isBlank()) return
        if (info.dubBadge.isNullOrBlank() && info.subBadge.isNullOrBlank() && info.episodeBadge.isNullOrBlank()) {
            return
        }
        cache[cacheKey(apiName, url)] = info
    }

    fun get(apiName: String, url: String): BadgeInfo? {
        if (url.isBlank()) return null
        return cache[cacheKey(apiName, url)]
    }

    internal fun normalizeForMatch(raw: String?): String {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val nfd = Normalizer.normalize(trimmed, Normalizer.Form.NFD)
        return diacriticsRegex.replace(nfd, "")
            .replace('đ', 'd')
            .replace('Đ', 'd')
            .lowercase()
    }

    fun parseFromTexts(
        vararg rawTexts: String?,
        episodeBadge: String? = null,
        defaultVietsub: Boolean = false,
    ): BadgeInfo {
        val joined = rawTexts
            .filterNotNull()
            .joinToString(" | ") { it.trim() }
        val norm = normalizeForMatch(joined)

        val hasLt = "long tieng" in norm || "l.tieng" in norm
        val hasTm = "thuyet minh" in norm || "t.minh" in norm
        val hasVs = "vietsub" in norm || "phu de" in norm || "p.de" in norm

        val dubBadge = when {
            hasLt && hasTm -> "Lồng Tiếng + TM"
            hasLt -> "Lồng Tiếng"
            hasTm -> "Thuyết Minh"
            else -> null
        }

        val subBadge = when {
            hasVs -> "Vietsub"
            defaultVietsub && dubBadge == null -> "Vietsub"
            else -> null
        }

        return BadgeInfo(
            dubBadge = dubBadge,
            subBadge = subBadge,
            episodeBadge = episodeBadge?.trim()?.takeIf(String::isNotEmpty),
        )
    }

    fun clearForTest() {
        cache.clear()
    }
}

fun <T : SearchResponse> T.withHsBadges(info: HsSearchCardBadges.BadgeInfo): T {
    HsSearchCardBadges.put(this.apiName, this.url, info)
    return this
}

fun SearchResponse.getHsBadges(): HsSearchCardBadges.BadgeInfo? =
    HsSearchCardBadges.get(this.apiName, this.url)
