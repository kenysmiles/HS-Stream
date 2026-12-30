package com.lagradost.cloudstream3.hs.aidub

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import java.io.File

object HsAiDubPreferences {
    private const val PREFS_NAME = "hs_ai_dub_settings"
    private const val KEY_SERVER_URL = "global_server_url"
    private const val KEY_DEFAULT_VOICE = "global_default_voice"
    private const val KEY_DEFAULT_VOICE_SPEED = "global_default_voice_speed"
    private const val KEY_DEFAULT_SUB_FONT_SCALE = "global_default_sub_font_scale"
    private const val KEY_DEFAULT_SUB_BOTTOM = "global_default_sub_bottom"
    private const val KEY_DEFAULT_SUB_BG_OPACITY = "global_default_sub_bg_opacity"
    private const val KEY_MOVIE_PREFIX = "movie_"
    private const val AUDIO_CACHE_DIR = "hs_ai_dub_audio"

    const val DEFAULT_SERVER_URL = "https://kenysmiles-hstranslator-narration.hf.space"
    const val DEFAULT_VOICE_ID = "vieneu_thucdoan"
    const val DEFAULT_VOICE_SPEED_PERCENT = 100
    const val DEFAULT_SUB_FONT_SCALE_PERCENT = 100
    const val DEFAULT_SUB_BOTTOM_PERCENT = 9
    const val DEFAULT_SUB_BG_OPACITY_PERCENT = 88

    fun sanitizeVoiceSpeedPercent(raw: Int): Int {
        if (raw <= 0) return DEFAULT_VOICE_SPEED_PERCENT
        val clamped = raw.coerceIn(80, 200)
        return (((clamped + 2) / 5) * 5).coerceIn(80, 200)
    }

    fun sanitizeSubFontScalePercent(raw: Int): Int {
        if (raw <= 0) return DEFAULT_SUB_FONT_SCALE_PERCENT
        val clamped = raw.coerceIn(75, 160)
        return (((clamped + 2) / 5) * 5).coerceIn(75, 160)
    }

    fun sanitizeSubBottomPercent(raw: Int): Int =
        raw.coerceIn(2, 24)

    fun sanitizeSubBgOpacityPercent(raw: Int): Int {
        if (raw <= 0) return DEFAULT_SUB_BG_OPACITY_PERCENT
        return raw.coerceIn(30, 100)
    }

    fun formatVoiceSpeedLabel(speedPercent: Int): String {
        val pct = sanitizeVoiceSpeedPercent(speedPercent)
        return if (pct % 10 == 0) {
            String.format(java.util.Locale.US, "%.1fx", pct / 100.0)
        } else {
            String.format(java.util.Locale.US, "%.2fx", pct / 100.0)
        }
    }

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun normalizeServerUrl(rawUrl: String?): String {
        val clean = rawUrl?.trim().orEmpty().trimEnd('/')
        if (clean.isBlank()) return DEFAULT_SERVER_URL
        return if (clean.startsWith("http://", true) || clean.startsWith("https://", true)) {
            clean
        } else {
            "https://$clean"
        }
    }

    fun getServerUrl(context: Context): String =
        normalizeServerUrl(prefs(context).getString(KEY_SERVER_URL, DEFAULT_SERVER_URL))

    fun setServerUrl(context: Context, rawUrl: String) {
        val normalized = normalizeServerUrl(rawUrl)
        prefs(context).edit().putString(KEY_SERVER_URL, normalized).apply()
    }

    fun getDefaultVoiceId(context: Context): String {
        val clean = HsAiDefaultVoices.sanitizeVoiceId(prefs(context).getString(KEY_DEFAULT_VOICE, DEFAULT_VOICE_ID))
        return if (clean.equals(HsAiDefaultVoices.AUTO_MULTI_VOICE_ID, ignoreCase = true)) DEFAULT_VOICE_ID else clean
    }

