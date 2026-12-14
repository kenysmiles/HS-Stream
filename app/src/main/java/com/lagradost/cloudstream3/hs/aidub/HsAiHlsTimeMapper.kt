package com.lagradost.cloudstream3.hs.aidub

import com.lagradost.cloudstream3.hs.providers.YanHH3DPlayback
import kotlin.math.abs

data class HsAiPlaylistSegment(
    val index: Int,
    val tailKey: String,
    val startSec: Double,
    val endSec: Double,
    val durationSec: Double,
    val cc: Int,
)

data class HsAiHlsSyncAnchor(
    val idx: Int,
    val cc: Int,
    val m0: Double,
    val m1: Double,
    val pts0: Double,
    val dur: Double? = null,
)

data class HsAiMappedTimeAnchor(
    val idx: Int,
    val cc: Int,
    val p0: Double,
    val p1: Double,
    val m0: Double,
    val m1: Double,
)

data class HsAiTsPtsSpan(
    val pts0: Double,
    val ptsEnd: Double,
    val actualDur: Double?,
)

class HsAiHlsTimeMapper {
    private data class PtsRecord(
        val pts0: Double,
        val actualDur: Double?,
    )

    private val lock = Any()
    private var segments: List<HsAiPlaylistSegment> = emptyList()
    private var segByTailKey: Map<String, List<HsAiPlaylistSegment>> = emptyMap()
    private val ptsBySegIndex = HashMap<Int, PtsRecord>()
    private val pendingPtsByTailKey = HashMap<String, PtsRecord>()
    private val exoChunksByCc = HashMap<Int, java.util.TreeMap<Int, Double>>()
    private var lastLoadedSegIndex: Int = -1
    private var pendingSeekCheck: Boolean = false
    private var awaitingPostSeekChunk: Boolean = false
    private val pendingExoLoads = ArrayList<Pair<String, Long>>()
    private var exoAnchors: List<HsAiMappedTimeAnchor> = emptyList()
    private var webViewAnchors: List<HsAiMappedTimeAnchor> = emptyList()
    private var lastRawPlayerSec: Double = Double.NaN
    private var lastMappedCueSec: Double = Double.NaN

    fun resetAll() {
        synchronized(lock) {
            segments = emptyList()
            segByTailKey = emptyMap()
            ptsBySegIndex.clear()
            pendingPtsByTailKey.clear()
            exoChunksByCc.clear()
            lastLoadedSegIndex = -1
            pendingSeekCheck = false
            awaitingPostSeekChunk = false
            pendingExoLoads.clear()
            exoAnchors = emptyList()
            webViewAnchors = emptyList()
            lastRawPlayerSec = Double.NaN
            lastMappedCueSec = Double.NaN
        }
    }

    fun setPlaylist(playlistText: String) {
        val parsed = parseMediaPlaylistSegments(playlistText)
        if (parsed.isEmpty()) return
        synchronized(lock) {
            segments = parsed
            segByTailKey = parsed.groupBy { it.tailKey }
            if (pendingPtsByTailKey.isNotEmpty()) {
                for ((key, rec) in pendingPtsByTailKey) {
                    val seg = segByTailKey[key]?.firstOrNull() ?: continue
                    ptsBySegIndex.putIfAbsent(seg.index, rec)
                }
            }
            if (pendingExoLoads.isNotEmpty()) {
                val loads = pendingExoLoads.toList()
                pendingExoLoads.clear()
                for ((url, startMs) in loads) {
                    recordExoChunkLocked(url, startMs)
                }
            }
            rebuildExoAnchorsLocked()
        }
    }

    fun hasPlaylist(): Boolean = synchronized(lock) { segments.isNotEmpty() }

    fun resolveSegmentIndex(url: String, fallbackTimeSec: Double? = null): Int? = synchronized(lock) {
        findSegmentLocked(url, fallbackTimeSec)?.index
    }

