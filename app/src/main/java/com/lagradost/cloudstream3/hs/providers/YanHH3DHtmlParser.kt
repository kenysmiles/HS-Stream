package com.lagradost.cloudstream3.hs.providers

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.json.JSONObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.Base64

internal object YanHH3DHtmlParser {
    data class CatalogItem(
        val title: String,
        val url: String,
        val posterUrl: String?,
        val badge: String?,
    )

    data class CatalogPage(
        val items: List<CatalogItem>,
        val hasNext: Boolean,
    )

    data class Details(
        val title: String,
        val posterUrl: String?,
        val plot: String?,
        val watchUrl: String?,
    )

    data class EpisodeItem(
        val name: String,
        val url: String,
        val group: String,
        val number: Int?,
    )

    data class SourceItem(
        val name: String,
        val url: String,
        val serverKey: String,
    )

    data class EpisodePage(
        val episodes: List<EpisodeItem>,
        val sources: List<SourceItem>,
    )

    fun parseCatalog(html: String, baseUrl: String): CatalogPage {
        val document = Jsoup.parse(html, baseUrl)
        val items = document.select(".film_list-wrap .flw-item").mapNotNull { card ->
            val link = card.selectFirst("a.film-poster-ahref[href]") ?: return@mapNotNull null
            val title = link.attr("title").trim()
                .ifBlank { card.selectFirst(".film-name")?.text()?.trim().orEmpty() }
            val url = link.absolute("href")
            if (title.isBlank() || url.isBlank()) return@mapNotNull null

            val poster = card.selectFirst("img.film-poster-img")
                ?.let { image -> image.absolute("data-src").ifBlank { image.absolute("src") } }
                ?.takeIf(String::isNotBlank)
            CatalogItem(
                title = title,
                url = url,
                posterUrl = poster,
                badge = card.selectFirst(".tick-rate")?.text()?.trim()?.takeIf(String::isNotBlank),
            )
        }.distinctBy(CatalogItem::url)

        return CatalogPage(items, document.selectFirst("a[rel=next][href]") != null)
    }

    fun parseDetails(html: String, baseUrl: String): Details {
        val document = Jsoup.parse(html, baseUrl)
        val title = document.selectFirst("h1.film-name")?.text()?.trim().orEmpty()
        val poster = document.selectFirst(".anisc-poster img")
            ?.let { image -> image.absolute("data-src").ifBlank { image.absolute("src") } }
            ?.takeIf(String::isNotBlank)
        val plot = document.selectFirst(".film-description .text, .film-description")
            ?.text()?.trim()?.takeIf(String::isNotBlank)
        val watchUrl = document.selectFirst("a.btn-play[href]:not(.custom-button-sub)")
            ?.absolute("href")
            ?.takeIf(String::isNotBlank)
            ?: document.selectFirst("a[href*='/tap-']")
                ?.absolute("href")
                ?.takeIf(String::isNotBlank)

        return Details(title, poster, plot, watchUrl)
    }

    fun parseEpisodePage(html: String, baseUrl: String): EpisodePage {
        val document = Jsoup.parse(html, baseUrl)
        val groups = listOf("top-comment" to "Thuyết Minh", "new-comment" to "Vietsub")
        val episodes = groups.flatMap { (id, group) ->
            document.select("#$id a.ssl-item.ep-item[href]").mapNotNull { link ->
                link.toEpisode(group)
            }
        }.ifEmpty {
            document.select("#episodes-content a.ssl-item.ep-item[href]").mapNotNull { link ->
                link.toEpisode("Thuyết Minh")
            }
        }.distinctBy { "${it.group}|${it.url}" }

        val sources = document
            .select("#servers-content #list_sv .btn3dsv[data-src], #list_sv .btn3dsv[data-src]")
            .mapNotNull { link ->
                val url = link.absolute("data-src")
                if (url.isBlank()) {
                    null
                } else {
                    val displayName = link.text().trim().ifBlank { "YANHH3D" }
                    val serverKey = link.attr("name").trim()
                        .ifBlank { link.id().removePrefix("sv_").trim() }
                        .ifBlank { displayName }
                    SourceItem(
                        name = displayName,
                        url = url,
                        serverKey = serverKey,
                    )
                }
            }
            // YANHH3D can expose different server buttons through the same player wrapper.
            // For example, 4K-/4K and 1080-/1080 may share data-src but select a
            // different stream on the server side. Deduplicating by URL alone drops
            // those choices from the player mirror list.
            .distinctBy { source -> "${source.serverKey}|${source.name}|${source.url}" }

        return EpisodePage(episodes, sources)
    }

