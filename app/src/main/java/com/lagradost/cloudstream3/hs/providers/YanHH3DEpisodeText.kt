package com.lagradost.cloudstream3.hs.providers

import java.text.Normalizer

internal object YanHH3DEpisodeText {
    fun apply(
        items: List<YanHH3DHtmlParser.CatalogItem>,
        valuesByTitle: Map<String, String>,
    ): List<YanHH3DHtmlParser.CatalogItem> {
        if (items.isEmpty() || valuesByTitle.isEmpty()) return items
        val normalizedValues = buildMap {
            valuesByTitle.forEach { (title, episodeText) ->
                val key = normalizeTitle(title)
                val value = episodeText.trim()
                if (key.isNotBlank() && value.isNotBlank()) putIfAbsent(key, value)
            }
        }
        if (normalizedValues.isEmpty()) return items

        return items.map { item ->
            item.copy(
                badge = normalizedValues[normalizeTitle(item.title)] ?: item.badge,
            )
        }
    }

    fun normalizeTitle(value: String): String =
        Normalizer.normalize(value.lowercase().replace('đ', 'd'), Normalizer.Form.NFD)
            .replace(DIACRITICS_REGEX, "")
            .filter(Char::isLetterOrDigit)

    private val DIACRITICS_REGEX = "\\p{Mn}+".toRegex()
}