    fun setDefaultVoiceId(context: Context, voiceId: String) {
        val clean = HsAiDefaultVoices.sanitizeVoiceId(voiceId)
        val safe = if (clean.equals(HsAiDefaultVoices.AUTO_MULTI_VOICE_ID, ignoreCase = true)) DEFAULT_VOICE_ID else clean
        prefs(context).edit().putString(KEY_DEFAULT_VOICE, safe).apply()
    }

    fun getDefaultVoiceSpeedPercent(context: Context): Int =
        sanitizeVoiceSpeedPercent(prefs(context).getInt(KEY_DEFAULT_VOICE_SPEED, DEFAULT_VOICE_SPEED_PERCENT))

    fun setDefaultVoiceSpeedPercent(context: Context, speedPercent: Int) {
        prefs(context).edit().putInt(KEY_DEFAULT_VOICE_SPEED, sanitizeVoiceSpeedPercent(speedPercent)).apply()
    }

    fun getDefaultSubFontScalePercent(context: Context): Int =
        sanitizeSubFontScalePercent(prefs(context).getInt(KEY_DEFAULT_SUB_FONT_SCALE, DEFAULT_SUB_FONT_SCALE_PERCENT))

    fun getDefaultSubBottomPercent(context: Context): Int =
        sanitizeSubBottomPercent(prefs(context).getInt(KEY_DEFAULT_SUB_BOTTOM, DEFAULT_SUB_BOTTOM_PERCENT))

    fun getDefaultSubBgOpacityPercent(context: Context): Int =
        sanitizeSubBgOpacityPercent(prefs(context).getInt(KEY_DEFAULT_SUB_BG_OPACITY, DEFAULT_SUB_BG_OPACITY_PERCENT))

    fun setDefaultSubStyle(context: Context, fontScalePercent: Int, bottomPercent: Int, bgOpacityPercent: Int) {
        prefs(context).edit()
            .putInt(KEY_DEFAULT_SUB_FONT_SCALE, sanitizeSubFontScalePercent(fontScalePercent))
            .putInt(KEY_DEFAULT_SUB_BOTTOM, sanitizeSubBottomPercent(bottomPercent))
            .putInt(KEY_DEFAULT_SUB_BG_OPACITY, sanitizeSubBgOpacityPercent(bgOpacityPercent))
            .apply()
    }

    fun effectiveVoiceId(context: Context, movieSettings: HsAiMovieSettings): String {
        val clean = movieSettings.voiceId.trim()
        if (clean.equals(HsAiDefaultVoices.AUTO_MULTI_VOICE_ID, ignoreCase = true)) {
            return HsAiDefaultVoices.AUTO_MULTI_VOICE_ID
        }
        if (clean.isNotBlank()) {
            return clean
        }
        return getDefaultVoiceId(context)
    }

    fun loadForMovie(context: Context, mediaId: String?, ownerScope: String? = null): HsAiMovieSettings {
        val cleanId = mediaId?.trim().orEmpty()
        val defSpd = getDefaultVoiceSpeedPercent(context)
        val defFsc = getDefaultSubFontScalePercent(context)
        val defBot = getDefaultSubBottomPercent(context)
        val defOp = getDefaultSubBgOpacityPercent(context)
        if (cleanId.isEmpty()) {
            return HsAiMovieSettings(
                voiceSpeedPercent = defSpd,
                subFontScalePercent = defFsc,
                subBottomPercent = defBot,
                subBgOpacityPercent = defOp,
            )
        }
        val p = prefs(context)
        val scopedKey = scopedMovieKey(cleanId, ownerScope)
        val raw = (if (scopedKey != null) p.getString(scopedKey, null) else null)
            ?: p.getString(KEY_MOVIE_PREFIX + cleanId, null)
            ?: return HsAiMovieSettings(
                voiceSpeedPercent = defSpd,
                subFontScalePercent = defFsc,
                subBottomPercent = defBot,
                subBgOpacityPercent = defOp,
            )
        return decodeMovieSettings(raw, defSpd, defFsc, defBot, defOp)
    }

