package com.lagradost.cloudstream3.hs.providers

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody

/**
 * Strips spliced full-screen video ad pods (such as `/v9/<hash>/segment_0001..0009.ts`)
 * from KKPHIM HLS media playlists while preserving in-movie segments (including
 * `convertv9/<name>.ts` segments that contain real movie scenes and dialogue).
 */
internal object KKPhimHlsSanitizer {
    private const val MAX_PLAYLIST_BYTES = 2 * 1024 * 1024L
    private const val MIN_PRIMARY_MOVIE_DURATION_SEC = 120.0
    private const val MAX_AD_POD_DURATION_SEC = 120.0
    private const val MAX_AD_POD_DURATION_RATIO = 0.25

    private val convertSubdirRegex = Regex("""(?i)/convertv\d+/$""")
    private val explicitAdPathRegex = Regex(
        """(?i)(?:^|/)(?:adjump|ads?|v\d+/[0-9a-f]{16,})/""",
    )
    private val ophimAdExtinfPrefixes = listOf(
        "#EXTINF:3.920000,",
        "#EXTINF:0.760000,",
        "#EXTINF:2.000000,",
        "#EXTINF:2.500000,",
        "#EXTINF:2.000000,",
        "#EXTINF:2.420000,",
        "#EXTINF:2.000000,",
        "#EXTINF:0.780000,",
        "#EXTINF:1.960000,",
        "#EXTINF:2.000000",
        "#EXTINF:1.760000,",
        "#EXTINF:3.200000,",
        "#EXTINF:2.000000,",
        "#EXTINF:1.360000,",
        "#EXTINF:2.000000,",
        "#EXTINF:2.000000,",
        "#EXTINF:0.720000,",
    )

    val interceptor: Interceptor = Interceptor { chain ->
        val originalRequest = chain.request()
        val isM3u8Path = originalRequest.url.encodedPath.endsWith(".m3u8", ignoreCase = true)
        val request = if (isM3u8Path) {
            // Let OkHttp's BridgeInterceptor handle transparent gzip decompression cleanly.
            originalRequest.newBuilder().removeHeader("Accept-Encoding").build()
        } else {
            originalRequest
        }

        val response = chain.proceed(request)
        sanitizeResponse(response)
    }

    fun sanitizeResponse(response: Response): Response {
        if (!response.isSuccessful) return response
        val path = response.request.url.encodedPath
        val contentType = response.header("Content-Type").orEmpty()
        val looksLikePlaylist = path.endsWith(".m3u8", ignoreCase = true) ||
            contentType.contains("mpegurl", ignoreCase = true) ||
            contentType.contains("x-mpegurl", ignoreCase = true)
        if (!looksLikePlaylist) return response

        val body = response.body
        val declaredLength = body.contentLength()
        if (declaredLength > MAX_PLAYLIST_BYTES) return response

        val originalText = runCatching { body.string() }.getOrElse { return response }
        val sanitizedText = sanitizePlaylist(originalText, response.request.url.toString())
        val outBytes = sanitizedText.toByteArray(Charsets.UTF_8)
        val m3u8MediaType = "application/vnd.apple.mpegurl; charset=utf-8".toMediaType()

        return response.newBuilder()
            .removeHeader("Content-Encoding")
            .header("Content-Type", "application/vnd.apple.mpegurl")
            .header("Content-Length", outBytes.size.toString())
            .body(outBytes.toResponseBody(m3u8MediaType))
            .build()
    }