    fun recordSegmentPts(segIndex: Int, pts0: Double, actualDur: Double? = null) {
        if (!pts0.isFinite() || pts0 < 0.0) return
        synchronized(lock) {
            val prev = ptsBySegIndex[segIndex]
            val mergedDur = actualDur?.takeIf { it.isFinite() && it > 0.05 } ?: prev?.actualDur
            ptsBySegIndex[segIndex] = PtsRecord(pts0 = pts0, actualDur = mergedDur)
            rebuildExoAnchorsLocked()
        }
    }

    fun recordSegmentPtsFromBytes(url: String, bytes: ByteArray, length: Int = bytes.size): HsAiTsPtsSpan? {
        if (url.isBlank() || length <= 0) return null
        val span = parseTsSegmentPtsSpan(bytes, length)
        val pts0 = span?.pts0 ?: parseMp4SegmentTfdtSec(bytes, length) ?: return null
        val actualDur = span?.actualDur
        val key = segTailKey(url)
        synchronized(lock) {
            val rec = PtsRecord(pts0 = pts0, actualDur = actualDur)
            val candidates = segByTailKey[key]
            if (candidates != null && candidates.isNotEmpty()) {
                for (seg in candidates) {
                    val prev = ptsBySegIndex[seg.index]
                    ptsBySegIndex[seg.index] = PtsRecord(
                        pts0 = pts0,
                        actualDur = actualDur ?: prev?.actualDur,
                    )
                }
                rebuildExoAnchorsLocked()
            } else if (key.isNotBlank()) {
                if (pendingPtsByTailKey.size > 256) pendingPtsByTailKey.clear()
                pendingPtsByTailKey[key] = rec
            }
        }
        return span ?: HsAiTsPtsSpan(pts0 = pts0, ptsEnd = pts0, actualDur = null)
    }

    fun ingestServerSyncAnchors(anchors: List<HsAiHlsSyncAnchor>) {
        if (anchors.isEmpty()) return
        synchronized(lock) {
            var changed = false
            for (a in anchors) {
                if (a.idx < 0 || !a.pts0.isFinite() || a.pts0 < 0.0) continue
                val prev = ptsBySegIndex[a.idx]
                val nextDur = a.dur?.takeIf { it.isFinite() && it > 0.05 } ?: prev?.actualDur
                if (prev == null || abs(prev.pts0 - a.pts0) > 0.005 || (nextDur != null && prev.actualDur == null)) {
                    ptsBySegIndex[a.idx] = PtsRecord(pts0 = a.pts0, actualDur = nextDur)
                    changed = true
                }
            }
            if (changed) {
                rebuildExoAnchorsLocked()
            }
        }
    }

    fun onExoSeek(targetPosMs: Long = -1L) {
        synchronized(lock) {
            webViewAnchors = emptyList()
            lastRawPlayerSec = Double.NaN
            lastMappedCueSec = Double.NaN
            if (targetPosMs < 0L || exoAnchors.isEmpty()) {
                exoChunksByCc.clear()
                pendingExoLoads.clear()
                exoAnchors = emptyList()
                lastLoadedSegIndex = -1
                pendingSeekCheck = false
                awaitingPostSeekChunk = targetPosMs >= 0L
                return
            }
            val targetSec = targetPosMs / 1000.0
            val minP0 = exoAnchors.minOf { it.p0 }
            val maxP1 = exoAnchors.maxOf { it.p1 }
            if (targetSec < minP0 - 0.5 || targetSec > maxP1 + 0.5) {
                exoChunksByCc.clear()
                pendingExoLoads.clear()
                exoAnchors = emptyList()
                lastLoadedSegIndex = -1
                pendingSeekCheck = false
                awaitingPostSeekChunk = true
            } else {
                // Target is inside currently-loaded range (e.g. ExoPlayer back/forward buffer seek).
                // Preserve anchors until a non-contiguous chunk load proves TimestampAdjuster actually reset.
                pendingSeekCheck = true
            }
        }
    }

