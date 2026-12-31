package com.lagradost.cloudstream3.hs.aidub

import android.content.Context
import com.lagradost.cloudstream3.USER_AGENT
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.hs.HsDeviceProfile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

data class HsAiClientPredubCreated(
    val jobId: String,
    val status: String,
    val relayToken: String,
)

data class HsAiPredubRelayPoll(
    val status: String,
    val percent: Int,
    val readyUntil: Double,
    val duration: Double,
    val hlsRelay: HsAiHlsRelayInstruction?,
)

object HsAiDubApiClient {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val binaryMediaType = "application/octet-stream".toMediaType()
    private const val MAX_AUDIO_CACHE_BYTES_STANDARD = 250L * 1024L * 1024L
    private const val MAX_AUDIO_CACHE_BYTES_Q10 = 64L * 1024L * 1024L
    private const val STALE_TMP_FILE_AGE_MS = 10L * 60L * 1000L
    private const val CACHE_PROTECT_RECENT_MS = 15L * 60L * 1000L

    private val apiClient by lazy {
        val lowRes = HsDeviceProfile.isLowResourceDevice()
        app.baseClient.newBuilder()
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = if (lowRes) 8 else 24
                maxRequestsPerHost = if (lowRes) 4 else 12
            })
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private val relayUploadClient by lazy {
        val lowRes = HsDeviceProfile.isLowResourceDevice()
        app.baseClient.newBuilder()
            .dispatcher(okhttp3.Dispatcher().apply {
                maxRequests = if (lowRes) 4 else 8
                maxRequestsPerHost = if (lowRes) 2 else 4
            })
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .writeTimeout(90, TimeUnit.SECONDS)
            .build()
    }

    suspend fun getConfig(serverUrl: String): HsAiHubConfig? = withContext(Dispatchers.IO) {
        val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
        val text = executeText("GET", "$base/api/config") ?: return@withContext null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
        val rawVoices = json.optJSONArray("voices") ?: JSONArray()
        val parsedVoices = buildList {
            for (i in 0 until rawVoices.length()) {
                val item = rawVoices.optJSONObject(i) ?: continue
                val id = item.optString("id").trim()
                if (id.isEmpty() || id.equals("auto_multi", ignoreCase = true)) continue
                val cleanLabel = HsAiTextSanitizer.stripEmojis(item.optString("label")).ifBlank { id }
                val cleanDesc = HsAiTextSanitizer.stripEmojis(item.optString("description"))
                add(
                    HsAiVoiceOption(
                        id = id,
                        label = cleanLabel,
                        description = cleanDesc,
                        gender = item.optString("gender"),
                        isBuiltin = item.optBoolean("isBuiltin", false),
                        provider = item.optString("provider"),
                        isStarred = item.optBoolean("isStarred", false),
                        isDefault = item.optBoolean("isDefault", false),
                    )
                )
            }
        }
        val defaultsObj = json.optJSONObject("defaults")
        val multiObj = json.optJSONObject("multiVoice")
        val bufferObj = json.optJSONObject("buffer")
        val defaultVoice = HsAiDefaultVoices.sanitizeVoiceId(defaultsObj?.optString("selectedVoice"))
        val multiMale = multiObj?.optString("maleVoice").orEmpty().ifBlank { defaultsObj?.optString("multiMaleVoice").orEmpty() }.trim()
        val multiFemale = multiObj?.optString("femaleVoice").orEmpty().ifBlank { defaultsObj?.optString("multiFemaleVoice").orEmpty() }.trim()
        val resolvedVoices = parsedVoices.ifEmpty { HsAiDefaultVoices.builtinList }
        HsAiHubConfig(
            voices = resolvedVoices,
            defaultVoiceId = defaultVoice,
            multiMaleVoice = multiMale,
            multiFemaleVoice = multiFemale,
            bufferTargetSeconds = bufferObj?.optDouble("targetSeconds", 120.0)?.coerceIn(15.0, 900.0) ?: 120.0,
            bufferResumeSeconds = bufferObj?.optDouble("resumeSeconds", 12.0)?.coerceIn(1.0, 120.0) ?: 12.0,
        )
    }

    suspend fun createSession(serverUrl: String, payload: JSONObject): HsAiSessionCreated? =
        withContext(Dispatchers.IO) {
            val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
            val text = executeText("POST", "$base/api/watch/sessions", bodyJson = payload.toString())
                ?: return@withContext null
            val json = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
            val sessionId = json.optString("sessionId")
            val token = json.optString("token")
            if (sessionId.isBlank() || token.isBlank()) return@withContext null
            HsAiSessionCreated(
                sessionId = sessionId,
                token = token,
                bvid = json.optString("bvid"),
                cid = json.optString("cid"),
                platform = json.optString("platform"),
                durationSec = json.optDouble("duration", 0.0),
                hlsRelay = parseHlsRelay(json.optJSONObject("hlsRelay")),
                audioRelay = parseAudioRelay(json.optJSONObject("audioRelay")),
            )
        }

    suspend fun getSegments(
        serverUrl: String,
        sessionId: String,
        token: String,
        fromSec: Double,
        voiceId: String,
        maleVoice: String = "",
        femaleVoice: String = "",
        emotionMode: String = HsAiEmotionMode.OFF.wireValue,
        targetSeconds: Double,
        includeAudio: Boolean,
        priority: Int,
        ocrRegionJson: String? = null,
        rescanOcr: Boolean = false,
        sinceRev: Long = 0L,
        knownUntil: Double = 0.0,
        revEpoch: String = "",
    ): HsAiSegmentsResponse? = withContext(Dispatchers.IO) {
        val safeVoice = HsAiDefaultVoices.sanitizeVoiceId(voiceId)
        val safeEmotionMode = HsAiEmotionMode.fromWire(emotionMode).wireValue
        val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
        val url = buildString {
            append(base)
            append("/api/watch/sessions/").append(sessionId.urlEncode()).append("/segments")
            append("?from=").append(fromSec)
            append("&fromTime=").append(fromSec)
            append("&voice=").append(safeVoice.urlEncode())
            if (maleVoice.isNotBlank()) {
                append("&maleVoice=").append(maleVoice.trim().urlEncode())
            }
            if (femaleVoice.isNotBlank()) {
                append("&femaleVoice=").append(femaleVoice.trim().urlEncode())
            }
            append("&emotionMode=").append(safeEmotionMode.urlEncode())
            append("&targetSeconds=").append(targetSeconds)
            append("&includeAudio=").append(includeAudio)
            append("&priority=").append(priority)
            append("&progressive=true")
            if (!ocrRegionJson.isNullOrBlank()) {
                append("&ocrRegion=").append(ocrRegionJson.urlEncode())
            }
            if (rescanOcr) {
                append("&rescanOcr=1")
            }
            if (sinceRev > 0L && knownUntil > 0.0 && revEpoch.isNotBlank()) {
                append("&sinceRev=").append(sinceRev)
                append("&knownUntil=").append(knownUntil)
                append("&revEpoch=").append(revEpoch.urlEncode())
            }
        }
        val (statusCode, text) = executeTextWithStatus("GET", url, sessionToken = token) ?: return@withContext null
        if (statusCode == 404) {
            val errCode = runCatching { JSONObject(text.orEmpty()).optString("code") }.getOrDefault("")
            if (!errCode.equals("NO_SOURCE", ignoreCase = true)) {
                return@withContext HsAiSegmentsResponse.expired()
            }
            return@withContext null
        }
        if (statusCode !in 200..299 || text.isNullOrBlank()) return@withContext null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
        val rawSubs = json.optJSONArray("subtitles") ?: JSONArray()
        val subs = ArrayList<HsAiSubtitleCue>(rawSubs.length())
        for (i in 0 until rawSubs.length()) {
            val obj = rawSubs.optJSONObject(i) ?: continue
            val textVi = obj.optString("textVi").ifBlank { obj.optString("text") }.trim()
            if (textVi.isEmpty()) continue
            val rawDur = obj.optDouble("audioDurationSec", 0.0)
            val safeDur = if (rawDur.isFinite() && rawDur > 0.0) rawDur else 0.0
            val rawRate = obj.optDouble("recommendedRate", 1.0)
            val safeRate = if (rawRate.isFinite() && rawRate >= 0.5) rawRate.toFloat() else 1.0f
            subs += HsAiSubtitleCue(
                index = obj.optInt("index", i + 1),
                startSec = obj.optDouble("start", 0.0),
                endSec = obj.optDouble("end", 0.0),
                textVi = textVi,
                textOrig = obj.optString("textOrig"),
                speakerGender = obj.optString("speakerGender", "male"),
                emotion = obj.optString("emotion", "neutral"),
                voiceId = obj.optString("voiceId", safeVoice),
                audioReady = obj.optBoolean("audioReady", false),
                audioUrl = obj.optString("audioUrl").takeIf { it.isNotBlank() && it != "null" },
                silentCue = obj.optBoolean("silentCue", false),
                cueId = obj.optString("cueId").takeIf { it.isNotBlank() && it != "null" }?.trim().orEmpty(),
                audioDurationSec = safeDur,
                recommendedRate = safeRate,
                hardsubOcr = obj.optBoolean("hardsubOcr", false),
                inlineAudioBase64 = obj.optString("inlineAudioBase64").takeIf { it.isNotBlank() && it != "null" },
                inlineAudioMime = obj.optString("inlineAudioMime").takeIf { it.isNotBlank() && it != "null" },
            )
        }
        val rawAnchors = json.optJSONArray("hlsSyncAnchors")
        val syncAnchors = if (rawAnchors != null && rawAnchors.length() > 0) {
            buildList(rawAnchors.length()) {
                for (i in 0 until rawAnchors.length()) {
                    val obj = rawAnchors.optJSONObject(i) ?: continue
                    val idx = obj.optInt("idx", -1)
                    val pts0 = obj.optDouble("pts0", Double.NaN)
                    if (idx < 0 || !pts0.isFinite() || pts0 < 0.0) continue
                    val dur = if (obj.has("dur") && !obj.isNull("dur")) obj.optDouble("dur", Double.NaN) else Double.NaN
                    add(
                        HsAiHlsSyncAnchor(
                            idx = idx,
                            cc = obj.optInt("cc", 0),
                            m0 = obj.optDouble("m0", 0.0),
                            m1 = obj.optDouble("m1", 0.0),
                            pts0 = pts0,
                            dur = dur.takeIf { it.isFinite() && it > 0.05 },
                        )
                    )
                }
            }
        } else {
            emptyList()
        }
        HsAiSegmentsResponse(
            bvid = json.optString("bvid"),
            cid = json.optString("cid"),
            preparing = json.optBoolean("preparing", false),
            complete = json.optBoolean("complete", false),
            asrComplete = json.optBoolean("asrComplete", true),
            durationSec = json.optDouble("duration", 0.0),
            subtitleUntil = json.optDouble("subtitleUntil", 0.0),
            audioUntil = json.optDouble("audioUntil", 0.0),
            readyUntil = json.optDouble("readyUntil", 0.0),
            recommendedTargetSeconds = json.optDouble("recommendedTargetSeconds", targetSeconds),
            retryAfterMs = json.optLong("retryAfterMs", 750L).coerceIn(300L, 4000L),
            stage = json.optString("stage"),
            progress = json.optInt("progress", 0),
            stageText = HsAiTextSanitizer.stripEmojis(json.optString("stageText")),
            preparationError = HsAiTextSanitizer.stripEmojis(json.optString("preparationError")),
            preparationErrorCode = json.optString("preparationErrorCode"),
            hlsRelay = parseHlsRelay(json.optJSONObject("hlsRelay")),
            audioRelay = parseAudioRelay(json.optJSONObject("audioRelay")),
            hlsSyncAnchors = syncAnchors,
            subtitles = subs,
            deferred = json.optBoolean("deferred", false),
            stage1Ready = json.optBoolean("stage1Ready", false),
            rev = json.optLong("rev", 0L),
            revEpoch = json.optString("revEpoch", ""),
            windowEnd = json.optDouble("windowEnd", 0.0),
            delta = json.optBoolean("delta", false),
        )
    }

    suspend fun submitHlsPlaylist(
        serverUrl: String,
        sessionId: String,
        token: String,
        playlistUrl: String,
        playlistText: String,
    ): HsAiHlsRelayInstruction? = withContext(Dispatchers.IO) {
        val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
        val body = JSONObject()
            .put("playlistUrl", playlistUrl)
            .put("playlistText", playlistText)
            .toString()
        val text = executeText(
            "POST",
            "$base/api/watch/sessions/${sessionId.urlEncode()}/hls-playlist",
            sessionToken = token,
            bodyJson = body,
        ) ?: return@withContext null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
        parseHlsRelay(json.optJSONObject("hlsRelay"))
    }

    suspend fun uploadHlsBatchFile(
        serverUrl: String,
        sessionId: String,
        token: String,
        batchKey: String,
        file: File,
        segPtsHeader: String = "",
    ): HsAiHlsRelayInstruction? = withContext(Dispatchers.IO) {
        if (!file.isFile || file.length() <= 0L) return@withContext null
        val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
        val url = "$base/api/watch/sessions/${sessionId.urlEncode()}/hls-relay?batchKey=${batchKey.urlEncode()}"
        val extraHeaders = if (segPtsHeader.isNotBlank()) mapOf("X-Suri-Seg-Pts" to segPtsHeader) else emptyMap()
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .post(file.asRequestBody(binaryMediaType))
        if (token.isNotBlank()) {
            builder.header("X-Session-Token", token)
        }
        extraHeaders.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) builder.header(k, v)
        }
        val text = try {
            executeCancellableCall(relayUploadClient.newCall(builder.build())) { resp ->
                if (!resp.isSuccessful) null else resp.body.string()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } ?: return@withContext null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
        parseHlsRelay(json.optJSONObject("hlsRelay"))
    }

    suspend fun uploadHlsBatch(
        serverUrl: String,
        sessionId: String,
        token: String,
        batchKey: String,
        buffer: ByteArray,
        segPtsHeader: String = "",
    ): HsAiHlsRelayInstruction? = withContext(Dispatchers.IO) {
        val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
        val url = "$base/api/watch/sessions/${sessionId.urlEncode()}/hls-relay?batchKey=${batchKey.urlEncode()}"
        val extraHeaders = if (segPtsHeader.isNotBlank()) mapOf("X-Suri-Seg-Pts" to segPtsHeader) else emptyMap()
        val text = executeBinaryPost(url, token, buffer, extraHeaders) ?: return@withContext null
        val json = runCatching { JSONObject(text) }.getOrNull() ?: return@withContext null
        parseHlsRelay(json.optJSONObject("hlsRelay"))
    }

    suspend fun uploadAudioRelay(
        serverUrl: String,
        sessionId: String,
        token: String,
        stage: String,
        mimeType: String,
        totalBytes: Long,
        offsetSec: Double,
        buffer: ByteArray,
    ): Boolean = withContext(Dispatchers.IO) {
        val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
        val url = buildString {
            append(base).append("/api/watch/sessions/").append(sessionId.urlEncode()).append("/audio-relay")
            append("?stage=").append(stage.urlEncode())
            append("&mimeType=").append(mimeType.urlEncode())
            if (totalBytes > 0L) append("&totalBytes=").append(totalBytes)
            append("&offsetSec=").append(offsetSec)
        }
        executeBinaryPost(url, token, buffer) != null
    }

    suspend fun submitFrameOcr(
        serverUrl: String,
        sessionId: String,
        token: String,
        framesJson: JSONArray,
    ): Boolean = withContext(Dispatchers.IO) {
        val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
        val body = JSONObject().put("frames", framesJson).toString()
        executeText(
            "POST",
            "$base/api/watch/sessions/${sessionId.urlEncode()}/frame-ocr",
            sessionToken = token,
            bodyJson = body,
        ) != null
    }

    suspend fun sendHeartbeat(serverUrl: String, sessionId: String, token: String) {
        withContext(Dispatchers.IO) {
            val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
            executeText(
                "POST",
                "$base/api/watch/sessions/${sessionId.urlEncode()}/heartbeat",
                sessionToken = token,
                bodyJson = "{}",
            )
        }
    }

    suspend fun cancelSession(serverUrl: String, sessionId: String, token: String) {
        withContext(Dispatchers.IO) {
            val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
            executeText(
                "POST",
                "$base/api/watch/sessions/${sessionId.urlEncode()}/asr/cancel",
                sessionToken = token,
                bodyJson = "{}",
            )
        }
    }

    suspend fun saveInlineAudioToCache(
        context: Context,
        serverUrl: String,
        rawAudioUrl: String,
        base64Audio: String,
    ): File? = withContext(Dispatchers.IO) {
        if (rawAudioUrl.isBlank() || base64Audio.isBlank()) return@withContext null
        val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
        val resolvedUrl = when {
            rawAudioUrl.startsWith("http://", true) || rawAudioUrl.startsWith("https://", true) -> rawAudioUrl
            rawAudioUrl.startsWith("/") -> "$base$rawAudioUrl"
            else -> "$base/$rawAudioUrl"
        }
        val cacheDir = HsAiDubPreferences.audioCacheDir(context)
        val ext = resolvedUrl.substringBefore('?').substringAfterLast('.', "mp3")
            .lowercase()
            .takeIf { it in setOf("mp3", "opus", "wav", "ogg", "m4a", "webm") } ?: "mp3"
        val outFile = File(cacheDir, "${sha256Hex(resolvedUrl)}.$ext")
        if (outFile.isFile && outFile.length() > 128L) {
            outFile.setLastModified(System.currentTimeMillis())
            return@withContext outFile
        }
        val bytes = runCatching {
            android.util.Base64.decode(base64Audio, android.util.Base64.DEFAULT)
        }.getOrNull() ?: return@withContext null
        if (bytes.size <= 128) return@withContext null
        val tmpFile = File(cacheDir, ".tmp_${System.nanoTime()}.$ext")
        runCatching {
            tmpFile.writeBytes(bytes)
            if (!tmpFile.renameTo(outFile)) {
                outFile.writeBytes(bytes)
                tmpFile.delete()
            }
        }.onFailure {
            tmpFile.delete()
            return@withContext null
        }
        trimAudioCacheIfNeeded(context, cacheDir)
        outFile
    }

    suspend fun fetchCachedAudioFile(
        context: Context,
        serverUrl: String,
        rawAudioUrl: String,
    ): File? = withContext(Dispatchers.IO) {
        val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
        val resolvedUrl = when {
            rawAudioUrl.startsWith("http://", true) || rawAudioUrl.startsWith("https://", true) -> rawAudioUrl
            rawAudioUrl.startsWith("/") -> "$base$rawAudioUrl"
            else -> "$base/$rawAudioUrl"
        }
        val cacheDir = HsAiDubPreferences.audioCacheDir(context)
        val ext = resolvedUrl.substringBefore('?').substringAfterLast('.', "mp3")
            .lowercase()
            .takeIf { it in setOf("mp3", "opus", "wav", "ogg", "m4a", "webm") } ?: "mp3"
        val outFile = File(cacheDir, "${sha256Hex(resolvedUrl)}.$ext")
        if (outFile.isFile && outFile.length() > 128L) {
            outFile.setLastModified(System.currentTimeMillis())
            return@withContext outFile
        }

        val bytes = try {
            val req = Request.Builder()
                .url(resolvedUrl)
                .header("User-Agent", USER_AGENT)
                .get()
                .build()
            executeCancellableCall(apiClient.newCall(req)) { resp ->
                if (!resp.isSuccessful) null else resp.body.bytes()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        } ?: return@withContext null

        if (bytes.size <= 128) return@withContext null
        val tmpFile = File(cacheDir, ".tmp_${System.nanoTime()}.$ext")
        runCatching {
            tmpFile.writeBytes(bytes)
            if (!tmpFile.renameTo(outFile)) {
                outFile.writeBytes(bytes)
                tmpFile.delete()
            }
        }.onFailure {
            tmpFile.delete()
            return@withContext null
        }

        trimAudioCacheIfNeeded(context, cacheDir)
        outFile
    }

    private fun trimAudioCacheIfNeeded(context: Context, cacheDir: File) {
        val now = System.currentTimeMillis()
        cacheDir.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith(".tmp_") && (now - f.lastModified()) > STALE_TMP_FILE_AGE_MS) {
                runCatching { f.delete() }
            }
        }
        val capBytes = if (HsDeviceProfile.isLowResourceDevice(context)) MAX_AUDIO_CACHE_BYTES_Q10 else MAX_AUDIO_CACHE_BYTES_STANDARD
        val files = cacheDir.listFiles()?.filter { it.isFile && !it.name.startsWith(".tmp_") } ?: return
        var total = files.sumOf { it.length() }
        if (total <= capBytes) return
        val hardCap = capBytes * 135 / 100
        val targetBytes = capBytes * 80 / 100
        val sorted = files.sortedBy { it.lastModified() }
        for (f in sorted) {
            if (total <= targetBytes) break
            // Never evict recently-touched active episode audio unless total exceeds hard ceiling
            if (total <= hardCap && (now - f.lastModified()) < CACHE_PROTECT_RECENT_MS) continue
            val len = f.length()
            if (f.delete()) total -= len
        }
    }

    suspend fun enqueueClientPredub(
        serverUrl: String,
        payload: JSONObject,
    ): Pair<HsAiClientPredubCreated?, String> = withContext(Dispatchers.IO) {
        val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
        val (code, text) = executeTextWithStatus(
            "POST",
            "$base/api/predub/from-client",
            bodyJson = payload.toString(),
        ) ?: return@withContext (null to "Không kết nối được Server Hugging Face")
        if (code !in 200..299 || text.isNullOrBlank()) {
            val errMsg = runCatching { JSONObject(text.orEmpty()).optString("error") }.getOrDefault("")
            return@withContext (null to errMsg.ifBlank { "Server phản hồi HTTP $code" })
        }
        val created = parseClientPredubCreated(text)
        if (created == null) {
            (null to "Phản hồi Pre-Dub không hợp lệ")
        } else {
            (created to "")
        }
    }

    suspend fun getPredubRelayState(
        serverUrl: String,
        jobId: String,
        relayToken: String,
    ): HsAiPredubRelayPoll? = withContext(Dispatchers.IO) {
        val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
        val (code, text) = executeTextWithStatus(
            "GET",
            "$base/api/predub/jobs/${jobId.urlEncode()}/relay",
            extraHeaders = mapOf("X-Predub-Token" to relayToken),
        ) ?: return@withContext null
        if (code !in 200..299 || text.isNullOrBlank()) return@withContext null
        parsePredubRelayPoll(text)
    }

    suspend fun uploadPredubHlsBatchFile(
        serverUrl: String,
        jobId: String,
        relayToken: String,
        batchKey: String,
        file: File,
        segPtsHeader: String = "",
    ): Boolean = withContext(Dispatchers.IO) {
        if (!file.isFile || file.length() <= 0L) return@withContext false
        val base = HsAiDubPreferences.normalizeServerUrl(serverUrl)
        val url = "$base/api/predub/jobs/${jobId.urlEncode()}/hls-relay?batchKey=${batchKey.urlEncode()}"
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("X-Predub-Token", relayToken)
            .post(file.asRequestBody(binaryMediaType))
        if (segPtsHeader.isNotBlank()) {
            builder.header("X-Suri-Seg-Pts", segPtsHeader)
        }
        try {
            executeCancellableCall(relayUploadClient.newCall(builder.build())) { resp ->
                resp.isSuccessful
            } ?: false
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            false
        }
    }

    internal fun parseClientPredubCreated(rawJson: String): HsAiClientPredubCreated? {
        val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        if (!json.optBoolean("ok", false)) return null
        val jobObj = json.optJSONObject("job") ?: return null
        val jobId = jobObj.optString("id").trim()
        val relayToken = json.optString("relayToken").trim()
        if (jobId.isEmpty() || relayToken.isEmpty()) return null
        return HsAiClientPredubCreated(
            jobId = jobId,
            status = jobObj.optString("status", "queued"),
            relayToken = relayToken,
        )
    }

    internal fun parsePredubRelayPoll(rawJson: String): HsAiPredubRelayPoll? {
        val json = runCatching { JSONObject(rawJson) }.getOrNull() ?: return null
        return HsAiPredubRelayPoll(
            status = json.optString("status", "queued"),
            percent = json.optInt("percent", 0).coerceIn(0, 100),
            readyUntil = json.optDouble("readyUntil", 0.0),
            duration = json.optDouble("duration", 0.0),
            hlsRelay = parseHlsRelay(json.optJSONObject("hlsRelay")),
        )
    }

    private suspend fun executeTextWithStatus(
        method: String,
        url: String,
        sessionToken: String = "",
        bodyJson: String? = null,
        extraHeaders: Map<String, String> = emptyMap(),
    ): Pair<Int, String?>? {
        val builder = Request.Builder().url(url).header("User-Agent", USER_AGENT)
        if (sessionToken.isNotBlank()) {
            builder.header("X-Session-Token", sessionToken)
        }
        extraHeaders.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) builder.header(k, v)
        }
        if (method == "POST") {
            builder.post((bodyJson ?: "{}").toRequestBody(jsonMediaType))
        } else {
            builder.get()
        }
        return try {
            executeCancellableCall(apiClient.newCall(builder.build())) { resp ->
                resp.code to runCatching { resp.body.string() }.getOrNull()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private suspend fun executeText(
        method: String,
        url: String,
        sessionToken: String = "",
        bodyJson: String? = null,
    ): String? {
        val (code, body) = executeTextWithStatus(method, url, sessionToken, bodyJson) ?: return null
        return if (code in 200..299) body else null
    }

    private suspend fun executeBinaryPost(
        url: String,
        sessionToken: String,
        bytes: ByteArray,
        extraHeaders: Map<String, String> = emptyMap(),
    ): String? {
        val builder = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .post(bytes.toRequestBody(binaryMediaType))
        if (sessionToken.isNotBlank()) {
            builder.header("X-Session-Token", sessionToken)
        }
        extraHeaders.forEach { (k, v) ->
            if (k.isNotBlank() && v.isNotBlank()) builder.header(k, v)
        }
        return try {
            executeCancellableCall(relayUploadClient.newCall(builder.build())) { resp ->
                if (!resp.isSuccessful) null else resp.body.string()
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private suspend inline fun <T> executeCancellableCall(
        call: Call,
        crossinline mapper: (Response) -> T?,
    ): T? = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation {
            runCatching { call.cancel() }
        }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resume(null)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    val mapped = runCatching { mapper(resp) }.getOrNull()
                    if (cont.isActive) cont.resume(mapped)
                }
            }
        })
    }

    private fun parseHlsRelay(obj: JSONObject?): HsAiHlsRelayInstruction? {
        if (obj == null) return null
        val mode = obj.optString("mode")
        if (mode.isBlank()) return null
        val rawBatches = obj.optJSONArray("batches")
        val batches = mutableListOf<HsAiRelayBatch>()
        if (rawBatches != null) {
            for (i in 0 until rawBatches.length()) {
                val b = rawBatches.optJSONObject(i) ?: continue
                val key = b.optString("batchKey")
                val urlsArr = b.optJSONArray("urls") ?: JSONArray()
                val urls = List(urlsArr.length()) { idx -> urlsArr.optString(idx) }.filter { it.isNotBlank() }
                val idxArr = b.optJSONArray("segIndices") ?: JSONArray()
                val indices = List(idxArr.length()) { idx -> idxArr.optInt(idx) }
                val keyObj = b.optJSONObject("key")
                batches += HsAiRelayBatch(
                    batchKey = key,
                    segIndices = indices,
                    urls = urls,
                    startSec = b.optDouble("startSec", 0.0),
                    endSec = b.optDouble("endSec", 0.0),
                    referer = b.optString("referer"),
                    fastStart = b.optBoolean("fastStart", false),
                    initUrl = b.optString("initUrl"),
                    initByteRange = b.optString("initByteRange"),
                    keyMethod = keyObj?.optString("method").orEmpty(),
                    keyUri = keyObj?.optString("uri").orEmpty(),
                    keyIvHex = keyObj?.optString("iv").orEmpty(),
                )
            }
        }
        return HsAiHlsRelayInstruction(
            mode = mode,
            m3u8Url = obj.optString("m3u8Url"),
            referer = obj.optString("referer"),
            batches = batches,
        )
    }

    private fun parseAudioRelay(obj: JSONObject?): HsAiAudioRelayInstruction? {
        if (obj == null) return null
        val mode = obj.optString("mode")
        if (mode.isBlank()) return null
        val backupsArr = obj.optJSONArray("backupUrls") ?: JSONArray()
        val backups = List(backupsArr.length()) { idx -> backupsArr.optString(idx) }.filter { it.isNotBlank() }
        return HsAiAudioRelayInstruction(
            mode = mode,
            mediaUrl = obj.optString("mediaUrl"),
            backupUrls = backups,
            referer = obj.optString("referer"),
            stage1Bytes = obj.optLong("stage1Bytes", 420_000L),
            maxBytes = obj.optLong("maxBytes", 24L * 1024L * 1024L),
            seekSec = if (obj.has("seekSec") && !obj.isNull("seekSec")) obj.optDouble("seekSec") else null,
            windowDurationSec = if (obj.has("windowDurationSec") && !obj.isNull("windowDurationSec")) obj.optDouble("windowDurationSec") else null,
        )
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        digest.forEach { b -> sb.append("%02x".format(b)) }
        return sb.toString()
    }

    private fun String.urlEncode(): String = URLEncoder.encode(this, Charsets.UTF_8.name())
}

