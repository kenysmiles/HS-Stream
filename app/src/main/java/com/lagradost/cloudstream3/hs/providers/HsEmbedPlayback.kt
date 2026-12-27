package com.lagradost.cloudstream3.hs.providers

import com.lagradost.cloudstream3.utils.ExtractorLink
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object HsEmbedPlayback {
    const val HEADER_EMBED_WEBVIEW = "X-HS-Embed-WebView"
    const val HEADER_EMBED_WEBVIEW_VALUE = "1"

    private val streamcHostRegex = Regex("""(?i)^(?:embed\d*\.)?streamc\.xyz$""")
    private val allowedSubresourceSuffixes = listOf(
        ".m3u8", ".ts", ".mp4", ".m4s", ".aac", ".vtt", ".srt",
    )
    private val allowedInfraDomains = listOf(
        "streamc.xyz",
        "jwpcdn.com",
        "jwpsrv.com",
        "jwpltx.com",
        "jwplatform.com",
        "abyss.to",
        "abysscdn.com",
        "abyssplayer.com",
        "iamcdn.net",
        "hydrax.net",
        "short.ink",
        "rophim12.com",
        "cloudflare.com",
        "challenges.cloudflare.com",
        "googleapis.com",
        "gstatic.com",
        "imasdk.googleapis.com",
        "doubleclick.net",
        "googlesyndication.com",
    )
    private val blockedAdTrackerDomains = listOf(
        "astronautlividlyreformer.com",
        "popads.net",
        "popcash.net",
        "propellerads.com",
        "juicyads.com",
        "exoclick.com",
        "adsterra.com",
        "clickadu.com",
        "hilltopads.net",
        "histats.com",
        "acint.net",
        "yandex.ru",
    )

    const val POLL_STATUS_VERIFYING = "VERIFYING"
    const val POLL_STATUS_AD = "AD"

    data class VideoState(
        val positionMs: Long,
        val durationMs: Long,
        val isPaused: Boolean,
        val isEnded: Boolean,
        val seekCompleted: Boolean = false,
        val mappedPositionMs: Long? = null,
    )

    sealed interface PollResult {
        data object Verifying : PollResult
        data object SkippingAd : PollResult
        data object Idle : PollResult
        data class Ready(val state: VideoState) : PollResult
    }

    fun isDirectEmbedWebViewHost(host: String?): Boolean {
        val cleanHost = host?.trim().orEmpty()
        return cleanHost.isNotEmpty() && streamcHostRegex.matches(cleanHost)
    }

    fun requiresSandboxedIframe(embedUrl: String): Boolean {
        val host = embedUrl.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
        if (host.isEmpty()) return false
        return "abyss." in host ||
            "abysscdn." in host ||
            "abyssplayer." in host ||
            "hydrax." in host ||
            domainMatches(host, "short.ink")
    }

    fun requiresIframeWrapper(embedUrl: String): Boolean {
        val host = embedUrl.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
        if (host.isEmpty()) return false
        return isDirectEmbedWebViewHost(host) || requiresSandboxedIframe(embedUrl)
    }

    fun buildIframeWrapperHtml(embedUrl: String): String {
        val escapedUrl = buildString(embedUrl.length + 16) {
            for (ch in embedUrl.trim()) {
                when (ch) {
                    '&' -> append("&amp;")
                    '"' -> append("&quot;")
                    '\'' -> append("&#39;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    else -> append(ch)
                }
            }
        }
        val sandboxAttr = if (requiresSandboxedIframe(embedUrl)) {
            " sandbox=\"allow-scripts allow-same-origin allow-forms allow-presentation\""
        } else {
            ""
        }
        return """
            <!DOCTYPE html>
            <html>
            <head>
            <meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no">
            <style>
            html,body{margin:0;padding:0;width:100%;height:100%;background:#000;overflow:hidden;}
            iframe{position:fixed;inset:0;width:100%;height:100%;border:0;background:#000;}
            </style>
            </head>
            <body>
            <iframe id="hs-embed-frame" src="$escapedUrl"$sandboxAttr allow="autoplay; encrypted-media; picture-in-picture; fullscreen" allowfullscreen referrerpolicy="origin"></iframe>
            </body>
            </html>
        """.trimIndent()
    }

    fun embedHeaders(referer: String): Map<String, String> = buildMap {
        put(HEADER_EMBED_WEBVIEW, HEADER_EMBED_WEBVIEW_VALUE)
        if (referer.isNotBlank()) {
            put("Referer", referer)
        }
    }

    fun isWebViewEmbed(link: ExtractorLink?): Boolean {
        val headers = link?.headers ?: return false
        return headers.entries.any { (key, value) ->
            key.equals(HEADER_EMBED_WEBVIEW, ignoreCase = true) &&
                value.trim() == HEADER_EMBED_WEBVIEW_VALUE
        }
    }

    /**
     * Allows top-level navigation to the embed origin itself and Cloudflare verification
     * pages while blocking ad popups, app-store redirects, and unrelated external domains.
     */
    fun shouldAllowMainFrameNavigation(initialEmbedUrl: String, targetUrl: String): Boolean {
        if (targetUrl.equals("about:blank", ignoreCase = true)) return true
        val target = targetUrl.toHttpUrlOrNull() ?: return false
        if (target.scheme != "https" && target.scheme != "http") return false

        val targetHost = target.host.lowercase()
        val initialHost = initialEmbedUrl.toHttpUrlOrNull()?.host?.lowercase().orEmpty()

        if (initialHost.isNotEmpty() && targetHost == initialHost) return true
        if (isSameBaseDomain(initialHost, targetHost)) return true
        if (targetHost == "streamc.xyz" || targetHost.endsWith(".streamc.xyz")) return true
        if (targetHost == "short.ink" || targetHost.endsWith(".short.ink")) return true
        if (targetHost == "abyssplayer.com" || targetHost.endsWith(".abyssplayer.com")) return true
        if (targetHost == "hydrax.net" || targetHost.endsWith(".hydrax.net")) return true
        if (targetHost == "cloudflare.com" || targetHost.endsWith(".cloudflare.com")) return true

        return false
    }

    /**
     * Drops third-party popup/banner/analytics scripts inside the NGUONC embed WebView
     * while preserving StreamC, JWPlayer, Cloudflare Turnstile, Google IMA/VAST (so
     * ad-block detection stays quiet), and actual video streams.
     */
    fun shouldBlockSubresourceRequest(embedPageUrl: String, requestUrl: String): Boolean {
        val target = requestUrl.toHttpUrlOrNull() ?: return false
        if (target.scheme != "https" && target.scheme != "http") return false
        val host = target.host.lowercase()
        val path = target.encodedPath.lowercase()
        if (allowedSubresourceSuffixes.any { path.endsWith(it) }) return false

        val initialHost = embedPageUrl.toHttpUrlOrNull()?.host?.lowercase().orEmpty()
        // Never intercept subresources on StreamC (embed*.streamc.xyz): replacing ad-probe scripts
        // with 0-byte responses triggers StreamC's hard anti-adblock lock screen. Popups and external
        // redirects remain blocked by onCreateWindow and shouldOverrideUrlLoading.
        if (isDirectEmbedWebViewHost(initialHost)) return false
        if (initialHost.isNotEmpty() && (host == initialHost || isSameBaseDomain(initialHost, host))) {
            return false
        }
        if (allowedInfraDomains.any { domainMatches(host, it) }) return false
        return blockedAdTrackerDomains.any { domainMatches(host, it) }
    }

    private fun domainMatches(host: String, domain: String): Boolean =
        host == domain || host.endsWith(".$domain")

    fun parsePollResult(rawJsEvalResult: String?): PollResult {
        val unquoted = rawJsEvalResult
            ?.trim()
            ?.removeSurrounding("\"")
            ?.trim()
            .orEmpty()
        if (unquoted.isEmpty() || unquoted == "null") return PollResult.Idle
        if (unquoted == POLL_STATUS_VERIFYING) return PollResult.Verifying
        if (unquoted == POLL_STATUS_AD) return PollResult.SkippingAd
        return parseVideoState(unquoted)?.let(PollResult::Ready) ?: PollResult.Idle
    }

    fun parseVideoState(rawJsEvalResult: String?): VideoState? {
        val unquoted = rawJsEvalResult
            ?.trim()
            ?.removeSurrounding("\"")
            ?.trim()
            .orEmpty()
        if (
            unquoted.isEmpty() ||
            unquoted == "null" ||
            unquoted == POLL_STATUS_VERIFYING ||
            unquoted == POLL_STATUS_AD
        ) {
            return null
        }
        val parts = unquoted.split(',')
        if (parts.size < 4) return null

        val positionMs = parts[0].toLongOrNull()?.coerceAtLeast(0L) ?: return null
        val durationMs = parts[1].toLongOrNull() ?: return null
        if (durationMs <= 0L) return null
        val isPaused = parts[2] == "1"
        val isEnded = parts[3] == "1"

        val mappedPositionMs = parts.getOrNull(5)?.toLongOrNull()?.takeIf { it >= 0L }
        return VideoState(
            positionMs = positionMs.coerceAtMost(durationMs),
            durationMs = durationMs,
            isPaused = isPaused,
            isEnded = isEnded,
            seekCompleted = parts.getOrNull(4) == "1",
            mappedPositionMs = mappedPositionMs?.coerceAtMost(durationMs),
        )
    }

    private fun isSameBaseDomain(hostA: String, hostB: String): Boolean {
        if (hostA.isBlank() || hostB.isBlank()) return false
        val partsA = hostA.split('.')
        val partsB = hostB.split('.')
        if (partsA.size < 2 || partsB.size < 2) return false
        val baseA = partsA.takeLast(2).joinToString(".")
        val baseB = partsB.takeLast(2).joinToString(".")
        return baseA == baseB
    }
}