    fun onExoMediaChunkLoaded(url: String, mediaStartTimeMs: Long) {
        if (mediaStartTimeMs < 0L) return
        synchronized(lock) {
            if (segments.isEmpty()) {
                if (pendingExoLoads.size > 64) pendingExoLoads.removeAt(0)
                pendingExoLoads.add(url to mediaStartTimeMs)
                return
            }
            if (recordExoChunkLocked(url, mediaStartTimeMs)) {
                rebuildExoAnchorsLocked()
            }
        }
    }

    fun importInitialExoState(
        chunkLoads: List<Pair<String, Long>>,
        ptsSamples: Map<String, Double>,
        ptsDurs: Map<String, Double> = emptyMap(),
    ) {
        synchronized(lock) {
            for ((url, pts0) in ptsSamples) {
                if (!pts0.isFinite() || pts0 < 0.0) continue
                val dur = ptsDurs[url]?.takeIf { it.isFinite() && it > 0.05 }
                val key = segTailKey(url)
                if (key.isBlank()) continue
                val segs = segByTailKey[key]
                if (segs != null) {
                    for (seg in segs) {
                        val prev = ptsBySegIndex[seg.index]
                        if (prev == null || (dur != null && prev.actualDur == null)) {
                            ptsBySegIndex[seg.index] = PtsRecord(pts0 = prev?.pts0 ?: pts0, actualDur = dur ?: prev?.actualDur)
                        }
                    }
                } else {
                    val prev = pendingPtsByTailKey[key]
                    if (prev == null || (dur != null && prev.actualDur == null)) {
                        pendingPtsByTailKey[key] = PtsRecord(pts0 = prev?.pts0 ?: pts0, actualDur = dur ?: prev?.actualDur)
                    }
                }
            }
            for ((url, startMs) in chunkLoads) {
                if (startMs < 0L) continue
                if (segments.isEmpty()) {
                    if (pendingExoLoads.size > 64) pendingExoLoads.removeAt(0)
                    pendingExoLoads.add(url to startMs)
                } else {
                    recordExoChunkLocked(url, startMs)
                }
            }
            rebuildExoAnchorsLocked()
        }
    }

    fun updateWebViewAnchors(rawAnchors: List<HsAiMappedTimeAnchor>, tailKeys: List<String> = emptyList()) {
        synchronized(lock) {
            if (rawAnchors.isEmpty()) return
            if (segments.isEmpty() || tailKeys.size != rawAnchors.size) {
                webViewAnchors = rawAnchors.sortedBy { it.p0 }
                return
            }
            val mapped = ArrayList<HsAiMappedTimeAnchor>(rawAnchors.size)
            for (i in rawAnchors.indices) {
                val a = rawAnchors[i]
                val key = tailKeys[i]
                val seg = segByTailKey[key]?.firstOrNull()
                if (seg != null) {
                    mapped += HsAiMappedTimeAnchor(
                        idx = seg.index,
                        cc = seg.cc,
                        p0 = a.p0,
                        p1 = a.p1,
                        m0 = seg.startSec,
                        m1 = seg.endSec,
                    )
                } else if (a.m1 > a.m0) {
                    mapped += a
                }
            }
            if (mapped.isNotEmpty()) {
                webViewAnchors = mapped.sortedBy { it.p0 }
            }
        }
    }

    fun mapPlayerTimeToCueTime(rawPlayerSec: Double): Double {
        val t = maxOf(0.0, rawPlayerSec)
        return synchronized(lock) {
            if (awaitingPostSeekChunk && webViewAnchors.isEmpty() && exoChunksByCc.isEmpty()) {
                lastRawPlayerSec = t
                return@synchronized t
            }
            val anchors = if (webViewAnchors.isNotEmpty()) webViewAnchors else exoAnchors
            val smoothStep = lastRawPlayerSec.isFinite() && abs(t - lastRawPlayerSec) <= 4.0
            val hint = if (smoothStep && lastMappedCueSec.isFinite()) lastMappedCueSec else null
            val mapped = mapTimeWithAnchors(t, anchors, hint)
            lastRawPlayerSec = t
            lastMappedCueSec = mapped
            mapped
        }
    }

