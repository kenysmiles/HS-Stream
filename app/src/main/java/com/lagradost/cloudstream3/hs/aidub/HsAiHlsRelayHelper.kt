package com.lagradost.cloudstream3.hs.aidub

import android.content.Context
import android.webkit.CookieManager
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.hs.HsDeviceProfile
import com.lagradost.cloudstream3.hs.providers.KKPhimHlsSanitizer
import com.lagradost.cloudstream3.hs.providers.YanHH3DPlayback
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Request
import okhttp3.Response
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.coroutines.resume

data class ResolvedSanitizedPlaylist(
    val playlistUrl: String,
    val playlistText: String,
)

data class NormalizedRelayBatch(
    val bytes: ByteArray,
    val segPtsHeader: String = "",
)

data class NormalizedRelayBatchFile(
    val file: File,
    val byteLength: Long,
    val segPtsHeader: String = "",
)

object HsAiHlsRelayHelper {
    private val attrUriRegex = Regex("""URI="([^"]+)"""")

    /**
     * Resolves an HLS master/media playlist, selects the highest suitable variant
     * (capped at <=720p on Q10_LITE to keep relay bandwidth light), strips spliced
     * KKPHIM video ad pods via KKPhimHlsSanitizer, and rewrites all relative segment,
     * MAP, and KEY URIs into absolute URLs so the HF Space parses exact timelines.
     */
    suspend fun resolveSanitizedVariantPlaylist(
        m3u8Url: String,
        referer: String = "",
        headers: Map<String, String> = emptyMap(),
        webViewTextFetcher: (suspend (String) -> String?)? = null,
    ): ResolvedSanitizedPlaylist? = withContext(Dispatchers.IO) {
        val cleanUrl = m3u8Url.trim()
        if (cleanUrl.isBlank()) return@withContext null

        val firstText = fetchTextWithFallback(cleanUrl, referer, headers, webViewTextFetcher)
            ?: return@withContext null
        if (!firstText.trimStart('\uFEFF', ' ', '\t', '\r', '\n').startsWith("#EXTM3U")) {
            return@withContext null
        }

        var variantUrl = cleanUrl
        var variantText = firstText
        if (variantText.contains("#EXT-X-STREAM-INF")) {
            val bestUri = pickBestVariantUri(variantText, variantUrl) ?: return@withContext null
            variantUrl = bestUri
            variantText = fetchTextWithFallback(variantUrl, referer, headers, webViewTextFetcher)
                ?: return@withContext null
        }

        val sanitized = KKPhimHlsSanitizer.sanitizePlaylist(variantText, variantUrl)
        val absolutized = absolutizeMediaPlaylist(sanitized, variantUrl)
        ResolvedSanitizedPlaylist(playlistUrl = variantUrl, playlistText = absolutized)
    }

    internal fun pickBestVariantUri(masterText: String, baseUrl: String): String? {
        val base = baseUrl.toHttpUrlOrNull()
        val lines = masterText.split(Regex("\r?\n")).map { it.trim() }.filter { it.isNotEmpty() }
        data class Variant(val url: String, val height: Int, val bandwidth: Int)
        val variants = mutableListOf<Variant>()
        var pendingHeight = 0
        var pendingBandwidth = 0
        for (line in lines) {
            if (line.startsWith("#EXT-X-STREAM-INF", ignoreCase = true)) {
                pendingBandwidth = Regex("""BANDWIDTH=(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
                pendingHeight = Regex("""RESOLUTION=\d+x(\d+)""").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            } else if (!line.startsWith("#")) {
                val resolved = base?.resolve(line)?.toString() ?: line
                variants += Variant(resolved, pendingHeight, pendingBandwidth)
                pendingHeight = 0
                pendingBandwidth = 0
            }
        }
        if (variants.isEmpty()) return null
        val preferredCap = 720
        val capped = variants.filter { it.height <= 0 || it.height <= preferredCap }
        return if (capped.isNotEmpty()) {
            capped.maxWithOrNull(compareBy<Variant> { it.height }.thenBy { it.bandwidth })?.url
        } else {
            variants.minWithOrNull(compareBy<Variant> { it.height }.thenByDescending { it.bandwidth })?.url
        }
    }

    internal fun absolutizeMediaPlaylist(playlistText: String, playlistUrl: String): String {
        val base = playlistUrl.toHttpUrlOrNull() ?: return playlistText
        val out = StringBuilder(playlistText.length + 256)
        playlistText.split(Regex("\r?\n")).forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            val rewritten = when {
                line.startsWith("#EXT-X-MAP:", ignoreCase = true) ||
                    line.startsWith("#EXT-X-KEY:", ignoreCase = true) -> {
                    attrUriRegex.replace(line) { m ->
                        val abs = base.resolve(m.groupValues[1])?.toString() ?: m.groupValues[1]
                        """URI="$abs""""
                    }
                }
                line.startsWith("#") -> line
                else -> base.resolve(line)?.toString() ?: line
            }
            out.append(rewritten).append('\n')
        }
        return out.toString()
    }

    /**
     * Downloads a relay batch of `.ts` / `.m4s` segments concurrently, strips YANHH3D disguised
     * PNG headers where present (`YanHH3DPlayback.findTsSyncOffset`), optionally decrypts AES-128
     * segments, and merges them into a single buffer ready for `POST /hls-relay`.
     */
    suspend fun fetchAndNormalizeRelayBatch(
        batch: HsAiRelayBatch,
        defaultHeaders: Map<String, String> = emptyMap(),
        webViewBytesFetcher: (suspend (String) -> ByteArray?)? = null,
    ): ByteArray? = fetchAndNormalizeRelayBatchWithPts(
        batch = batch,
        defaultHeaders = defaultHeaders,
        webViewBytesFetcher = webViewBytesFetcher,
        onSegmentPts = null,
    )?.bytes

    /**
     * Streams each segment directly to a temp file on disk so 32-bit `armeabi-v7a` projectors
     * never hold multiple `.ts` segments + a giant contiguous `ByteArray` in JVM heap simultaneously.
     */
    suspend fun fetchAndNormalizeRelayBatchToFile(
        context: Context,
        batch: HsAiRelayBatch,
        defaultHeaders: Map<String, String> = emptyMap(),
        webViewBytesFetcher: (suspend (String) -> ByteArray?)? = null,
        onSegmentPts: ((segIndex: Int, pts0: Double, actualDur: Double?) -> Unit)? = null,
    ): NormalizedRelayBatchFile? = withContext(Dispatchers.IO) {
        if (batch.urls.isEmpty()) return@withContext null

        val headers = LinkedHashMap<String, String>().apply {
            putAll(defaultHeaders)
            if (batch.referer.isNotBlank() && !keys.any { it.equals("Referer", ignoreCase = true) }) {
                put("Referer", batch.referer)
            }
        }

        val tmpFile = File(context.cacheDir, "suri_relay_${System.nanoTime()}.tmp")
        var totalBytes = 0L
        var completedOk = false
        try {
            val initBytes = if (batch.initUrl.isNotBlank()) {
                fetchBytesWithFallback(batch.initUrl, headers, webViewBytesFetcher, byteRange = batch.initByteRange)
            } else {
                null
            }
            val aesKeyBytes = if (batch.keyMethod.equals("AES-128", ignoreCase = true) && batch.keyUri.isNotBlank()) {
                fetchBytesWithFallback(batch.keyUri, headers, webViewBytesFetcher)
            } else {
                null
            }

            val segPtsEntries = ArrayList<String>(batch.urls.size)
            val firstSegIdx = batch.segIndices.firstOrNull() ?: 0
            val lowRes = HsDeviceProfile.isLowResourceDevice(context)

            FileOutputStream(tmpFile).use { fos ->
                if (initBytes != null && initBytes.isNotEmpty()) {
                    fos.write(initBytes)
                    totalBytes += initBytes.size.toLong()
                }
                for (idx in batch.urls.indices) {
                    coroutineContext.ensureActive()
                    val url = batch.urls[idx]
                    var bytes = fetchBytesWithFallback(url, headers, webViewBytesFetcher) ?: return@withContext null
                    if (bytes.isEmpty()) return@withContext null
                    val seqNo = batch.segIndices.getOrNull(idx) ?: (firstSegIdx + idx)
                    if (aesKeyBytes != null && aesKeyBytes.size == 16) {
                        bytes = decryptAes128(bytes, aesKeyBytes, batch.keyIvHex, seqNo) ?: bytes
                    }
                    bytes = stripDisguisedPngHeaderIfNeeded(bytes)
                    val span = HsAiHlsTimeMapper.parseTsSegmentPtsSpan(bytes)
                    val pts0 = span?.pts0 ?: HsAiHlsTimeMapper.parseMp4SegmentTfdtSec(bytes)
                    if (pts0 != null && pts0.isFinite() && pts0 >= 0.0) {
                        val dur = span?.actualDur
                        onSegmentPts?.invoke(seqNo, pts0, dur)
                        val durPart = if (dur != null && dur > 0.05) "%.3f".format(java.util.Locale.US, dur) else ""
                        segPtsEntries += "$seqNo:${"%.3f".format(java.util.Locale.US, pts0)}:$durPart"
                    }
                    fos.write(bytes)
                    totalBytes += bytes.size.toLong()
                    if (lowRes && idx < batch.urls.lastIndex) {
                        fos.flush()
                    }
                }
            }
            if (totalBytes <= 0L) return@withContext null
            completedOk = true
            NormalizedRelayBatchFile(
                file = tmpFile,
                byteLength = totalBytes,
                segPtsHeader = segPtsEntries.joinToString(","),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: OutOfMemoryError) {
            runCatching { System.gc() }
            null
        } catch (_: Throwable) {
            null
        } finally {
            if (!completedOk) {
                runCatching { tmpFile.delete() }
            }
        }
    }

    suspend fun fetchAndNormalizeRelayBatchWithPts(
        batch: HsAiRelayBatch,
        defaultHeaders: Map<String, String> = emptyMap(),
        webViewBytesFetcher: (suspend (String) -> ByteArray?)? = null,
        onSegmentPts: ((segIndex: Int, pts0: Double, actualDur: Double?) -> Unit)? = null,
    ): NormalizedRelayBatch? = withContext(Dispatchers.IO) {
        if (batch.urls.isEmpty()) return@withContext null

        val headers = LinkedHashMap<String, String>().apply {
            putAll(defaultHeaders)
            if (batch.referer.isNotBlank() && !keys.any { it.equals("Referer", ignoreCase = true) }) {
                put("Referer", batch.referer)
            }
        }

        val initBytes = if (batch.initUrl.isNotBlank()) {
            fetchBytesWithFallback(batch.initUrl, headers, webViewBytesFetcher, byteRange = batch.initByteRange)
        } else {
            null
        }

        val aesKeyBytes = if (batch.keyMethod.equals("AES-128", ignoreCase = true) && batch.keyUri.isNotBlank()) {
            fetchBytesWithFallback(batch.keyUri, headers, webViewBytesFetcher)
        } else {
            null
        }

        val parallelism = if (HsDeviceProfile.isLowResourceDevice()) 1 else 2
        val segResults = arrayOfNulls<ByteArray>(batch.urls.size)
        val segPtsEntries = arrayOfNulls<String>(batch.urls.size)
        val firstSegIdx = batch.segIndices.firstOrNull() ?: 0

        for (chunkStart in batch.urls.indices step parallelism) {
            coroutineContext.ensureActive()
            val chunkEnd = minOf(batch.urls.size, chunkStart + parallelism)
            coroutineScope {
                (chunkStart until chunkEnd).map { idx ->
                    async {
                        val url = batch.urls[idx]
                        var bytes = fetchBytesWithFallback(url, headers, webViewBytesFetcher)
                        val seqNo = batch.segIndices.getOrNull(idx) ?: (firstSegIdx + idx)
                        if (bytes != null && aesKeyBytes != null && aesKeyBytes.size == 16) {
                            bytes = decryptAes128(bytes, aesKeyBytes, batch.keyIvHex, seqNo) ?: bytes
                        }
                        if (bytes != null) {
                            bytes = stripDisguisedPngHeaderIfNeeded(bytes)
                            val span = HsAiHlsTimeMapper.parseTsSegmentPtsSpan(bytes)
                            val pts0 = span?.pts0 ?: HsAiHlsTimeMapper.parseMp4SegmentTfdtSec(bytes)
                            if (pts0 != null && pts0.isFinite() && pts0 >= 0.0) {
                                val dur = span?.actualDur
                                onSegmentPts?.invoke(seqNo, pts0, dur)
                                val durPart = if (dur != null && dur > 0.05) "%.3f".format(java.util.Locale.US, dur) else ""
                                segPtsEntries[idx] = "$seqNo:${"%.3f".format(java.util.Locale.US, pts0)}:$durPart"
                            }
                        }
                        segResults[idx] = bytes
                    }
                }.awaitAll()
            }
        }

        val totalBytes = (initBytes?.size ?: 0) + segResults.sumOf { it?.size ?: 0 }
        if (totalBytes <= 0 || segResults.any { it == null || it.isEmpty() }) {
            return@withContext null
        }

        val merged = ByteArray(totalBytes)
        var pos = 0
        if (initBytes != null && initBytes.isNotEmpty()) {
            System.arraycopy(initBytes, 0, merged, pos, initBytes.size)
            pos += initBytes.size
        }
        segResults.forEach { seg ->
            if (seg != null && seg.isNotEmpty()) {
                System.arraycopy(seg, 0, merged, pos, seg.size)
                pos += seg.size
            }
        }
        NormalizedRelayBatch(
            bytes = merged,
            segPtsHeader = segPtsEntries.filterNotNull().joinToString(","),
        )
    }

    internal fun stripDisguisedPngHeaderIfNeeded(bytes: ByteArray): ByteArray {
        val tsOffset = YanHH3DPlayback.findTsSyncOffset(bytes, minOf(bytes.size, 2048))
        return if (tsOffset > 0 && tsOffset < bytes.size) {
            bytes.copyOfRange(tsOffset, bytes.size)
        } else {
            bytes
        }
    }

    private fun decryptAes128(cipherBytes: ByteArray, key: ByteArray, ivHex: String, seqNo: Int): ByteArray? =
        runCatching {
            val iv = if (ivHex.isNotBlank()) {
                val cleanHex = ivHex.removePrefix("0x").removePrefix("0X").padStart(32, '0')
                ByteArray(16) { idx -> cleanHex.substring(idx * 2, idx * 2 + 2).toInt(16).toByte() }
            } else {
                ByteArray(16).apply {
                    val v = seqNo.toLong()
                    for (b in 0 until 8) {
                        this[15 - b] = ((v ushr (b * 8)) and 0xFF).toByte()
                    }
                }
            }
            val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            cipher.doFinal(cipherBytes)
        }.getOrNull()

    private suspend fun fetchTextWithFallback(
        url: String,
        referer: String,
        headers: Map<String, String>,
        webViewTextFetcher: (suspend (String) -> String?)?,
    ): String? {
        val mergedHeaders = LinkedHashMap<String, String>().apply {
            putAll(headers)
            if (referer.isNotBlank() && !keys.any { it.equals("Referer", ignoreCase = true) }) {
                put("Referer", referer)
            }
            putCookieIfAvailable(url)
        }
        val okBytes = fetchViaOkHttp(url, mergedHeaders)
        if (okBytes != null && okBytes.isNotEmpty()) {
            return okBytes.toString(Charsets.UTF_8)
        }
        return webViewTextFetcher?.invoke(url)
    }

    private suspend fun fetchBytesWithFallback(
        url: String,
        headers: Map<String, String>,
        webViewBytesFetcher: (suspend (String) -> ByteArray?)?,
        byteRange: String = "",
    ): ByteArray? {
        val mergedHeaders = LinkedHashMap<String, String>(headers).apply {
            putCookieIfAvailable(url)
            if (byteRange.isNotBlank()) {
                put("Range", if (byteRange.startsWith("bytes=", true)) byteRange else "bytes=$byteRange")
            }
        }
        val okBytes = fetchViaOkHttp(url, mergedHeaders)
        if (okBytes != null && okBytes.isNotEmpty()) return okBytes
        return webViewBytesFetcher?.invoke(url)
    }

    private fun MutableMap<String, String>.putCookieIfAvailable(url: String) {
        if (keys.any { it.equals("Cookie", ignoreCase = true) }) return
        val cookie = runCatching { CookieManager.getInstance()?.getCookie(url) }.getOrNull()
        if (!cookie.isNullOrBlank()) {
            put("Cookie", cookie)
        }
    }

    private suspend fun fetchViaOkHttp(url: String, headers: Map<String, String>): ByteArray? =
        try {
            val reqBuilder = Request.Builder().url(url).get()
            if (!headers.keys.any { it.equals("User-Agent", ignoreCase = true) }) {
                reqBuilder.header("User-Agent", USER_AGENT)
            }
            headers.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank()) reqBuilder.header(k, v)
            }
            val call = app.baseClient.newCall(reqBuilder.build())
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation {
                    runCatching { call.cancel() }
                }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (cont.isActive) cont.resume(null)
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use { resp ->
                            val bytes = if (!resp.isSuccessful) null else runCatching { resp.body.bytes() }.getOrNull()
                            if (cont.isActive) cont.resume(bytes)
                        }
                    }
                })
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }

    /**
     * Fetches an initial slice of a progressive media URL for client-side audio relay
     * when the remote HF Space cannot access a CDN stream directly.
     */
    suspend fun fetchMediaSlice(
        mediaUrl: String,
        referer: String = "",
        startByte: Long = 0L,
        endByte: Long = 420_000L,
    ): ByteArray? = withContext(Dispatchers.IO) {
        val cappedEnd = if (HsDeviceProfile.isLowResourceDevice()) {
            minOf(endByte, startByte + 750_000L)
        } else {
            endByte
        }
        val headers = LinkedHashMap<String, String>().apply {
            if (referer.isNotBlank()) put("Referer", referer)
            put("Range", "bytes=$startByte-$cappedEnd")
            putCookieIfAvailable(mediaUrl)
        }
        try {
            fetchViaOkHttp(mediaUrl, headers)
        } catch (_: OutOfMemoryError) {
            runCatching { System.gc() }
            null
        }
    }
}