    fun sanitizePlaylist(playlistText: String, playlistUrl: String): String {
        val preStripped = stripKnownOphimAdBlocks(playlistText)
        val trimmed = preStripped.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (!trimmed.startsWith("#EXTM3U")) return preStripped
        if (trimmed.contains("#EXT-X-STREAM-INF")) return preStripped
        if (!trimmed.contains("#EXT-X-DISCONTINUITY")) return preStripped

        val baseUrl = playlistUrl.toHttpUrlOrNull() ?: return preStripped
        val lines = preStripped.split(Regex("\r?\n"))

        val headerLines = mutableListOf<String>()
        val sections = mutableListOf<PlaylistSection>()
        val footerLines = mutableListOf<String>()

        var currentSegments = mutableListOf<SegmentEntry>()
        var pendingTags = mutableListOf<String>()
        var pendingDuration = 0.0
        var seenAnySegmentOrDiscontinuity = false
        var sawDiscontinuityBeforeCurrent = false

        fun flushSection() {
            if (currentSegments.isNotEmpty()) {
                sections += PlaylistSection(
                    hadLeadingDiscontinuity = sawDiscontinuityBeforeCurrent,
                    segments = currentSegments,
                )
                currentSegments = mutableListOf()
            }
        }

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue

            when {
                line == "#EXT-X-DISCONTINUITY" -> {
                    flushSection()
                    pendingTags.clear()
                    pendingDuration = 0.0
                    seenAnySegmentOrDiscontinuity = true
                    sawDiscontinuityBeforeCurrent = true
                }

                line == "#EXT-X-ENDLIST" -> {
                    flushSection()
                    footerLines += line
                }

                line.startsWith("#EXTINF:", ignoreCase = true) -> {
                    seenAnySegmentOrDiscontinuity = true
                    pendingDuration = parseExtInfDuration(line)
                    pendingTags += line
                }

                line.startsWith("#") -> {
                    if (!seenAnySegmentOrDiscontinuity && isPlaylistHeaderTag(line)) {
                        headerLines += line
                    } else {
                        pendingTags += line
                    }
                }

                else -> {
                    seenAnySegmentOrDiscontinuity = true
                    val resolved = baseUrl.resolve(line)
                    val exactDir = resolved?.let(::exactDirectoryKey).orEmpty()
                    val logicalRoot = normalizeMovieRootDir(exactDir)
                    currentSegments += SegmentEntry(
                        tags = pendingTags.toList(),
                        uriLine = line,
                        durationSec = pendingDuration,
                        exactDirKey = exactDir,
                        logicalRootKey = logicalRoot,
                    )
                    pendingTags = mutableListOf()
                    pendingDuration = 0.0
                }
            }
        }
        flushSection()

        if (sections.size <= 1) return playlistText

        val durationByLogicalRoot = mutableMapOf<String, Double>()
        var totalDuration = 0.0
        for (section in sections) {
            for (seg in section.segments) {
                totalDuration += seg.durationSec
                if (seg.logicalRootKey.isNotEmpty()) {
                    durationByLogicalRoot[seg.logicalRootKey] =
                        (durationByLogicalRoot[seg.logicalRootKey] ?: 0.0) + seg.durationSec
                }
            }
        }

        val dominantRootEntry = durationByLogicalRoot.maxByOrNull { it.value } ?: return playlistText
        val dominantRootKey = dominantRootEntry.key
        val dominantRootDuration = dominantRootEntry.value
        if (dominantRootDuration < MIN_PRIMARY_MOVIE_DURATION_SEC) return playlistText

        var removedAnyAdSection = false
        val keptSections = mutableListOf<KeptSection>()
        var removedBetweenPrevAndCurrent = false

        for (section in sections) {
            if (isSplicedAdSection(section, dominantRootKey, totalDuration)) {
                removedAnyAdSection = true
                removedBetweenPrevAndCurrent = true
            } else {
                keptSections += KeptSection(
                    section = section,
                    hadRemovedAdImmediatelyBefore = removedBetweenPrevAndCurrent,
                )
                removedBetweenPrevAndCurrent = false
            }
        }

        if (!removedAnyAdSection || keptSections.isEmpty()) return playlistText

        val out = StringBuilder(playlistText.length)
        headerLines.forEach { out.append(it).append('\n') }

        keptSections.forEachIndexed { index, kept ->
            if (index > 0) {
                val prevDir = keptSections[index - 1].section.segments.last().exactDirKey
                val currDir = kept.section.segments.first().exactDirKey
                val needsDiscontinuity = if (kept.hadRemovedAdImmediatelyBefore) {
                    // If the removed ad sat between two segments from the exact same movie encode
                    // directory, their PTS timestamps are continuous so no discontinuity is needed.
                    prevDir != currDir
                } else {
                    kept.section.hadLeadingDiscontinuity
                }
                if (needsDiscontinuity) {
                    out.append("#EXT-X-DISCONTINUITY\n")
                }
            }
            for (seg in kept.section.segments) {
                for (tag in seg.tags) {
                    out.append(tag).append('\n')
                }
                out.append(seg.uriLine).append('\n')
            }
        }