    internal fun activeAnchorsSnapshot(): List<HsAiMappedTimeAnchor> = synchronized(lock) {
        if (webViewAnchors.isNotEmpty()) webViewAnchors else exoAnchors
    }

    private fun findSegmentLocked(url: String, fallbackTimeSec: Double?): HsAiPlaylistSegment? {
        if (segments.isEmpty()) return null
        val key = segTailKey(url)
        val matches = if (key.isNotBlank()) segByTailKey[key] else null
        if (!matches.isNullOrEmpty()) {
            if (matches.size == 1 || fallbackTimeSec == null) return matches.first()
            return matches.minByOrNull { abs(it.startSec - fallbackTimeSec) }
        }
        if (fallbackTimeSec != null && fallbackTimeSec >= 0.0) {
            val best = segments.minByOrNull { abs(it.startSec - fallbackTimeSec) }
            if (best != null && abs(best.startSec - fallbackTimeSec) <= 2.5) {
                return best
            }
        }
        return null
    }

    private fun recordExoChunkLocked(url: String, mediaStartTimeMs: Long): Boolean {
        val mediaStartSec = mediaStartTimeMs / 1000.0
        val seg = findSegmentLocked(url, mediaStartSec) ?: return false
        awaitingPostSeekChunk = false
        if (pendingSeekCheck) {
            pendingSeekCheck = false
            val isContiguous = lastLoadedSegIndex >= 0 &&
                seg.index > lastLoadedSegIndex &&
                seg.index <= lastLoadedSegIndex + 2
            if (!isContiguous) {
                exoChunksByCc.clear()
            }
        }
        lastLoadedSegIndex = seg.index
        val ccMap = exoChunksByCc.getOrPut(seg.cc) { java.util.TreeMap() }
        val prev = ccMap[seg.index]
        if (prev == null || abs(prev - mediaStartSec) > 0.01) {
            ccMap[seg.index] = mediaStartSec
            return true
        }
        return false
    }

    private fun rebuildExoAnchorsLocked() {
        if (segments.isEmpty() || ptsBySegIndex.isEmpty() || awaitingPostSeekChunk) {
            exoAnchors = emptyList()
            return
        }
        val out = ArrayList<HsAiMappedTimeAnchor>()
        val segsByCc = segments.groupBy { it.cc }
        val hasAnyExoChunks = exoChunksByCc.isNotEmpty()
        for ((cc, ccSegs) in segsByCc) {
            val loadedMap = exoChunksByCc[cc]
            val tsOffset: Double? = if (loadedMap != null && loadedMap.isNotEmpty()) {
                val earliestLoadedIdx = loadedMap.firstKey()
                val matched = loadedMap.entries.firstOrNull { (sIdx, _) ->
                    (sIdx - earliestLoadedIdx) <= 2 && ptsBySegIndex.containsKey(sIdx)
                }
                if (matched != null) {
                    val anchorPts = ptsBySegIndex[matched.key]!!
                    matched.value - anchorPts.pts0
                } else {
                    null
                }
            } else if (!hasAnyExoChunks || cc > 0) {
                // Continuous fallback for WebView or upcoming discontinuity domains using server hlsSyncAnchors:
                // ExoPlayer / hls.js anchors each new cc at its first segment's manifest start time.
                val firstWithPts = ccSegs.take(2).firstOrNull { ptsBySegIndex.containsKey(it.index) }
                if (firstWithPts != null) {
                    firstWithPts.startSec - ptsBySegIndex[firstWithPts.index]!!.pts0
                } else {
                    null
                }
            } else {
                null
            }
            if (tsOffset == null || !tsOffset.isFinite()) continue
            for (i in ccSegs.indices) {
                val seg = ccSegs[i]
                val rec = ptsBySegIndex[seg.index] ?: continue
                val p0 = rec.pts0 + tsOffset
                val nextSeg = ccSegs.getOrNull(i + 1)
                val nextRec = if (nextSeg != null && nextSeg.index == seg.index + 1) ptsBySegIndex[nextSeg.index] else null
                val p1 = when {
                    nextRec != null && nextRec.pts0 > rec.pts0 -> nextRec.pts0 + tsOffset
                    rec.actualDur != null && rec.actualDur > 0.05 -> p0 + rec.actualDur
                    else -> {
                        val prevSeg = ccSegs.getOrNull(i - 1)
                        val prevRec = if (prevSeg != null && prevSeg.index == seg.index - 1) ptsBySegIndex[prevSeg.index] else null
                        val localRate = if (prevRec != null && rec.pts0 > prevRec.pts0 && prevSeg!!.durationSec > 0.2) {
                            ((rec.pts0 - prevRec.pts0) / prevSeg.durationSec).coerceIn(0.90, 1.18)
                        } else {
                            1.0
                        }
                        p0 + seg.durationSec * localRate
                    }
                }
                if (p1 > p0) {
                    out += HsAiMappedTimeAnchor(
                        idx = seg.index,
                        cc = cc,
                        p0 = p0,
                        p1 = p1,
                        m0 = seg.startSec,
                        m1 = seg.endSec,
                    )
                }
            }
        }
        out.sortBy { it.p0 }
        exoAnchors = out
    }

