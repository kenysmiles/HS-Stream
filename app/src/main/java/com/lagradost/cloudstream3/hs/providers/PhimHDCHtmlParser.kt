package com.lagradost.cloudstream3.hs.providers

import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URI

/**
 * Pure Kotlin/Jsoup HTML parser for PhimHDC (`phimhdcss.com` / `phimhdc.com`).
 */
internal object PhimHDCHtmlParser {
    internal data class CatalogItem(
        val slug: String,
        val title: String,
        val posterUrl: String,
        val episodeBadge: String,
        val langBadges: List<String>,
    )

    internal data class CatalogPage(
        val items: List<CatalogItem>,
        val hasNext: Boolean,
    )

    internal data class EpisodeEntry(
        val name: String,
        val slug: String,
        val number: Int,
        val url: String,
    )

    internal data class ServerEntry(
        val name: String,
        val ajaxServer: String,
        val dubStatus: String,
        val loaded: Int,
        val total: Int,
        val episodes: List<EpisodeEntry>,
    )

    internal data class DetailData(
        val slug: String,
        val title: String,
        val originalTitle: String,
        val posterUrl: String,
        val backdropUrl: String,
        val plot: String,
        val year: Int?,
        val categories: List<String>,
        val countries: List<String>,
        val ajaxEndpoint: String,
        val servers: List<ServerEntry>,
    )

    internal data class WatchServerLink(
        val id: String,
        val label: String,
        val url: String,
    )

