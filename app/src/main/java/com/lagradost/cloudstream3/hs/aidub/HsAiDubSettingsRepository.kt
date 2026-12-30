package com.lagradost.cloudstream3.hs.aidub

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.lagradost.cloudstream3.hs.auth.HsAuthManager
import com.lagradost.cloudstream3.hs.supabase.HsSupabaseClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

object HsAiDubSettingsRepository {
    internal const val CLOUD_ID_PREFIX = "__hs_aidub_v1__|"
    private const val FIRESTORE_COLLECTION = "ai_dub_settings"
    private const val MAX_PAYLOAD_BYTES = 2048

    private lateinit var appContext: Context
    private val firestore by lazy { FirebaseFirestore.getInstance() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun onAccountChanged() {
        // Account-scoped SharedPreferences keys isolate profiles cleanly; next loadAndSync refreshes from cloud.
    }

    private fun currentOwnerScope(): String? =
        HsSupabaseClient.signedInOwnerUid()
            ?: HsAuthManager.currentHistoryOwnerUid()?.let { "linked:$it" }

    internal fun cloudMovieId(movieId: String): String = "$CLOUD_ID_PREFIX${movieId.trim()}"

    internal fun encodeCloudPayload(settings: HsAiMovieSettings): String {
        val safeSrc = if (settings.sourceMode == HsAiSourceMode.FILE) HsAiSourceMode.AUTO else settings.sourceMode
        val cleanVoice = settings.voiceId.trim()
        val ts = if (settings.updatedAtMs > 0L) settings.updatedAtMs else System.currentTimeMillis()
        return JSONObject()
            .put("v", 1)
            .put("ts", ts)
            .put("dub", settings.dubEnabled)
            .put("sub", settings.subVisible)
            .put("duck", settings.duckingEnabled)
            .put("vol", settings.originalVolumePercent.coerceIn(0, 100))
            .put("spd", HsAiDubPreferences.sanitizeVoiceSpeedPercent(settings.voiceSpeedPercent))
            .put("neon", settings.neonText)
            .put("mask", settings.maskHardsubBox)
            .put("fsc", HsAiDubPreferences.sanitizeSubFontScalePercent(settings.subFontScalePercent))
            .put("sbot", HsAiDubPreferences.sanitizeSubBottomPercent(settings.subBottomPercent))
            .put("sbgo", HsAiDubPreferences.sanitizeSubBgOpacityPercent(settings.subBgOpacityPercent))
            .put("voice", cleanVoice.take(80))
            .put("explicit", cleanVoice.isNotEmpty())
            .put("male", settings.multiMaleVoice.trim().take(80))
            .put("female", settings.multiFemaleVoice.trim().take(80))
            .put("emo", settings.emotionMode.wireValue)
            .put("src", safeSrc.wireValue)
            .put("ocr", settings.ocrRegionMode.wireValue)
            .put("delay", settings.syncDelayMs.coerceIn(-3000L, 3000L))
            .toString()
            .take(MAX_PAYLOAD_BYTES)
    }

    internal fun decodeCloudPayload(rawJson: String?): HsAiMovieSettings? {
        val trimmed = rawJson?.trim().orEmpty()
        if (!trimmed.startsWith("{")) return null
        val json = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
        val rawSrc = json.optString("src", "auto").trim().lowercase()
        val safeSrc = if (rawSrc == "file") HsAiSourceMode.AUTO else HsAiSourceMode.fromWire(rawSrc)
        val explicit = if (json.has("explicit")) json.optBoolean("explicit", false) else json.optString("voice", "").isNotBlank()
        val rawVoice = json.optString("voice", "").trim()
        val voice = when {
            !explicit || rawVoice.isEmpty() -> ""
            rawVoice.equals(HsAiDefaultVoices.AUTO_MULTI_VOICE_ID, ignoreCase = true) -> HsAiDefaultVoices.AUTO_MULTI_VOICE_ID
            else -> rawVoice
        }
        return HsAiMovieSettings(
            dubEnabled = json.optBoolean("dub", false),
            subVisible = json.optBoolean("sub", false),
            duckingEnabled = json.optBoolean("duck", true),
            originalVolumePercent = json.optInt("vol", 60).coerceIn(0, 100),
            voiceSpeedPercent = if (json.has("spd")) {
                HsAiDubPreferences.sanitizeVoiceSpeedPercent(json.optInt("spd", 100))
            } else {
                100
            },
            neonText = json.optBoolean("neon", true),
            maskHardsubBox = json.optBoolean("mask", true),
            subFontScalePercent = if (json.has("fsc")) {
                HsAiDubPreferences.sanitizeSubFontScalePercent(json.optInt("fsc", 100))
            } else {
                100
            },
            subBottomPercent = if (json.has("sbot")) {
                HsAiDubPreferences.sanitizeSubBottomPercent(json.optInt("sbot", 9))
            } else {
                9
            },
            subBgOpacityPercent = if (json.has("sbgo")) {
                HsAiDubPreferences.sanitizeSubBgOpacityPercent(json.optInt("sbgo", 88))
            } else {
                88
            },
            voiceId = voice,
            multiMaleVoice = json.optString("male", "").trim(),
            multiFemaleVoice = json.optString("female", "").trim(),
            emotionMode = HsAiEmotionMode.fromWire(json.optString("emo", "off")),
            sourceMode = safeSrc,
            ocrRegionMode = HsAiOcrRegionMode.fromWire(json.optString("ocr", "auto")),
            syncDelayMs = json.optLong("delay", 0L).coerceIn(-3000L, 3000L),
            updatedAtMs = json.optLong("ts", 0L).coerceAtLeast(0L),
        )
    }

    internal fun buildFallbackMovieIds(movieId: String): List<String> {
        val clean = movieId.trim()
        val sep = clean.indexOf('|')
        if (sep <= 0 || sep >= clean.length - 1) return emptyList()
        val providerPart = clean.substring(0, sep).trim()
        val providerSlug = providerPart.removePrefix("builtin://hs-stream/").lowercase()
        if (providerSlug !in setOf("kkphim", "nguonc", "vsmov", "phimlongtieng", "phimhdc")) {
            return emptyList()
        }
        var baseSlug = clean.substring(sep + 1).trim()
        baseSlug = baseSlug.replace(Regex("""^(?:phim|xem)--""", RegexOption.IGNORE_CASE), "")
        if (baseSlug.contains("--")) {
            baseSlug = baseSlug.split("--").lastOrNull { it.isNotBlank() }.orEmpty()
        }
        baseSlug = baseSlug.replace(Regex("""-(?:long-tieng|thuyet-minh|vietsub|ai)$""", RegexOption.IGNORE_CASE), "")
        if (baseSlug.isBlank()) return emptyList()

        val siblings = listOf("kkphim", "nguonc", "vsmov")
        return siblings.mapNotNull { sib ->
            val candidate = "builtin://hs-stream/$sib|$baseSlug"
            if (candidate == clean) null else candidate
        }
    }

    internal fun shouldApplyCloudSettings(
        cloud: HsAiMovieSettings,
        local: HsAiMovieSettings,
        hasScopedLocal: Boolean,
    ): Boolean = when {
        !hasScopedLocal -> true
        cloud.updatedAtMs > local.updatedAtMs -> true
        local.updatedAtMs == 0L && cloud.updatedAtMs > 0L -> true
        else -> false
    }

    fun loadAndSync(
        context: Context,
        movieId: String,
        onCloudResolved: (HsAiMovieSettings) -> Unit,
    ): HsAiMovieSettings {
        val appCtx = context.applicationContext
        val ownerScope = currentOwnerScope()
        val local = HsAiDubPreferences.loadForMovie(appCtx, movieId, ownerScope)
        val hasScopedLocal = HsAiDubPreferences.hasScopedMovieSettings(appCtx, movieId, ownerScope)
        val cleanId = movieId.trim()
        if (cleanId.isEmpty() || ownerScope == null) {
            return local
        }

        val fallbackIds = buildFallbackMovieIds(cleanId)
        val signedInUid = HsSupabaseClient.signedInOwnerUid()
        val pairedCreds = HsAuthManager.currentPairingDeviceCredentials()
        val ownerUid = HsAuthManager.currentHistoryOwnerUid()

        scope.launch {
            val cloud = fetchCloudWithFallbacks(
                movieId = cleanId,
                fallbackIds = fallbackIds,
                signedInUid = signedInUid,
                pairedDeviceId = pairedCreds?.deviceId,
                pairedDeviceSecret = pairedCreds?.deviceSecret,
            )
            if (cloud != null) {
                if (shouldApplyCloudSettings(cloud, local, hasScopedLocal)) {
                    HsAiDubPreferences.saveForMovie(appCtx, cleanId, cloud, ownerScope)
                    deliverOnMain(onCloudResolved, cloud)
                }
            } else if (local.isActive && ownerUid != null) {
                val stamped = if (local.updatedAtMs > 0L) local else local.copy(updatedAtMs = System.currentTimeMillis())
                HsAiDubPreferences.saveForMovie(appCtx, cleanId, stamped, ownerScope)
                pushToCloud(
                    movieId = cleanId,
                    settings = stamped,
                    ownerUid = ownerUid,
                    signedInUid = signedInUid,
                    pairedDeviceId = pairedCreds?.deviceId,
                    pairedDeviceSecret = pairedCreds?.deviceSecret,
                )
            }
        }

        return local
    }

    fun save(context: Context, movieId: String, settings: HsAiMovieSettings) {
        val cleanId = movieId.trim()
        if (cleanId.isEmpty()) return
        val appCtx = context.applicationContext
        val ownerScope = currentOwnerScope()
        val stamped = if (settings.updatedAtMs > 0L) settings else settings.copy(updatedAtMs = System.currentTimeMillis())
        HsAiDubPreferences.saveForMovie(appCtx, cleanId, stamped, ownerScope)

        val ownerUid = HsAuthManager.currentHistoryOwnerUid() ?: return
        val signedInUid = HsSupabaseClient.signedInOwnerUid()
        val pairedCreds = HsAuthManager.currentPairingDeviceCredentials()
        scope.launch {
            pushToCloud(
                movieId = cleanId,
                settings = stamped,
                ownerUid = ownerUid,
                signedInUid = signedInUid,
                pairedDeviceId = pairedCreds?.deviceId,
                pairedDeviceSecret = pairedCreds?.deviceSecret,
            )
        }
    }

    private suspend fun fetchSingleCloudRow(
        targetMovieId: String,
        signedInUid: String?,
        pairedDeviceId: String?,
        pairedDeviceSecret: String?,
    ): HsAiMovieSettings? {
        val cid = cloudMovieId(targetMovieId)
        val rows = when {
            signedInUid != null -> HsSupabaseClient.fetchSkipSettings(cid)
            pairedDeviceId != null && pairedDeviceSecret != null ->
                HsSupabaseClient.fetchSkipSettingsForDevice(pairedDeviceId, pairedDeviceSecret, cid)
            else -> null
        }
        val rawPayload = rows?.optJSONObject(0)?.optString("movie_name")
        return decodeCloudPayload(rawPayload)
    }

    private suspend fun fetchCloudWithFallbacks(
        movieId: String,
        fallbackIds: List<String>,
        signedInUid: String?,
        pairedDeviceId: String?,
        pairedDeviceSecret: String?,
    ): HsAiMovieSettings? {
        fetchSingleCloudRow(movieId, signedInUid, pairedDeviceId, pairedDeviceSecret)?.let { return it }
        for (fid in fallbackIds.take(4)) {
            fetchSingleCloudRow(fid, signedInUid, pairedDeviceId, pairedDeviceSecret)?.let { return it }
        }
        if (signedInUid != null) {
            return fetchFromFirestore(signedInUid, movieId)
        }
        return null
    }

    private suspend fun pushToCloud(
        movieId: String,
        settings: HsAiMovieSettings,
        ownerUid: String,
        signedInUid: String?,
        pairedDeviceId: String?,
        pairedDeviceSecret: String?,
    ) {
        val payload = encodeCloudPayload(settings)
        val row = mapOf(
            "owner_id" to ownerUid,
            "movie_id" to cloudMovieId(movieId),
            "movie_name" to payload,
            "intro_start_seconds" to 0,
            "intro_end_seconds" to 0,
            "ad_skip_seconds" to 0,
            "auto_skip_intro_enabled" to false,
        )
        val ok = when {
            signedInUid != null -> HsSupabaseClient.upsertSkipSettings(row)
            pairedDeviceId != null && pairedDeviceSecret != null ->
                HsSupabaseClient.upsertSkipSettingsForDevice(pairedDeviceId, pairedDeviceSecret, row)
            else -> false
        }
        if (!ok && signedInUid != null) {
            saveToFirestore(signedInUid, movieId, payload)
        }
    }

    private suspend fun fetchFromFirestore(ownerUid: String, movieId: String): HsAiMovieSettings? =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            firestore.collection("users").document(ownerUid)
                .collection(FIRESTORE_COLLECTION).document(safeDocumentId(movieId)).get()
                .addOnSuccessListener { snap ->
                    val raw = snap.getString("payload")
                    if (cont.isActive) cont.resumeWith(Result.success(decodeCloudPayload(raw)))
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resumeWith(Result.success(null))
                }
        }

    private fun saveToFirestore(ownerUid: String, movieId: String, payload: String) {
        runCatching {
            firestore.collection("users").document(ownerUid)
                .collection(FIRESTORE_COLLECTION).document(safeDocumentId(movieId))
                .set(mapOf("movie_id" to movieId, "payload" to payload), SetOptions.merge())
        }
    }

    private fun deliverOnMain(callback: (HsAiMovieSettings) -> Unit, value: HsAiMovieSettings) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            callback(value)
        } else {
            mainHandler.post { callback(value) }
        }
    }

    private fun safeDocumentId(movieId: String): String =
        movieId.replace("/", "_").replace("|", "_").take(256)
}