    companion object {
        private val genericDirRegex = Regex("""^(?:hls|\d+kb)$""", RegexOption.IGNORE_CASE)

        fun segTailKey(rawUrl: String): String {
            val clean = rawUrl.trim().substringBefore('#').substringBefore('?')
            if (clean.isBlank()) return ""
            val withoutScheme = clean.substringAfter("://", clean)
            val pathPart = if (clean.contains("://")) withoutScheme.substringAfter('/', "") else withoutScheme
            val parts = pathPart.split('/').filter { it.isNotBlank() }
            if (parts.isEmpty()) return clean.lowercase()
            return if (parts.size >= 2 && !genericDirRegex.matches(parts[parts.size - 2])) {
                "${parts[parts.size - 2]}/${parts[parts.size - 1]}".lowercase()
            } else {
                parts.last().lowercase()
            }
        }

        fun parseMediaPlaylistSegments(playlistText: String): List<HsAiPlaylistSegment> {
            if (!playlistText.contains("#EXTINF:")) return emptyList()
            val lines = playlistText.split(Regex("\r?\n"))
            var pendingDur = 4.0
            var elapsed = 0.0
            var cc = 0
            val out = ArrayList<HsAiPlaylistSegment>()
            for (rawLine in lines) {
                val line = rawLine.trim()
                if (line.isEmpty()) continue
                if (line == "#EXT-X-DISCONTINUITY") {
                    cc += 1
                    continue
                }
                if (line.startsWith("#EXTINF:", ignoreCase = true)) {
                    val dur = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                    if (dur != null && dur.isFinite() && dur > 0.0) {
                        pendingDur = dur
                    }
                    continue
                }
                if (line.startsWith("#")) continue
                val start = elapsed
                val end = elapsed + pendingDur
                out += HsAiPlaylistSegment(
                    index = out.size,
                    tailKey = segTailKey(line),
                    startSec = start,
                    endSec = end,
                    durationSec = pendingDur,
                    cc = cc,
                )
                elapsed = end
            }
            return out
        }

        fun parseTsSegmentPtsSpan(bytes: ByteArray, length: Int = bytes.size): HsAiTsPtsSpan? {
            val len = minOf(length, bytes.size)
            if (len < 188) return null
            val tsOff = YanHH3DPlayback.findTsSyncOffset(bytes, minOf(len, 4096))
            if (tsOff < 0 || tsOff + 188 > len) return null

            var vFirst = Double.NaN
            var vLast = Double.NaN
            var aFirst = Double.NaN
            var aLast = Double.NaN
            var off = tsOff
            while (off + 188 <= len) {
                if (bytes[off] != 0x47.toByte()) {
                    off += 188
                    continue
                }
                if ((bytes[off + 1].toInt() and 0x40) == 0) {
                    off += 188
                    continue
                }
                val afc = (bytes[off + 3].toInt() ushr 4) and 0x03
                var p = off + 4
                if (afc == 2 || afc == 0) {
                    off += 188
                    continue
                }
                if (afc == 3) {
                    if (p >= off + 188) {
                        off += 188
                        continue
                    }
                    p += 1 + (bytes[p].toInt() and 0xFF)
                }
                if (p + 14 > off + 188) {
                    off += 188
                    continue
                }
                if (bytes[p] == 0.toByte() &&
                    bytes[p + 1] == 0.toByte() &&
                    bytes[p + 2] == 1.toByte() &&
                    (bytes[p + 7].toInt() and 0x80) != 0
                ) {
                    val sid = bytes[p + 3].toInt() and 0xFF
                    val ticks = (((bytes[p + 9].toLong() and 0x0EL) shl 29) or
                        ((bytes[p + 10].toLong() and 0xFFL) shl 22) or
                        ((bytes[p + 11].toLong() and 0xFEL) shl 14) or
                        ((bytes[p + 12].toLong() and 0xFFL) shl 7) or
                        ((bytes[p + 13].toLong() and 0xFEL) ushr 1))
                    val pts = ticks / 90_000.0
                    if (sid in 0xE0..0xEF) {
                        if (vFirst.isNaN()) vFirst = pts
                        vLast = pts
                    } else if (sid in 0xC0..0xDF) {
                        if (aFirst.isNaN()) aFirst = pts
                        aLast = pts
                    }
                }
                off += 188
            }
            val pts0 = if (!vFirst.isNaN()) vFirst else aFirst
            val ptsEnd = if (!vLast.isNaN()) vLast else aLast
            if (pts0.isNaN()) return null
            val actualDur = if (!ptsEnd.isNaN() && ptsEnd > pts0) {
                ptsEnd - pts0 + (if (!vFirst.isNaN()) 0.04 else 0.023)
            } else {
                null
            }
            return HsAiTsPtsSpan(pts0 = pts0, ptsEnd = ptsEnd, actualDur = actualDur)
        }

        fun parseMp4SegmentTfdtSec(
            bytes: ByteArray,
            length: Int = bytes.size,
            defaultTimescale: Long = 90_000L,
        ): Double? {
            val len = minOf(length, bytes.size)
            if (len < 8) return null
            var timescale = if (defaultTimescale > 0L) defaultTimescale else 90_000L
            var handler = ""
            var tfdtTicks: Long? = null

            fun readU32(off: Int): Long =
                ((bytes[off].toLong() and 0xFFL) shl 24) or
                    ((bytes[off + 1].toLong() and 0xFFL) shl 16) or
                    ((bytes[off + 2].toLong() and 0xFFL) shl 8) or
                    (bytes[off + 3].toLong() and 0xFFL)

            fun readU64(off: Int): Long =
                (readU32(off) shl 32) or readU32(off + 4)

            fun walk(start: Int, end: Int) {
                var off = start
                while (off + 8 <= end) {
                    var size = readU32(off)
                    val type = String(bytes, off + 4, 4, Charsets.US_ASCII)
                    var hdr = 8
                    if (size == 1L) {
                        if (off + 16 > end) break
                        size = readU64(off + 8)
                        hdr = 16
                    } else if (size == 0L) {
                        size = (end - off).toLong()
                    }
                    if (size < hdr || off + size > end) break
                    val boxEnd = (off + size).toInt()
                    when (type) {
                        "moov", "trak", "mdia", "moof", "traf" -> walk(off + hdr, boxEnd)
                        "hdlr" -> if (size >= hdr + 12) {
                            handler = String(bytes, off + hdr + 8, 4, Charsets.US_ASCII)
                        }
                        "mdhd" -> {
                            val ver = bytes[off + hdr].toInt() and 0xFF
                            if (ver == 1 && size >= hdr + 24) {
                                val ts = readU32(off + hdr + 20)
                                if (ts > 0L) timescale = ts
                            } else if (ver == 0 && size >= hdr + 16) {
                                val ts = readU32(off + hdr + 12)
                                if (ts > 0L) timescale = ts
                            }
                        }
                        "tfdt" -> if (handler != "soun" && tfdtTicks == null) {
                            val ver = bytes[off + hdr].toInt() and 0xFF
                            if (ver == 1 && size >= hdr + 12) {
                                tfdtTicks = readU64(off + hdr + 4)
                            } else if (ver == 0 && size >= hdr + 8) {
                                tfdtTicks = readU32(off + hdr + 4)
                            }
                        }
                    }
                    off = boxEnd
                }
            }
            walk(0, len)
            val raw = tfdtTicks ?: return null
            return if (timescale > 0L) raw.toDouble() / timescale.toDouble() else null
        }

        fun mapTimeWithAnchors(
            rawPlayerSec: Double,
            anchors: List<HsAiMappedTimeAnchor>,
            prevCueSecHint: Double? = null,
        ): Double {
            val t = maxOf(0.0, rawPlayerSec)
            if (anchors.isEmpty()) return t

            val hits = anchors.filter { t >= it.p0 - 0.08 && t <= it.p1 + 0.08 }
            if (hits.isNotEmpty()) {
                if (hits.size == 1 || prevCueSecHint == null || !prevCueSecHint.isFinite()) {
                    val hit = hits.first()
                    val pSpan = maxOf(0.1, hit.p1 - hit.p0)
                    val ratio = ((t - hit.p0) / pSpan).coerceIn(0.0, 1.0)
                    return maxOf(0.0, hit.m0 + ratio * (hit.m1 - hit.m0))
                }
                var bestMapped = t
                var bestScore = Double.POSITIVE_INFINITY
                for (hit in hits) {
                    val pSpan = maxOf(0.1, hit.p1 - hit.p0)
                    val ratio = ((t - hit.p0) / pSpan).coerceIn(0.0, 1.0)
                    val mapped = maxOf(0.0, hit.m0 + ratio * (hit.m1 - hit.m0))
                    val dist = abs(mapped - prevCueSecHint)
                    val backwardPenalty = if (mapped < prevCueSecHint - 0.5) 2.0 else 0.0
                    val score = dist + backwardPenalty
                    if (score < bestScore) {
                        bestScore = score
                        bestMapped = mapped
                    }
                }
                return bestMapped
            }

            var aPrev: HsAiMappedTimeAnchor? = null
            var aNext: HsAiMappedTimeAnchor? = null
            var best: HsAiMappedTimeAnchor? = null
            var bestDist = Double.POSITIVE_INFINITY
            for (a in anchors) {
                if (a.p1 < t && (aPrev == null || a.p1 > aPrev.p1)) aPrev = a
                if (a.p0 > t && (aNext == null || a.p0 < aNext.p0)) aNext = a
                val dist = when {
                    t < a.p0 -> a.p0 - t
                    t > a.p1 -> t - a.p1
                    else -> 0.0
                }
                if (dist < bestDist) {
                    bestDist = dist
                    best = a
                }
            }

            if (aPrev != null &&
                aNext != null &&
                (aNext.p0 - aPrev.p1) <= 25.0 &&
                aPrev.cc == aNext.cc
            ) {
                val span = maxOf(0.05, aNext.p0 - aPrev.p1)
                val ratio = ((t - aPrev.p1) / span).coerceIn(0.0, 1.0)
                return maxOf(0.0, aPrev.m1 + ratio * (aNext.m0 - aPrev.m1))
            }

            if (best == null || bestDist > 90.0) return t
            val drift = if (t < best.p0) (best.p0 - best.m0) else (best.p1 - best.m1)
            return maxOf(0.0, t - drift)
        }
    }
}