    fun hasScopedMovieSettings(context: Context, mediaId: String?, ownerScope: String?): Boolean {
        val cleanId = mediaId?.trim().orEmpty()
        if (cleanId.isEmpty()) return false
        val scopedKey = scopedMovieKey(cleanId, ownerScope) ?: return false
        return prefs(context).contains(scopedKey)
    }

    fun saveForMovie(context: Context, mediaId: String?, settings: HsAiMovieSettings, ownerScope: String? = null) {
        val cleanId = mediaId?.trim().orEmpty()
        if (cleanId.isEmpty()) return
        val key = scopedMovieKey(cleanId, ownerScope) ?: (KEY_MOVIE_PREFIX + cleanId)
        prefs(context).edit().putString(key, encodeMovieSettings(settings)).apply()
    }

    private fun scopedMovieKey(cleanId: String, ownerScope: String?): String? {
        val cleanOwner = ownerScope?.trim().orEmpty()
        if (cleanOwner.isEmpty()) return null
        return "${KEY_MOVIE_PREFIX}${cleanOwner}|$cleanId"
    }

    internal fun encodeMovieSettings(settings: HsAiMovieSettings): String =
        JSONObject()
            .put("dubEnabled", settings.dubEnabled)
            .put("subVisible", settings.subVisible)
            .put("duckingEnabled", settings.duckingEnabled)
            .put("originalVolumePercent", settings.originalVolumePercent.coerceIn(0, 100))
            .put("voiceSpeedPercent", sanitizeVoiceSpeedPercent(settings.voiceSpeedPercent))
            .put("neonText", settings.neonText)
            .put("maskHardsubBox", settings.maskHardsubBox)
            .put("subFontScalePercent", sanitizeSubFontScalePercent(settings.subFontScalePercent))
            .put("subBottomPercent", sanitizeSubBottomPercent(settings.subBottomPercent))
            .put("subBgOpacityPercent", sanitizeSubBgOpacityPercent(settings.subBgOpacityPercent))
            .put("voiceId", settings.voiceId.trim())
            .put("multiMaleVoice", settings.multiMaleVoice.trim())
            .put("multiFemaleVoice", settings.multiFemaleVoice.trim())
            .put("emotionMode", settings.emotionMode.wireValue)
            .put("sourceMode", settings.sourceMode.wireValue)
            .put("ocrRegionMode", settings.ocrRegionMode.wireValue)
            .put("selectedTrackUrl", settings.selectedTrackUrl)
            .put("customFileUri", settings.customFileUri)
            .put("customFileName", settings.customFileName)
            .put("syncDelayMs", settings.syncDelayMs.coerceIn(-3000L, 3000L))
            .put("updatedAtMs", settings.updatedAtMs.coerceAtLeast(0L))
            .toString()

