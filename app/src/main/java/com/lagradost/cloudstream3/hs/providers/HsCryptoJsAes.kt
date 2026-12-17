package com.lagradost.cloudstream3.hs.providers

import okio.ByteString.Companion.decodeBase64
import org.json.JSONObject
import java.net.URLDecoder
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Pure JVM & Android API-24 compatible crypto/obfuscation helpers for ported CS3 providers:
 * - CryptoJS PBKDF2-HMAC-SHA512 (999 iterations, 256-bit key) + AES-256-CBC decryption
 * - Dean Edwards `eval(function(p,a,c,k,e,d){...})` unpacker
 * - PhimLongTieng `play2.php?hash=...`, `helvid`, `vevocloud`, `loadvid`, `ssplay` extractors
 * - VsMov `signedMasterUrl` / `baseUrl + videoHash` master HLS extraction
 */
internal object HsCryptoJsAes {
    internal data class PltExtractedStream(
        val url: String,
        val referer: String,
        val isM3u8: Boolean,
        val fallbackEmbed: String? = null,
    )

    private const val PBKDF2_ITERATIONS = 999
    private const val AES_KEY_BYTES = 32
    private const val PACKER_ALPHABET =
        "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"

    private val packerRegex = Regex(
        """\}\(\s*(['"])((?:\\.|(?!\1).)*)\1\s*,\s*(\d+)\s*,\s*(\d+)\s*,\s*(['"])((?:\\.|(?!\5).)*)\5\.split\(\s*['"]\|['"]\s*\)""",
        setOf(RegexOption.DOT_MATCHES_ALL),
    )
    private val wordRegex = Regex("""\b[0-9a-zA-Z]+\b""")
    private val play2HashRegex = Regex("""play2\.php\?hash=([^&'"\s]+)""", RegexOption.IGNORE_CASE)
    private val m3u8UrlRegex = Regex("""https?://[^\s"'<>\\]+\.m3u8[^\s"'<>\\]*""", RegexOption.IGNORE_CASE)
    private val iframePlayerRegex = Regex(
        """<iframe[^>]+id=["']ssPlayer["'][^>]+src=["']([^"']+)["']|<iframe[^>]+src=["']([^"']+)["'][^>]+id=["']ssPlayer["']""",
        RegexOption.IGNORE_CASE,
    )
    private val scriptRegex = Regex("""<script\b[^>]*>(.*?)</script>""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))

    fun decodeBase64Bytes(raw: String): ByteArray? {
        val clean = raw.trim().replace('-', '+').replace('_', '/')
        if (clean.isEmpty()) return null
        val rem = clean.length % 4
        val padded = if (rem == 0) clean else clean + "=".repeat(4 - rem)
        return padded.decodeBase64()?.toByteArray()
    }

    fun decodeHexBytes(hex: String): ByteArray? {
        val clean = hex.trim()
        if (clean.isEmpty() || clean.length % 2 != 0) return null
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            val hi = Character.digit(clean[i * 2], 16)
            val lo = Character.digit(clean[i * 2 + 1], 16)
            if (hi < 0 || lo < 0) return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    /**
     * PBKDF2-HMAC-SHA512 implemented directly via `Mac.getInstance("HmacSHA512")` so it
     * runs identically on Android API 24 (`Q10_LITE`) and JVM unit tests.
     */
    fun pbkdf2HmacSha512(
        password: ByteArray,
        salt: ByteArray,
        iterations: Int = PBKDF2_ITERATIONS,
        keyLengthBytes: Int = AES_KEY_BYTES,
    ): ByteArray {
        val mac = Mac.getInstance("HmacSHA512")
        mac.init(SecretKeySpec(password, "HmacSHA512"))
        val hashLen = mac.macLength
        val blockCount = (keyLengthBytes + hashLen - 1) / hashLen
        val derived = ByteArray(blockCount * hashLen)

        for (block in 1..blockCount) {
            val input = ByteArray(salt.size + 4)
            System.arraycopy(salt, 0, input, 0, salt.size)
            input[salt.size] = ((block ushr 24) and 0xff).toByte()
            input[salt.size + 1] = ((block ushr 16) and 0xff).toByte()
            input[salt.size + 2] = ((block ushr 8) and 0xff).toByte()
            input[salt.size + 3] = (block and 0xff).toByte()

            var u = mac.doFinal(input)
            val t = u.copyOf()
            for (iter in 2..iterations) {
                u = mac.doFinal(u)
                for (j in t.indices) {
                    t[j] = (t[j].toInt() xor u[j].toInt()).toByte()
                }
            }
            System.arraycopy(t, 0, derived, (block - 1) * hashLen, hashLen)
        }

        return derived.copyOf(keyLengthBytes)
    }

    fun decryptCryptoJsAes(passphrase: String, encryptedJson: String): String? = runCatching {
        val json = JSONObject(encryptedJson.trim())
        val cipherB64 = json.optString("ciphertext").trim()
        val saltHex = json.optString("salt").trim()
        val ivHex = json.optString("iv").trim()
        if (cipherB64.isEmpty() || saltHex.isEmpty() || ivHex.length != 32) return@runCatching null

        val cipherBytes = decodeBase64Bytes(cipherB64)?.takeIf { it.isNotEmpty() } ?: return@runCatching null
        val salt = decodeHexBytes(saltHex) ?: return@runCatching null
        val iv = decodeHexBytes(ivHex)?.takeIf { it.size == 16 } ?: return@runCatching null

        val key = pbkdf2HmacSha512(
            password = passphrase.toByteArray(Charsets.UTF_8),
            salt = salt,
            iterations = PBKDF2_ITERATIONS,
            keyLengthBytes = AES_KEY_BYTES,
        )
        val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        val plain = String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
        plain.takeIf { it.isNotEmpty() }
    }.getOrNull()

    fun unpackDeanEdwards(script: String): String? {
        val match = packerRegex.find(script) ?: return null
        val payload = unescapePackerPayload(match.groupValues[2])
        val radix = (match.groupValues[3].toIntOrNull() ?: 36).coerceIn(2, 62)
        val dict = match.groupValues[6].split('|')
        return wordRegex.replace(payload) { tokMatch ->
            val token = tokMatch.value
            val idx = decodeRadixToken(token, radix)
            if (idx != null && idx in dict.indices && dict[idx].isNotEmpty()) {
                dict[idx]
            } else {
                token
            }
        }
    }

    private fun unescapePackerPayload(raw: String): String {
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val ch = raw[i]
            if (ch == '\\' && i + 1 < raw.length) {
                val next = raw[i + 1]
                when (next) {
                    '\\' -> sb.append('\\')
                    '\'' -> sb.append('\'')
                    '"' -> sb.append('"')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    else -> sb.append(next)
                }
                i += 2
            } else {
                sb.append(ch)
                i += 1
            }
        }
        return sb.toString()
    }

    private fun decodeRadixToken(token: String, base: Int): Int? {
        if (token.isEmpty() || base !in 2..62) return null
        var value = 0
        for (ch in token) {
            val digit = PACKER_ALPHABET.indexOf(ch)
            if (digit < 0 || digit >= base) return null
            value = value * base + digit
        }
        return value
    }

    fun decodePltPlay2Hash(url: String): String? {
        val match = play2HashRegex.find(url) ?: return null
        val rawHash = runCatching { URLDecoder.decode(match.groupValues[1].trim(), "UTF-8") }
            .getOrDefault(match.groupValues[1].trim())
        val bytes = decodeBase64Bytes(rawHash) ?: return null
        val decoded = String(bytes, Charsets.UTF_8).trim()
        return decoded.takeIf { it.startsWith("http://", true) || it.startsWith("https://", true) }
    }

    fun extractVsMovMasterUrl(
        html: String,
        embedOrigin: String,
        fallbackHash: String = "",
    ): String? {
        val signedEnabled = Regex("""enableSignedUrl\s*:\s*(true|false)""", RegexOption.IGNORE_CASE)
            .find(html)?.groupValues?.getOrNull(1).equals("true", ignoreCase = true)
        val signedMaster = Regex("""signedMasterUrl\s*:\s*"([^"]*)"""")
            .find(html)?.groupValues?.getOrNull(1)?.trim().orEmpty()
        if (signedEnabled && signedMaster.isNotEmpty()) {
            return if (signedMaster.startsWith("http", ignoreCase = true)) {
                signedMaster
            } else {
                "${embedOrigin.trimEnd('/')}/${signedMaster.trimStart('/')}"
            }
        }

        val baseUrl = Regex("""const\s+baseUrl\s*=\s*"([^"]*)"""")
            .find(html)?.groupValues?.getOrNull(1)?.trim()?.trimEnd('/').orEmpty()
        if (baseUrl.isEmpty()) return null

        val videoHash = Regex("""const\s+videoHash\s*=\s*"([^"]*)"""")
            .find(html)?.groupValues?.getOrNull(1)?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: fallbackHash.trim()
        return if (videoHash.isNotEmpty()) "$baseUrl/stream/$videoHash/master.m3u8" else null
    }

    fun extractPltEmbedStream(embedUrl: String, html: String): PltExtractedStream? {
        val cleanEmbed = embedUrl.trim()
        if (cleanEmbed.isEmpty()) return null
        val embedOrigin = originOf(cleanEmbed) ?: "https://www.baprangtv.com"
        val lowerUrl = cleanEmbed.lowercase()
        if ("abyss." in lowerUrl || "hydrax." in lowerUrl) {
            return PltExtractedStream(
                url = cleanEmbed,
                referer = "https://www.baprangtv.com/",
                isM3u8 = false,
            )
        }

        val normalized = html.replace("\\/", "/")
        if ("play2.php?hash=" in cleanEmbed || "play2.php?hash=" in normalized) {
            val fromPlay2 = decodePltPlay2Hash(cleanEmbed) ?: decodePltPlay2Hash(normalized)
            if (fromPlay2 != null) {
                return PltExtractedStream(fromPlay2, "$embedOrigin/", isM3u8 = true)
            }
        }

        if ("https://helvid" in lowerUrl) {
            Regex("""file\s*:\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
                .find(normalized)?.groupValues?.getOrNull(1)
                ?.let { absolutize(it, embedOrigin) }
                ?.let { return PltExtractedStream(it, "$embedOrigin/", isM3u8 = true) }
        }

        if ("vevocloud.com" in lowerUrl) {
            Regex("""const\s+videoUrl\s*=\s*new\s+URL\(\s*['"]([^'"]+)['"]\s*\)""", RegexOption.IGNORE_CASE)
                .find(normalized)?.groupValues?.getOrNull(1)
                ?.let { absolutize(it, "https://vevocloud.com") }
                ?.let { return PltExtractedStream(it, "https://vevocloud.com/", isM3u8 = true) }
        }

        if ("cdn.loadvid.com" in lowerUrl) {
            Regex("""videoUrl\s*=\s*['"]([^'"]+)['"]""", RegexOption.IGNORE_CASE)
                .find(normalized)?.groupValues?.getOrNull(1)
                ?.let { absolutize(it, "https://cdn.loadvid.com") }
                ?.let { return PltExtractedStream(it, "https://cdn.loadvid.com/", isM3u8 = true) }
        }

        if ("ssplay.net" in lowerUrl) {
            val iframeMatch = iframePlayerRegex.find(normalized)
            val fallbackEmbed = (iframeMatch?.groupValues?.getOrNull(1)?.takeIf(String::isNotBlank)
                ?: iframeMatch?.groupValues?.getOrNull(2)?.takeIf(String::isNotBlank))
                ?.trim()
                ?.takeIf { "short.ink" in it.lowercase() }

            for (scriptMatch in scriptRegex.findAll(html)) {
                val scriptBody = scriptMatch.groupValues[1]
                if ("function(p,a,c,k,e,d)" !in scriptBody) continue
                val unpacked = unpackDeanEdwards(scriptBody) ?: continue
                val unpackedNorm = unpacked.replace("\\/", "/").replace("\\\"", "\"")
                val fileMatch = Regex("""\[\{\s*"?file"?\s*:\s*"([^"]+)"""", RegexOption.IGNORE_CASE)
                    .find(unpackedNorm)
                    ?: Regex(""""file"\s*:\s*"([^"]+\.m3u8[^"]*)"""", RegexOption.IGNORE_CASE)
                        .find(unpackedNorm)
                val extracted = fileMatch?.groupValues?.getOrNull(1)?.let { absolutize(it, "https://ssplay.net") }
                if (extracted != null) {
                    return PltExtractedStream(
                        url = extracted,
                        referer = "https://ssplay.net/",
                        isM3u8 = true,
                        fallbackEmbed = fallbackEmbed,
                    )
                }
            }

            if (fallbackEmbed != null) {
                return PltExtractedStream(
                    url = fallbackEmbed,
                    referer = "https://ssplay.net/",
                    isM3u8 = false,
                )
            }
        }

        m3u8UrlRegex.find(normalized)?.value?.trim()?.takeIf { it.isNotEmpty() }?.let { cand ->
            return PltExtractedStream(cand, "$embedOrigin/", isM3u8 = true)
        }

        return null
    }

    internal fun absolutize(raw: String, origin: String): String? {
        val clean = raw.trim()
        if (clean.isEmpty()) return null
        if (clean.startsWith("//")) return "https:$clean"
        if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) return clean
        return "${origin.trimEnd('/')}/${clean.trimStart('/')}"
    }

    internal fun originOf(url: String): String? = runCatching {
        val u = java.net.URI(url.trim())
        val scheme = u.scheme?.lowercase() ?: return@runCatching null
        val host = u.host?.lowercase() ?: return@runCatching null
        if (u.port > 0) "$scheme://$host:${u.port}" else "$scheme://$host"
    }.getOrNull()
}