    fun parsePlayerSources(html: String, wrapperUrl: String? = null): List<String> {
        val document = if (wrapperUrl.isNullOrBlank()) {
            Jsoup.parse(html)
        } else {
            Jsoup.parse(html, wrapperUrl)
        }
        val dataStreamSources = document.select("[data-stream]").mapNotNull { element ->
            element.absolute("data-stream").takeIf(String::isNotBlank)
        }
        val obfuscatedSources = document.select("[data-obf]").mapNotNull { element ->
            val payload = element.attr("data-obf").trim()
            if (payload.isBlank()) return@mapNotNull null
            runCatching {
                val json = String(Base64.getDecoder().decode(payload), Charsets.UTF_8)
                val data = JSONObject(json)
                // Only consider the advertised plain playlist. Even pU must be validated.
                data.optString("pU").trim().takeIf(String::isNotBlank)
            }.getOrNull()
        }

        val script = document.select("script").joinToString("\n") { it.data() }
        val javascriptSources = listOf(
            Regex("""\bstreamURL\s*=\s*[\"']([^\"']+)[\"']"""),
            Regex("""\bcccc\s*=\s*[\"']([^\"']+)[\"']"""),
            Regex("""[\"']file[\"']\s*:\s*[\"']([^\"']+)[\"']"""),
            Regex("""\bfile\s*:\s*[\"']([^\"']+)[\"']"""),
        ).flatMap { pattern ->
            pattern.findAll(script).map { match -> match.groupValues[1].decodeJavascriptUrl() }.toList()
        }

        val storage = wrapperUrl?.toHttpUrlOrNull()?.queryParameter("storage")
            ?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]+")) } ?: "drive"
        val storageVariable = "${'$'}{storage}"
        val templateSources = Regex("""\bm3u8Url\s*=\s*`([^`\r\n]+)`""")
            .findAll(script).mapNotNull { match ->
                val template = match.groupValues[1]
                if (template.endsWith(".m3u8?storage=$storageVariable", ignoreCase = true)) {
                    template.removeSuffix(storageVariable) + storage
                } else {
                    null
                }
            }.toList()

        return (dataStreamSources + obfuscatedSources + javascriptSources + templateSources)
            .filter { it.startsWith("http://") || it.startsWith("https://") }
            .distinct()
    }

    private fun Element.toEpisode(group: String): EpisodeItem? {
        val url = absolute("href")
        if (url.isBlank()) return null
        val rawName = attr("title").trim()
            .ifBlank { selectFirst(".ssli-order, .ep-name")?.text()?.trim().orEmpty() }
            .ifBlank { text().trim() }
        val displayName = when {
            rawName.isBlank() -> group
            rawName.startsWith("tập", true) -> rawName
            else -> "Tập $rawName"
        }
        return EpisodeItem(
            name = displayName,
            url = url,
            group = group,
            number = Regex("\\d+").find(rawName)?.value?.toIntOrNull(),
        )
    }

    private fun Element.absolute(attribute: String): String =
        absUrl(attribute).ifBlank { attr(attribute).trim() }

    private fun String.decodeJavascriptUrl(): String =
        replace("\\/", "/")
            .replace("\\u0026", "&", ignoreCase = true)
            .replace("&amp;", "&")
}
