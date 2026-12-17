package com.lagradost.cloudstream3.hs.providers

import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/**
 * Pure Kotlin/Jsoup HTML parser for HHTQ (`hhhtq.team`).
 */
internal object HHTQHtmlParser {
    internal data class CatalogItem(
        val slug: String,
        val title: String,
        val posterUrl: String,
        val episodeBadge: String,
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
        val episodes: List<EpisodeEntry>,
    )

    internal data class DetailData(
        val slug: String,
        val title: String,
        val posterUrl: String,
        val plot: String,
        val year: Int?,
        val categories: List<String>,
        val servers: List<ServerEntry>,
    )

    internal data class BackupLink(
        val label: String,
        val url: String,
    )

    internal data class WatchPageData(
        val playerUrl: String?,
        val backupLinks: List<BackupLink>,
    )

    private val movieIdRegex = Regex("""/phim/([^/?#]+)""")
    private val bgStyleRegex = Regex("""url\((["']?)(.*?)\1\)""", RegexOption.IGNORE_CASE)
    private val playerAaaaRegex = Regex("""player_aaaa\s*=\s*(\{.*?\})\s*(?:;|</script>)""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val trailingYearRegex = Regex("""\s*\((\d{4})\)\s*$""")

    fun parseCatalog(html: String, origin: String): CatalogPage {
        if (html.isBlank()) return CatalogPage(emptyList(), hasNext = false)
        val doc = Jsoup.parse(html, origin)
        val nodes = doc.select(".myui-vodlist__box, #searchList > li")
        val items = mutableListOf<CatalogItem>()
        val seen = HashSet<String>()

        for (node in nodes) {
            val anchor = node.selectFirst("a[href*=/phim/]") ?: continue
            val slug = extractMovieId(anchor.attr("href"))
            if (slug.isEmpty() || !seen.add(slug)) continue

            val title = anchor.attr("title").trim().ifEmpty {
                node.selectFirst("h4.title a")?.text()?.trim() ?: anchor.text().trim()
            }
            if (title.isEmpty()) continue

            var posterRaw = anchor.attr("data-original").trim()
            if (posterRaw.isEmpty()) {
                posterRaw = bgStyleRegex.find(anchor.attr("style"))?.groupValues?.getOrNull(2)?.trim().orEmpty()
            }
            if (posterRaw.isEmpty()) {
                val img = node.selectFirst("img")
                posterRaw = img?.attr("data-original")?.takeIf(String::isNotBlank)
                    ?: img?.attr("src").orEmpty()
            }
            val posterUrl = absolutize(posterRaw, origin)
            val epBadge = node.selectFirst(".pic-tag-top")?.text()?.trim().orEmpty()

            items += CatalogItem(
                slug = slug,
                title = title,
                posterUrl = posterUrl,
                episodeBadge = epBadge,
            )
        }

        val hasNext = doc.selectFirst("ul.myui-page a:contains(Sau), ul.myui-page a:contains(»), ul.myui-page a:contains(Next)") != null ||
            items.size >= 18
        return CatalogPage(items = items, hasNext = hasNext)
    }

    fun parseDetail(html: String, origin: String, slug: String): DetailData? {
        if (html.isBlank()) return null
        val doc = Jsoup.parse(html, origin)
        val rawTitle = doc.selectFirst(".myui-content__detail h1, h1.title")?.text()?.trim().orEmpty()
        if (rawTitle.isEmpty()) return null

        val yearMatch = trailingYearRegex.find(rawTitle)
        val year = yearMatch?.groupValues?.getOrNull(1)?.toIntOrNull()
        val title = if (yearMatch != null) rawTitle.replace(trailingYearRegex, "").trim() else rawTitle

        val imgRaw = doc.selectFirst(".myui-content__thumb img")?.attr("src")?.takeIf(String::isNotBlank)
            ?: doc.selectFirst("meta[property=og:image]")?.attr("content").orEmpty()
        val posterUrl = absolutize(imgRaw, origin)
        val plot = doc.selectFirst("#desc .sketch")?.text()?.trim()
            ?: doc.selectFirst("meta[name=description]")?.attr("content")?.trim().orEmpty()

        val categories = doc.select(".myui-content__detail a[href*=/show/]").mapNotNull { el ->
            el.text().trim().takeIf(String::isNotEmpty)
        }.distinct().take(6)

        val servers = mutableListOf<ServerEntry>()
        val playlists = doc.select("div.tab-pane[id^=playlist]")
        if (playlists.isNotEmpty()) {
            for ((idx, pane) in playlists.withIndex()) {
                val paneId = pane.id()
                val svLabel = doc.selectFirst("a[href=#$paneId]")?.text()?.trim()
                    ?.takeIf(String::isNotEmpty)
                    ?: "Server ${idx + 1}"
                val episodes = extractEpisodeAnchors(pane, origin)
                if (episodes.isNotEmpty()) {
                    servers += ServerEntry(name = svLabel, episodes = episodes)
                }
            }
        }

        if (servers.isEmpty()) {
            val fallbackAnchors = doc.select("#player1 a[href*=/xem/], ul.myui-content__list a[href*=/xem/]")
            val episodes = extractFromElements(fallbackAnchors, origin)
            if (episodes.isNotEmpty()) {
                servers += ServerEntry(name = "Server 1", episodes = episodes)
            }
        }

        return DetailData(
            slug = slug,
            title = title,
            posterUrl = posterUrl,
            plot = plot,
            year = year,
            categories = categories,
            servers = servers,
        )
    }

    fun parseWatchPage(html: String, origin: String): WatchPageData {
        var playerUrl: String? = null
        val pm = playerAaaaRegex.find(html)
        if (pm != null) {
            val decoded = runCatching { JSONObject(pm.groupValues[1].trim()) }.getOrNull()
            playerUrl = decoded?.optString("url")?.trim()?.takeIf(String::isNotEmpty)
        }

        val backups = mutableListOf<BackupLink>()
        if (html.isNotBlank()) {
            val doc = Jsoup.parse(html, origin)
            val seen = HashSet<String>()
            for (el in doc.select("#links-backup a[data-play=api][href], a.btn3dsv[data-play=api][href]")) {
                val href = absolutize(el.attr("href"), origin)
                if (href.isEmpty() || href.startsWith("javascript:", true) || !seen.add(href)) continue
                val label = el.text().trim().ifEmpty { "Server ${backups.size + 1}" }
                backups += BackupLink(label = label, url = href)
            }
        }
        return WatchPageData(playerUrl = playerUrl, backupLinks = backups)
    }

    private fun extractEpisodeAnchors(pane: Element, origin: String): List<EpisodeEntry> =
        extractFromElements(pane.select("a[href*=/xem/]"), origin)

    private fun extractFromElements(anchors: List<Element>, origin: String): List<EpisodeEntry> {
        val seen = HashSet<String>()
        val episodes = mutableListOf<EpisodeEntry>()
        for ((idx, anchor) in anchors.withIndex()) {
            val url = absolutize(anchor.attr("href"), origin)
            if (url.isEmpty() || !seen.add(url)) continue
            val name = anchor.text().trim().ifEmpty { "Tập ${idx + 1}" }
            val num = HsProviderSupport.episodeNumber(name, idx + 1)
            val epSlug = url.substringBefore('?').trimEnd('/').substringAfterLast('/').ifEmpty { "ep-$num" }
            episodes += EpisodeEntry(name = name, slug = epSlug, number = num, url = url)
        }
        return episodes.sortedBy(EpisodeEntry::number)
    }

    internal fun extractMovieId(href: String): String =
        movieIdRegex.find(href)?.groupValues?.getOrNull(1)?.trim().orEmpty()

    internal fun absolutize(raw: String, origin: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        if (trimmed.startsWith("//")) return "https:$trimmed"
        return "${origin.trimEnd('/')}/${trimmed.trimStart('/')}"
    }
}