    private val saltRegex = Regex("""const\s+_0xS\s*=\s*"([^"]*)"""")
    private val payloadRegex = Regex("""JSON\.parse\(atob\("([^"]+)"\)\)""")
    private val yearRegex = Regex("""\b(20\d{2}|19\d{2})\b""")

    fun parseCatalog(html: String, origin: String): CatalogPage {
        if (html.isBlank()) return CatalogPage(emptyList(), hasNext = false)
        val doc = Jsoup.parse(html, origin)
        val nodes = doc.select("#page-info li.item, .list-films li.item")
        val items = mutableListOf<CatalogItem>()
        val seen = HashSet<String>()

        for (node in nodes) {
            val linkNode = node.selectFirst("a[href]") ?: continue
            val slug = slugFromUrl(linkNode.attr("href"))
            if (slug.isEmpty() || !seen.add(slug)) continue

            val nameNode = node.selectFirst(".name a")
            val title = linkNode.attr("title").trim().ifEmpty {
                nameNode?.text()?.trim().orEmpty()
            }
            if (title.isEmpty()) continue

            val imgNode = node.selectFirst("img")
            val posterRaw = imgNode?.attr("data-src")?.takeIf(String::isNotBlank)
                ?: imgNode?.attr("src").orEmpty()
            val posterUrl = absolutize(posterRaw, origin)

            val epBadge = node.selectFirst(".sf-pill-ep, .label")?.text()?.trim().orEmpty()
            val badges = buildList {
                if (node.selectFirst(".sf-pill-vs") != null) add("P.Đề")
                if (node.selectFirst(".sf-pill-tm") != null) add("T.Minh")
                if (node.selectFirst(".sf-pill-lt") != null) add("L.Tiếng")
            }.ifEmpty { listOf("P.Đề") }

            items += CatalogItem(
                slug = slug,
                title = title,
                posterUrl = posterUrl,
                episodeBadge = epBadge,
                langBadges = badges,
            )
        }

        val hasNext = doc.selectFirst("a[rel=next], ul.pagination li.active + li a[href]") != null
        return CatalogPage(items = items, hasNext = hasNext)
    }

    fun parseDetail(html: String, origin: String, fallbackSlug: String): DetailData? {
        if (html.isBlank()) return null
        val doc = Jsoup.parse(html, origin)
        val title = doc.selectFirst("h1")?.text()?.trim().orEmpty().ifEmpty {
            doc.selectFirst("meta[property=og:title]")?.attr("content")?.trim().orEmpty()
        }
        if (title.isEmpty()) return null

        val originalTitle = doc.selectFirst(".name2, .title-en, .original-title")?.text()?.trim().orEmpty()
        val ogImg = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim().orEmpty()
        val posterNode = doc.selectFirst(".poster img, img.img-film")?.attr("src")?.trim().orEmpty()
        val posterUrl = absolutize(posterNode.ifEmpty { ogImg }, origin)
        val backdropUrl = absolutize(ogImg.ifEmpty { posterNode }, origin)

        val plot = doc.selectFirst(".film-content p, .content-film p")?.text()?.trim()
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim().orEmpty()
        val year = yearRegex.find(html)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val categories = doc.select("a[href*=/the-loai/]").mapNotNull { el ->
            el.text().trim().takeIf(String::isNotEmpty)
        }.distinct().take(6)

        val countries = doc.select("a[href*=/quoc-gia/]").mapNotNull { el ->
            el.text().trim().takeIf(String::isNotEmpty)
        }.distinct().take(3)

        val ajaxRaw = doc.selectFirst("[data-endpoint*=/ajax/episodes/]")?.attr("data-endpoint").orEmpty()
        val ajaxEndpoint = if (ajaxRaw.isNotBlank()) absolutize(ajaxRaw, origin) else ""

        val servers = mutableListOf<ServerEntry>()
        val listNodes = doc.select("#episode-groups-container .list-episode")
        for ((idx, listNode) in listNodes.withIndex()) {
            val rawServer = listNode.attr("data-server").replace(Regex("\\s+"), " ").trim()
            val cleanedServer = rawServer.replace(Regex("^z(?=\\p{Lu})"), "")
            val serverName = cleanedServer.ifEmpty { "Server #${idx + 1}" }
            val loaded = listNode.attr("data-loaded").trim().toIntOrNull() ?: 0
            val total = listNode.attr("data-total").trim().toIntOrNull() ?: loaded

            val episodes = listNode.select("a[href]").mapIndexedNotNull { epIdx, anchor ->
                val epUrl = absolutize(anchor.attr("href"), origin)
                if (epUrl.isEmpty()) return@mapIndexedNotNull null
                val rawEp = anchor.attr("data-ep-raw").trim().ifEmpty { anchor.text().trim() }
                val epName = when {
                    rawEp.matches(Regex("^\\d+$")) -> "Tập $rawEp"
                    rawEp.isNotEmpty() -> rawEp
                    else -> "Tập ${epIdx + 1}"
                }
                val epNum = HsProviderSupport.episodeNumber(epName, epIdx + 1)
                val epSlug = slugFromUrl(epUrl).ifEmpty { "tap-$epNum" }
                EpisodeEntry(name = epName, slug = epSlug, number = epNum, url = epUrl)
            }.sortedBy(EpisodeEntry::number)

            if (episodes.isNotEmpty()) {
                servers += ServerEntry(
                    name = serverName,
                    ajaxServer = rawServer.ifEmpty { serverName },
                    dubStatus = normalizeDubStatus(serverName),
                    loaded = loaded,
                    total = total,
                    episodes = episodes,
                )
            }
        }

        if (servers.isEmpty()) {
            val watchAnchor = doc.selectFirst("a[href*=/tap-], a.btn-watch[href]")
            if (watchAnchor != null) {
                val epUrl = absolutize(watchAnchor.attr("href"), origin)
                if (epUrl.isNotEmpty()) {
                    servers += ServerEntry(
                        name = "Vietsub #1",
                        ajaxServer = "Vietsub #1",
                        dubStatus = "vietsub",
                        loaded = 1,
                        total = 1,
                        episodes = listOf(
                            EpisodeEntry(
                                name = "Full",
                                slug = slugFromUrl(epUrl).ifEmpty { "full" },
                                number = 1,
                                url = epUrl,
                            ),
                        ),
                    )
                }
            }
        }

        return DetailData(
            slug = fallbackSlug,
            title = title,
            originalTitle = originalTitle,
            posterUrl = posterUrl,
            backdropUrl = backdropUrl,
            plot = plot,
            year = year,
            categories = categories,
            countries = countries,
            ajaxEndpoint = ajaxEndpoint,
            servers = servers,
        )
    }

    /**
     * Decodes PhimHDC's `realObj` + `_0xS` obfuscated server links from watch HTML,
     * intentionally ignoring the WebView honeypot `_0xData`.
     */
    fun parseWatchEncryptedServers(html: String): List<WatchServerLink> {
        val salt = saltRegex.find(html)?.groupValues?.getOrNull(1).orEmpty()
        val rawB64 = payloadRegex.find(html)?.groupValues?.getOrNull(1) ?: return emptyList()
        val jsonBytes = HsCryptoJsAes.decodeBase64Bytes(rawB64) ?: return emptyList()
        val payload = runCatching { JSONObject(String(jsonBytes, Charsets.UTF_8)) }.getOrNull()
            ?: return emptyList()
        val doc = Jsoup.parse(html)

        val out = mutableListOf<WatchServerLink>()
        val keys = payload.keys()
        while (keys.hasNext()) {
            val id = keys.next()
            val arr = payload.optJSONArray(id) ?: continue
            val joined = buildString {
                for (i in 0 until arr.length()) append(arr.optString(i))
            }
            val unreversed = joined.reversed()
            val b64 = if (salt.isNotEmpty()) unreversed.replace(salt, "") else unreversed
            val decodedBytes = HsCryptoJsAes.decodeBase64Bytes(b64) ?: continue
            val url = String(decodedBytes, Charsets.UTF_8).trim()
            if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) continue

            val label = doc.selectFirst("#server-$id")?.text()?.trim()?.takeIf(String::isNotEmpty)
                ?: "Server $id"
            out += WatchServerLink(id = id, label = label, url = url)
        }
        return out
    }

    internal fun normalizeDubStatus(serverName: String): String {
        val lower = serverName.lowercase()
        return when {
            "lồng tiếng" in lower || "long tieng" in lower -> "long-tieng"
            "thuyết minh" in lower || "thuyet minh" in lower -> "thuyet-minh"
            else -> "vietsub"
        }
    }

    internal fun slugFromUrl(url: String): String {
        val path = runCatching { URI(url.trim()).path.orEmpty() }
            .getOrDefault(url.substringBefore('?'))
            .trim('/')
        if (path.isEmpty()) return ""
        return path.substringAfterLast('/')
    }

    internal fun absolutize(raw: String, origin: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        if (trimmed.startsWith("//")) return "https:$trimmed"
        return "${origin.trimEnd('/')}/${trimmed.trimStart('/')}"
    }
}
