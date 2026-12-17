package com.lagradost.cloudstream3.hs.providers

import org.jsoup.Jsoup
import java.net.URI

/**
 * Pure Kotlin/Jsoup HTML parser for Phim Lồng Tiếng (`www.baprangtv.com` / `phimlongtieng.link`).
 */
internal object PhimLongTiengHtmlParser {
    internal data class CatalogItem(
        val slug: String,
        val title: String,
        val originalTitle: String,
        val posterUrl: String,
        val episodeBadge: String,
        val langBadges: List<String>,
        val year: Int?,
        val categories: List<String>,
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

    internal data class DetailData(
        val slug: String,
        val title: String,
        val originalTitle: String,
        val posterUrl: String,
        val backdropUrl: String,
        val plot: String,
        val year: Int?,
        val episodeCurrent: String,
        val isSeries: Boolean,
        val watchUrl: String,
        val categories: List<String>,
        val countries: List<String>,
        val inlineEpisodes: List<EpisodeEntry>,
    )

    internal data class WatchEncryptedPayload(
        val encryptedJson: String?,
        val s2Src: String?,
    )

    internal data class EncryptedVarFunction(
        val passphrase: String,
        val json: String,
    )

    internal data class IframeServerSpan(
        val label: String,
        val url: String,
    )

    private val onerrorImgRegex = Regex("""this\.src\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
    private val yearRegex = Regex("""\b(19\d{2}|20\d{2})\b""")
    private val watchEncryptRegex = Regex(
        """CryptoJSAesDecrypt\(\s*['"]Encrypt['"]\s*,\s*([`'"])(.*?)\1""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )
    private val s2SrcRegex = Regex(
        """getElementById\(\s*["']mediaplayer_html5_api["']\s*\)\.src\s*=\s*["']([^"']+)["']""",
        RegexOption.IGNORE_CASE,
    )
    private val iframeTrailerFnRegex = Regex(
        """function\s+trailer(\w*)\s*\(\)\s*\{[^{}]*?CryptoJSAesDecrypt\(\s*['"]([^'"]+)['"]\s*,\s*([`'"])(.*?)\3""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )
    private val vbQuotedRegex = Regex("""vb_load_player\(\s*this\s*,\s*['"]([^'"]+)['"]""")
    private val vbVarRegex = Regex("""vb_load_player\(\s*this\s*,\s*([a-zA-Z_${'$'}][\w${'$'}]*)\s*\)""")

    /** Bijective single-segment slug encoding matching HS-Phim-Web `PhimLongTiengHtmlParser.slugFromUrl`. */
    fun slugFromUrl(url: String): String {
        val raw = url.trim()
        if (raw.isEmpty()) return ""
        val path = runCatching {
            if ("://" in raw) URI(raw).path.orEmpty() else raw.substringBefore('?').substringBefore('#')
        }.getOrDefault(raw).trim('/')
        if (path.isEmpty()) return ""
        if (path.startsWith("phim/")) {
            val rest = path.removePrefix("phim/")
            return if (rest.isNotEmpty()) "phim--" + rest.replace("/", "--") else ""
        }
        return path.replace("/", "--")
    }

    /** Reconstructs the upstream movie path from an encoded route slug. */
    fun pathFromSlug(slug: String): String {
        val clean = slug.trim('/')
        if (clean.isEmpty()) return "/"
        if (clean.startsWith("phim--")) {
            val rest = clean.removePrefix("phim--").replace("--", "/")
            return if (rest.endsWith(".html")) "/phim/$rest" else "/phim/${rest.trimEnd('/')}/"
        }
        if ("--" !in clean && !clean.endsWith(".html")) {
            return "/phim/${clean.trimEnd('/')}/"
        }
        val rest = clean.replace("--", "/")
        return if (rest.endsWith(".html")) "/$rest" else "/${rest.trimEnd('/')}/"
    }

    fun parseCatalog(html: String, origin: String): CatalogPage {
        if (html.isBlank()) return CatalogPage(emptyList(), hasNext = false)
        val doc = Jsoup.parse(html, origin)
        val nodes = doc.select("article.grid-item, ul.list-film > li")
        val items = mutableListOf<CatalogItem>()
        val seen = HashSet<String>()

        for (node in nodes) {
            val posterAnchor = node.selectFirst("a.poster[href]")
            val cardTitleAnchor = node.selectFirst("h3.card-title > a[href]")
            val anchor = posterAnchor ?: cardTitleAnchor ?: node.selectFirst("a[href]") ?: continue

            val slug = slugFromUrl(anchor.attr("href"))
            if (slug.isEmpty() || !seen.add(slug)) continue

            val title = anchor.attr("data-title").trim()
                .ifEmpty { cardTitleAnchor?.attr("title")?.trim().orEmpty() }
                .ifEmpty { cardTitleAnchor?.text()?.trim().orEmpty() }
                .ifEmpty { anchor.attr("title").trim() }
                .ifEmpty { node.selectFirst(".name, .title")?.text()?.trim().orEmpty() }
                .ifEmpty { anchor.text().trim() }
            if (title.isEmpty()) continue

            val originalTitle = node.selectFirst("p.card-en")?.text()?.trim().orEmpty()
            val rawYear = anchor.attr("data-year").trim()
            val year = rawYear.toIntOrNull()?.takeIf { it in 1900..2100 }
            val categories = anchor.attr("data-genres")
                .split(',')
                .map { it.trim() }
                .filter(String::isNotEmpty)

            val img = node.selectFirst("a > img, img")
            val onerrorRaw = img?.attr("onerror")?.let { attr ->
                onerrorImgRegex.find(attr)?.groupValues?.getOrNull(1)?.trim().orEmpty()
            }.orEmpty()
            val posterRaw = onerrorRaw.ifEmpty {
                img?.attr("data-src")?.takeIf(String::isNotBlank) ?: img?.attr("src").orEmpty()
            }
            val posterUrl = absolutize(posterRaw, origin)

            val epTagB = node.selectFirst(".ep-tag b")?.text()?.trim().orEmpty()
            val epTagEm = node.selectFirst(".ep-tag em")?.text()?.trim().orEmpty()
            val statusText = (node.selectFirst(".inner .status, .status, .ep-tag")?.text().orEmpty())
                .replace(Regex("\\s+"), " ").trim()

            val langSource = "${epTagEm.ifEmpty { statusText }} $statusText".lowercase()
            val badges = buildList {
                if ("lồng tiếng" in langSource || "long tieng" in langSource || "uslt" in langSource || "ffvn" in langSource) add("L.Tiếng")
                if ("thuyết minh" in langSource || "thuyet minh" in langSource) add("T.Minh")
                if ("vietsub" in langSource || "phụ đề" in langSource || "phu de" in langSource) add("P.Đề")
            }.ifEmpty { listOf("L.Tiếng") }

            val epBadge = when {
                epTagB.isNotEmpty() -> if ('/' in epTagB) "Tập $epTagB" else epTagB
                '/' in statusText -> {
                    val digits = statusText.substringBefore('/').filter(Char::isDigit)
                    if (digits.isNotEmpty()) "Tập $digits" else ""
                }
                else -> ""
            }.ifEmpty {
                anchor.attr("data-ep").trim().ifEmpty { statusText.ifEmpty { "Full" } }
            }

            items += CatalogItem(
                slug = slug,
                title = title,
                originalTitle = originalTitle,
                posterUrl = posterUrl,
                episodeBadge = epBadge,
                langBadges = badges,
                year = year,
                categories = categories,
            )
        }

        val hasNext = doc.selectFirst(
            "a[rel=next], ul.pg-list span.is-current + *, ul.pg-list li:has(span.is-current) + li a[href], ul.pagination li.active + li a[href]",
        ) != null
        return CatalogPage(items = items, hasNext = hasNext)
    }

    fun parseDetail(html: String, origin: String, fallbackSlug: String): DetailData? {
        if (html.isBlank()) return null
        val doc = Jsoup.parse(html, origin)
        val title = (doc.selectFirst("h1.fd-title")
            ?: doc.selectFirst("h1.movie-title span.title-1")
            ?: doc.selectFirst("h1:not(.sr-only)"))
            ?.text()?.trim().orEmpty()
        if (title.isEmpty()) return null

        val rawOriginal = (doc.selectFirst("h2.fd-alt")
            ?: doc.selectFirst("h1.movie-title span.title-2"))
            ?.text()?.trim().orEmpty()
        val originalTitle = rawOriginal.replace(Regex("""\s*\(.*?\)"""), "").trim()

        val yearText = (doc.selectFirst("dl.fd-meta time")
            ?: doc.selectFirst("h1.movie-title span.title-year"))
            ?.text().orEmpty()
        val year = yearRegex.find(yearText)?.groupValues?.getOrNull(1)?.toIntOrNull()

        val posterRaw = doc.selectFirst(".fd-poster img")?.attr("src")?.trim().orEmpty()
            .ifEmpty { doc.selectFirst(".movie-image img")?.attr("src")?.trim().orEmpty() }
        val ogImg = doc.selectFirst("meta[property=og:image]")?.attr("content")?.trim().orEmpty()
        val posterUrl = absolutize(posterRaw.ifEmpty { ogImg }, origin)
        val backdropUrl = absolutize(ogImg.ifEmpty { posterRaw }, origin)

        var plot = (doc.selectFirst(".fd-about p") ?: doc.selectFirst("#info-film"))
            ?.text()?.trim().orEmpty()
        if ("Nội dung:" in plot) {
            plot = plot.substringAfter("Nội dung:").trim()
        }

        val statusText = doc.selectFirst("dl.fd-meta dt:contains(Trạng thái) + dd, dd.status")
            ?.text()?.replace(Regex("\\s+"), " ")?.trim().orEmpty()

        val catType = doc.selectFirst("dd.movie-dd.dd-cat")?.text()?.trim().orEmpty()
        val hasTvSchema = doc.selectFirst("article.fd-inner[itemtype*=TVSeries]") != null
        val hasSeriesCrumb = doc.selectFirst("nav.vp-crumb a[href*=/phim-bo]") != null
        var isSeries = hasTvSchema || hasSeriesCrumb || catType.equals("phim bộ", ignoreCase = true)

        val watchRaw = doc.selectFirst(".fd-act-main a.fd-btn-primary[href]")?.attr("href")
            ?: doc.selectFirst("a.fd-poster[href]")?.attr("href")
            ?: doc.selectFirst("#btn-film-watch[href], a#btn-film-watch[href]")?.attr("href")
            ?: ""
        val watchUrl = if (watchRaw.isNotBlank()) absolutize(watchRaw, origin) else ""

        val categories = doc.select("a[href*=/the-loai/]").mapNotNull { it.text().trim().takeIf(String::isNotEmpty) }
            .distinct().take(6).ifEmpty {
                doc.selectFirst("dl.fd-meta dt:contains(Thể loại) + dd")?.text()
                    ?.split(',')?.map { it.trim() }?.filter(String::isNotEmpty)?.distinct()?.take(6).orEmpty()
            }

        val countries = doc.select("a[href*=/quoc-gia/], a[href*=country=]")
            .mapNotNull { it.text().trim().takeIf(String::isNotEmpty) }
            .distinct().take(3).ifEmpty {
                doc.selectFirst("dl.fd-meta dt:contains(Quốc gia) + dd")?.text()
                    ?.split(',')?.map { it.trim() }?.filter(String::isNotEmpty)?.distinct()?.take(3).orEmpty()
            }

        val inlineEpisodes = parseWatchEpisodes(html, origin)
        if (inlineEpisodes.size > 1) isSeries = true

        return DetailData(
            slug = fallbackSlug,
            title = title,
            originalTitle = originalTitle,
            posterUrl = posterUrl,
            backdropUrl = backdropUrl,
            plot = plot,
            year = year,
            episodeCurrent = statusText.ifEmpty { "Full" },
            isSeries = isSeries,
            watchUrl = watchUrl,
            categories = categories,
            countries = countries,
            inlineEpisodes = inlineEpisodes,
        )
    }

    fun parseWatchEpisodes(html: String, origin: String): List<EpisodeEntry> {
        if (html.isBlank()) return emptyList()
        val doc = Jsoup.parse(html, origin)
        val anchors = doc.select(".fd-eps a.fd-ep[href], .page-tap ul li a[href]")
        val seen = HashSet<String>()
        val episodes = mutableListOf<EpisodeEntry>()
        val allEpisodes = mutableListOf<EpisodeEntry>()

        for ((idx, anchor) in anchors.withIndex()) {
            val anchorCls = " ${anchor.className()} "
            val isLocked = " episode-button-locked " in anchorCls ||
                anchor.attr("aria-disabled").equals("true", ignoreCase = true)
            val epUrl = absolutize(anchor.attr("href"), origin)
            if (epUrl.isEmpty() || !seen.add(epUrl)) continue
            val rawText = anchor.text().replace(Regex("\\s+"), " ").trim()
            val cleaned = rawText.replace(Regex("-End$", RegexOption.IGNORE_CASE), "").trim()
            val epName = when {
                cleaned.matches(Regex("^\\d+$")) -> "Tập ${cleaned.trimStart('0').ifEmpty { "0" }}"
                cleaned.isNotEmpty() -> cleaned
                else -> "Tập ${idx + 1}"
            }
            val epNum = HsProviderSupport.episodeNumber(epName, idx + 1)
            val epSlug = slugFromUrl(epUrl).ifEmpty { "tap-$epNum" }
            val entry = EpisodeEntry(name = epName, slug = epSlug, number = epNum, url = epUrl)
            allEpisodes += entry
            if (!isLocked) {
                episodes += entry
            }
        }
        return episodes.ifEmpty { allEpisodes }
    }

    fun parseWatchEncryptedPayload(html: String): WatchEncryptedPayload {
        val encryptedJson = watchEncryptRegex.find(html)?.groupValues?.getOrNull(2)?.trim()
            ?.takeIf(String::isNotEmpty)
        val s2Src = s2SrcRegex.find(html)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf(String::isNotEmpty)
        return WatchEncryptedPayload(encryptedJson = encryptedJson, s2Src = s2Src)
    }

    fun parseIframeEncryptedFunctions(html: String): Map<String, EncryptedVarFunction> {
        val map = linkedMapOf<String, EncryptedVarFunction>()
        for (match in iframeTrailerFnRegex.findAll(html)) {
            val suffix = match.groupValues[1]
            val passphrase = match.groupValues[2]
            val json = match.groupValues[4].trim()
            if (json.isNotEmpty()) {
                map["urls$suffix"] = EncryptedVarFunction(passphrase = passphrase, json = json)
            }
        }
        return map
    }

    fun parseIframeServerSpans(
        html: String,
        iframeOrigin: String,
        resolvedVars: Map<String, String> = emptyMap(),
    ): List<IframeServerSpan> {
        if (html.isBlank()) return emptyList()
        val doc = Jsoup.parse(html, iframeOrigin)
        data class Candidate(val label: String, val url: String, val priority: Int, val order: Int)
        val candidates = mutableListOf<Candidate>()
        val seen = HashSet<String>()
        var fallbackDisabledDataUrl = ""

        val spans = doc.select("#vb_server_list span")
        for ((idx, span) in spans.withIndex()) {
            val cls = " ${span.className()} "
            val isDisabledHeader = " disabledbutton " in cls
            val isActive = " active " in cls && !isDisabledHeader
            val onclick = span.attr("onclick").trim()
            val dataUrl = span.attr("data-url").trim()

            if (isDisabledHeader && onclick.isEmpty()) {
                if (fallbackDisabledDataUrl.isEmpty() && dataUrl.isNotEmpty()) {
                    fallbackDisabledDataUrl = absolutize(dataUrl, iframeOrigin)
                }
                continue
            }

            var rawTarget = ""
            if (onclick.isNotEmpty()) {
                rawTarget = vbQuotedRegex.find(onclick)?.groupValues?.getOrNull(1)?.trim().orEmpty()
                if (rawTarget.isEmpty()) {
                    val varKey = vbVarRegex.find(onclick)?.groupValues?.getOrNull(1).orEmpty()
                    rawTarget = resolvedVars[varKey]?.trim().orEmpty()
                }
            }
            if (rawTarget.isEmpty() && dataUrl.isNotEmpty()) {
                rawTarget = dataUrl
            }
            val url = absolutize(rawTarget, iframeOrigin)
            if (url.isEmpty() || !seen.add(url)) continue
            val label = span.text().trim().ifEmpty { "Server #${idx + 1}" }
            candidates += Candidate(label = label, url = url, priority = if (isActive) 0 else 1, order = idx)
        }

        val initSrc = s2SrcRegex.find(html)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (initSrc.isNotEmpty()) {
            val initUrl = absolutize(initSrc, iframeOrigin)
            if (initUrl.isNotEmpty() && seen.add(initUrl)) {
                candidates += Candidate(label = "VIP", url = initUrl, priority = 0, order = -1)
            }
        } else if (candidates.isEmpty() && fallbackDisabledDataUrl.isNotEmpty()) {
            candidates += Candidate(label = "VIP", url = fallbackDisabledDataUrl, priority = 0, order = -1)
        }

        return candidates
            .sortedWith(compareBy<Candidate> { it.priority }.thenBy { it.order })
            .map { IframeServerSpan(label = it.label, url = it.url) }
    }

    internal fun normalizeDubStatus(label: String): String {
        val lower = label.lowercase()
        return when {
            "thuyết minh" in lower || "thuyet minh" in lower -> "thuyet-minh"
            "vietsub" in lower || "phụ đề" in lower || "phu de" in lower -> "vietsub"
            else -> "long-tieng"
        }
    }

    internal fun absolutize(raw: String, origin: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("http://", true) || trimmed.startsWith("https://", true)) return trimmed
        if (trimmed.startsWith("//")) return "https:$trimmed"
        return "${origin.trimEnd('/')}/${trimmed.trimStart('/')}"
    }
}