        footerLines.forEach { out.append(it).append('\n') }
        return out.toString()
    }

    private fun isSplicedAdSection(
        section: PlaylistSection,
        dominantRootKey: String,
        totalDuration: Double,
    ): Boolean {
        val sectionDuration = section.segments.sumOf { it.durationSec }
        if (sectionDuration <= 0.0 || sectionDuration > MAX_AD_POD_DURATION_SEC) return false
        if (totalDuration > 0.0 && sectionDuration / totalDuration > MAX_AD_POD_DURATION_RATIO) {
            return false
        }

        val allOutsideDominantMovieRoot = section.segments.all { seg ->
            seg.logicalRootKey.isNotEmpty() && !seg.logicalRootKey.startsWith(dominantRootKey)
        }
        if (allOutsideDominantMovieRoot) return true

        return section.segments.all { seg ->
            explicitAdPathRegex.containsMatchIn(seg.uriLine)
        }
    }

    private fun isPlaylistHeaderTag(line: String): Boolean {
        val upper = line.uppercase()
        return upper == "#EXTM3U" ||
            upper.startsWith("#EXT-X-VERSION:") ||
            upper.startsWith("#EXT-X-TARGETDURATION:") ||
            upper.startsWith("#EXT-X-MEDIA-SEQUENCE:") ||
            upper.startsWith("#EXT-X-PLAYLIST-TYPE:") ||
            upper.startsWith("#EXT-X-INDEPENDENT-SEGMENTS") ||
            upper.startsWith("#EXT-X-ALLOW-CACHE:")
    }

    private fun parseExtInfDuration(line: String): Double {
        val raw = line.substringAfter(':', "").substringBefore(',').trim()
        return raw.toDoubleOrNull()?.coerceAtLeast(0.0) ?: 0.0
    }

    private fun exactDirectoryKey(url: HttpUrl): String {
        val path = url.encodedPath
        val slash = path.lastIndexOf('/')
        val dir = if (slash >= 0) path.substring(0, slash + 1) else "/"
        return "${url.scheme}://${url.host.lowercase()}$dir"
    }

    /**
     * Treats KKPHIM's `convertv9/` watermarked real-movie subdirectory as part of its parent
     * HLS directory so those 24-second movie scenes are never mistaken for external ad pods.
     */
    private fun normalizeMovieRootDir(exactDirKey: String): String =
        exactDirKey.replace(convertSubdirRegex, "/")

    fun stripKnownOphimAdBlocks(playlistText: String): String {
        if (!playlistText.contains("#EXT-X-DISCONTINUITY")) return playlistText
        val lines = playlistText.split(Regex("\r?\n"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        val total = lines.size
        val out = ArrayList<String>(total)
        var removed = false
        var i = 0
        while (i < total) {
            if (lines[i] == "#EXT-X-DISCONTINUITY" && matchesOphimAdBlockAt(lines, i, total)) {
                removed = true
                val skip = if (i + 35 < total && lines[i + 35] == "#EXT-X-DISCONTINUITY") 35 else 34
                i += skip + 1
                continue
            }
            out.add(lines[i])
            i += 1
        }
        return if (removed) out.joinToString("\n", postfix = "\n") else playlistText
    }

    private fun matchesOphimAdBlockAt(lines: List<String>, startIdx: Int, total: Int): Boolean {
        if (startIdx + 34 >= total) return false
        for (segIdx in ophimAdExtinfPrefixes.indices) {
            val line = lines.getOrNull(startIdx + 1 + segIdx * 2).orEmpty()
            if (!line.startsWith(ophimAdExtinfPrefixes[segIdx])) return false
        }
        return true
    }

    private data class SegmentEntry(
        val tags: List<String>,
        val uriLine: String,
        val durationSec: Double,
        val exactDirKey: String,
        val logicalRootKey: String,
    )

    private data class PlaylistSection(
        val hadLeadingDiscontinuity: Boolean,
        val segments: List<SegmentEntry>,
    )

    private data class KeptSection(
        val section: PlaylistSection,
        val hadRemovedAdImmediatelyBefore: Boolean,
    )
}