    internal fun decodeMovieSettings(
        raw: String?,
        defaultSpeedPercent: Int = DEFAULT_VOICE_SPEED_PERCENT,
        defaultSubFontScalePercent: Int = DEFAULT_SUB_FONT_SCALE_PERCENT,
        defaultSubBottomPercent: Int = DEFAULT_SUB_BOTTOM_PERCENT,
        defaultSubBgOpacityPercent: Int = DEFAULT_SUB_BG_OPACITY_PERCENT,
    ): HsAiMovieSettings {
        val safeDefSpd = sanitizeVoiceSpeedPercent(defaultSpeedPercent)
        val safeDefFsc = sanitizeSubFontScalePercent(defaultSubFontScalePercent)
        val safeDefBot = sanitizeSubBottomPercent(defaultSubBottomPercent)
        val safeDefOp = sanitizeSubBgOpacityPercent(defaultSubBgOpacityPercent)
        if (raw.isNullOrBlank()) {
            return HsAiMovieSettings(
                voiceSpeedPercent = safeDefSpd,
                subFontScalePercent = safeDefFsc,
                subBottomPercent = safeDefBot,
                subBgOpacityPercent = safeDefOp,
            )
        }
        val json = runCatching { JSONObject(raw) }.getOrNull() ?: return HsAiMovieSettings(
            voiceSpeedPercent = safeDefSpd,
            subFontScalePercent = safeDefFsc,
            subBottomPercent = safeDefBot,
            subBgOpacityPercent = safeDefOp,
        )
        val duckEnabled = when {
            json.has("duckingEnabled") -> json.optBoolean("duckingEnabled", true)
            json.has("keepBgmSfx") -> json.optBoolean("keepBgmSfx", true)
            else -> true
        }
        val rawVoice = json.optString("voiceId", "").trim()
        val safeVoice = if (rawVoice.equals("auto_multi", ignoreCase = true)) HsAiDefaultVoices.AUTO_MULTI_VOICE_ID else rawVoice
        val speedPct = if (json.has("voiceSpeedPercent")) {
            sanitizeVoiceSpeedPercent(json.optInt("voiceSpeedPercent", safeDefSpd))
        } else {
            safeDefSpd
        }
        return HsAiMovieSettings(
            dubEnabled = json.optBoolean("dubEnabled", false),
            subVisible = json.optBoolean("subVisible", false),
            duckingEnabled = duckEnabled,
            originalVolumePercent = json.optInt("originalVolumePercent", 60).coerceIn(0, 100),
            voiceSpeedPercent = speedPct,
            neonText = json.optBoolean("neonText", true),
            maskHardsubBox = json.optBoolean("maskHardsubBox", true),
            subFontScalePercent = if (json.has("subFontScalePercent")) {
                sanitizeSubFontScalePercent(json.optInt("subFontScalePercent", safeDefFsc))
            } else {
                safeDefFsc
            },
            subBottomPercent = if (json.has("subBottomPercent")) {
                sanitizeSubBottomPercent(json.optInt("subBottomPercent", safeDefBot))
            } else {
                safeDefBot
            },
            subBgOpacityPercent = if (json.has("subBgOpacityPercent")) {
                sanitizeSubBgOpacityPercent(json.optInt("subBgOpacityPercent", safeDefOp))
            } else {
                safeDefOp
            },
            voiceId = safeVoice,
            multiMaleVoice = json.optString("multiMaleVoice", "").trim(),
            multiFemaleVoice = json.optString("multiFemaleVoice", "").trim(),
            emotionMode = HsAiEmotionMode.fromWire(json.optString("emotionMode", "off")),
            sourceMode = HsAiSourceMode.fromWire(json.optString("sourceMode", "auto")),
            ocrRegionMode = HsAiOcrRegionMode.fromWire(json.optString("ocrRegionMode", "auto")),
            selectedTrackUrl = json.optString("selectedTrackUrl", ""),
            customFileUri = json.optString("customFileUri", ""),
            customFileName = json.optString("customFileName", ""),
            syncDelayMs = json.optLong("syncDelayMs", 0L).coerceIn(-3000L, 3000L),
            updatedAtMs = json.optLong("updatedAtMs", 0L).coerceAtLeast(0L),
        )
    }

    fun audioCacheDir(context: Context): File =
        File(context.applicationContext.cacheDir, AUDIO_CACHE_DIR).apply { mkdirs() }

    fun audioCacheSizeBytes(context: Context): Long =
        audioCacheDir(context).walkTopDown().filter { it.isFile }.sumOf { it.length() }

    fun clearAudioCache(context: Context): Long {
        val dir = audioCacheDir(context)
        val freed = audioCacheSizeBytes(context)
        dir.listFiles()?.forEach { runCatching { it.deleteRecursively() } }
        return freed
    }
}
