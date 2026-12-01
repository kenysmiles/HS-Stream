package com.lagradost.cloudstream3.hs.providers

import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import java.net.URLEncoder

internal object YanHH3DPlayback {
    private const val PROXY_ENDPOINT =
        "https://demo41v2.nasanivietnam.info/NguonPhim/YANHH3D/play.php"
    private const val TS_PACKET_SIZE = 188
    private const val TS_SYNC_BYTE: Byte = 0x47
    private const val MAX_DISGUISED_HEADER_BYTES = 2048

    fun proxyUrl(episodeUrl: String, source: YanHH3DHtmlParser.SourceItem): String =
        "$PROXY_ENDPOINT?url=${episodeUrl.urlEncode()}&sv=${source.serverKey.urlEncode()}"

    fun isProgressiveServer(source: YanHH3DHtmlParser.SourceItem): Boolean =
        source.serverKey.equals("LINK2", ignoreCase = true) ||
            source.name.equals("HD", ignoreCase = true)

    fun shouldRetry(url: String, statusCode: Int): Boolean {
        if (statusCode == 408 || statusCode == 429 || statusCode >= 500) return true
        return url.startsWith(PROXY_ENDPOINT, ignoreCase = true) && statusCode == 404
    }

    /**
     * Finds the byte offset of the MPEG-TS packet stream inside a segment buffer.
     *
     * YANHH3D's `pU` (`stream-plain`) HLS playlists serve unencrypted MPEG-TS segments with a
     * `.png` extension and a ~271-byte fake PNG header (`\x89PNG...IEND` + `0xFF` padding)
     * prepended before the first `0x47` sync byte. Media3's `TsExtractor.sniff()` only scans
     * the first 188 bytes (`0 until TS_PACKET_SIZE`), so stripping the disguised prefix in the
     * OkHttp interceptor lets ExoPlayer stream directly from the CDN without an external proxy.
     */
    fun findTsSyncOffset(bytes: ByteArray, length: Int = bytes.size): Int {
        val limit = minOf(length, bytes.size)
        if (limit < TS_PACKET_SIZE * 2) return -1
        val maxStart = limit - TS_PACKET_SIZE
        for (offset in 0 until maxStart) {
            if (bytes[offset] != TS_SYNC_BYTE) continue
            if (bytes[offset + TS_PACKET_SIZE] != TS_SYNC_BYTE) continue
            if (offset + TS_PACKET_SIZE * 2 < limit &&
                bytes[offset + TS_PACKET_SIZE * 2] != TS_SYNC_BYTE
            ) {
                continue
            }
            return offset
        }
        return -1
    }

    fun normalizeMediaResponse(response: Response): Response {
        if (!response.isSuccessful) return response
        val contentType = response.header("Content-Type")
            ?: response.body.contentType()?.toString()
            ?: ""
        if (contentType.startsWith("video/", ignoreCase = true) ||
            contentType.startsWith("audio/", ignoreCase = true)
        ) {
            return response
        }
        val body = response.body
        val rangeHeader = response.request.header("Range")
        if (!rangeHeader.isNullOrBlank() && !rangeHeader.startsWith("bytes=0-", ignoreCase = true)) {
            return response
        }

        val source = body.source()
        runCatching { source.request(MAX_DISGUISED_HEADER_BYTES.toLong()) }.getOrElse { return response }
        val buffer = source.buffer
        val previewSize = minOf(buffer.size.toInt(), MAX_DISGUISED_HEADER_BYTES)
        if (previewSize <= 0) return response

        val preview = source.peek().readByteArray(previewSize.toLong())

        if (isHlsPlaylist(preview)) {
            val m3u8Type = "application/vnd.apple.mpegurl"
            return response.newBuilder()
                .header("Content-Type", m3u8Type)
                .body(source.asResponseBody(m3u8Type.toMediaTypeOrNull(), body.contentLength()))
                .build()
        }

        val tsOffset = findTsSyncOffset(preview, previewSize)
        if (tsOffset < 0) return response

        if (tsOffset > 0) {
            runCatching { source.skip(tsOffset.toLong()) }.getOrElse { return response }
        }
        val originalLength = body.contentLength()
        val adjustedLength = if (originalLength > tsOffset) originalLength - tsOffset else -1L
        val tsMimeType = "video/mp2t"

        return response.newBuilder()
            .header("Content-Type", tsMimeType)
            .apply {
                if (tsOffset > 0) {
                    removeHeader("Accept-Ranges")
                    if (adjustedLength >= 0L) {
                        header("Content-Length", adjustedLength.toString())
                    } else {
                        removeHeader("Content-Length")
                    }
                }
            }
            .body(source.asResponseBody(tsMimeType.toMediaTypeOrNull(), adjustedLength))
            .build()
    }

    internal fun isHlsPlaylist(bytes: ByteArray): Boolean {
        var index = 0
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            index = 3
        }
        while (index < bytes.size && bytes[index].toInt().toChar().isWhitespace()) {
            index += 1
        }
        val signature = "#EXTM3U"
        if (bytes.size - index < signature.length) return false
        for (i in signature.indices) {
            if (bytes[index + i].toInt().toChar() != signature[i]) return false
        }
        return true
    }

    fun isStandardHlsPlaylist(bytes: ByteArray): Boolean =
        isHlsPlaylist(bytes) && !bytes.toString(Charsets.UTF_8).contains("#ENC-AESGCM", ignoreCase = true)

    private fun String.urlEncode(): String = URLEncoder.encode(this, Charsets.UTF_8.name())
}
