package com.lagradost.cloudstream3.hs.aidub

enum class HsAiSourceMode(val wireValue: String, val label: String) {
    AUTO("auto", "Tự động (Ưu tiên Sub -> OCR -> Âm thanh)"),
    SUB("sub", "Dùng phụ đề có sẵn trên nguồn phim"),
    FILE("file", "Nạp file phụ đề rời (.srt / .vtt / .ass)"),
    OCR("ocr", "Quét chữ Vietsub trên màn hình (OCR)"),
    OCR_TRANSLATE("ocr_translate", "Quét chữ trên màn hình và dịch (Trung / Anh / Khác)"),
    AUDIO("audio", "AI nghe âm thanh video để dịch");

    companion object {
        fun fromWire(value: String?): HsAiSourceMode {
            val clean = value?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireValue == clean } ?: AUTO
        }
    }
}

enum class HsAiOcrRegionMode(val wireValue: String, val label: String, val regionJson: String?) {
    AUTO("auto", "Tự động (Mặc định)", null),
    BOTTOM("bottom", "Sát đáy màn hình (Tránh chữ trên)", """{"x":0.05,"y":0.78,"w":0.90,"h":0.20}"""),
    HIGH("high", "Nâng cao (Tránh logo góc dưới)", """{"x":0.05,"y":0.66,"w":0.90,"h":0.24}""");

    companion object {
        fun fromWire(value: String?): HsAiOcrRegionMode {
            val clean = value?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireValue == clean } ?: AUTO
        }
    }
}

enum class HsAiEmotionMode(val wireValue: String, val label: String) {
    OFF("off", "Tắt (Mặc định - Đều giọng)"),
    MILD("mild", "Nhẹ (Thuyết minh mượt)"),
    FULL("full", "Đầy đủ (Biểu cảm rõ)");

    companion object {
        fun fromWire(value: String?): HsAiEmotionMode {
            val clean = value?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireValue == clean } ?: OFF
        }
    }
}

object HsAiTextSanitizer {
    private val multiSpaceRegex = Regex("""[ \t]{2,}""")

    fun stripEmojis(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        val sb = StringBuilder(raw.length)
        var i = 0
        while (i < raw.length) {
            val cp = Character.codePointAt(raw, i)
            val charCount = Character.charCount(cp)
            val isEmoji = (cp in 0x1F000..0x1FAFF) ||
                (cp in 0x2300..0x23FF) ||
                (cp in 0x2600..0x27BF) ||
                (cp in 0x2B00..0x2BFF) ||
                cp == 0x200D ||
                cp == 0xFE0E ||
                cp == 0xFE0F
            if (!isEmoji) {
                sb.appendCodePoint(cp)
            }
            i += charCount
        }
        return sb.toString().replace(multiSpaceRegex, " ").trim()
    }
}

data class HsAiVoiceOption(
    val id: String,
    val label: String,
    val description: String = "",
    val gender: String = "",
    val isBuiltin: Boolean = false,
    val provider: String = "",
    val isStarred: Boolean = false,
    val isDefault: Boolean = false,
) {
    fun providerBadge(): String = when (provider.lowercase()) {
        "f5_tts" -> "F5-TTS"
        "edge_tts" -> "Edge"
        "capcut_tts" -> "TikTok"
        "piper_onnx" -> "Piper"
        "zerotts_onnx" -> "ZeroTTS"
        "donglao_onnx" -> "DongLao"
        "bambu_onnx" -> "Bambu"
        "vieneu_turbo_d3" -> "VieNeu d3"
        "vieneu_lora" -> "LoRA 48k"
        "rvc_onnx" -> "RVC 48k"
        "vieneu_onnx", "vieneu_turbo_int8" -> "VieNeu"
        "local_gpu_f5" -> "Clone"
        else -> ""
    }

    fun formattedTitle(): String {
        val badge = providerBadge()
        val base = if (badge.isNotBlank()) "$label ($badge)" else label
        val starPrefix = if (isStarred) "★ " else ""
        val defSuffix = if (isDefault) " • Mặc định" else ""
        return "$starPrefix$base$defSuffix"
    }
}

data class HsAiHubConfig(
    val voices: List<HsAiVoiceOption>,
    val defaultVoiceId: String = HsAiDubPreferences.DEFAULT_VOICE_ID,
    val multiMaleVoice: String = "",
    val multiFemaleVoice: String = "",
    val bufferTargetSeconds: Double = 120.0,
    val bufferResumeSeconds: Double = 12.0,
)

data class HsAiMovieSettings(
    val dubEnabled: Boolean = false,
    val subVisible: Boolean = false,
    val duckingEnabled: Boolean = true,
    val originalVolumePercent: Int = 60,
    val voiceSpeedPercent: Int = 100,
    val neonText: Boolean = true,
    val maskHardsubBox: Boolean = true,
    val subFontScalePercent: Int = 100,
    val subBottomPercent: Int = 9,
    val subBgOpacityPercent: Int = 88,
    val voiceId: String = "",
    val multiMaleVoice: String = "",
    val multiFemaleVoice: String = "",
    val emotionMode: HsAiEmotionMode = HsAiEmotionMode.OFF,
    val sourceMode: HsAiSourceMode = HsAiSourceMode.AUTO,
    val ocrRegionMode: HsAiOcrRegionMode = HsAiOcrRegionMode.AUTO,
    val selectedTrackUrl: String = "",
    val customFileUri: String = "",
    val customFileName: String = "",
    val syncDelayMs: Long = 0L,
    val updatedAtMs: Long = 0L,
) {
    val isActive: Boolean
        get() = dubEnabled || subVisible

    val originalVolumeFraction: Float
        get() = (originalVolumePercent.coerceIn(0, 100)) / 100f

    val voiceSpeedMultiplier: Float
        get() = (HsAiDubPreferences.sanitizeVoiceSpeedPercent(voiceSpeedPercent)) / 100f
}

data class HsAiSubtitleCue(
    val index: Int,
    val startSec: Double,
    val endSec: Double,
    val textVi: String,
    val textOrig: String = "",
    val speakerGender: String = "male",
    val emotion: String = "neutral",
    val voiceId: String = "",
    val audioReady: Boolean = false,
    val audioUrl: String? = null,
    val silentCue: Boolean = false,
    val cueId: String = "",
    val audioDurationSec: Double = 0.0,
    val recommendedRate: Float = 1.0f,
    val hardsubOcr: Boolean = false,
    val inlineAudioBase64: String? = null,
    val inlineAudioMime: String? = null,
)

data class HsAiRelayBatch(
    val batchKey: String,
    val segIndices: List<Int>,
    val urls: List<String>,
    val startSec: Double,
    val endSec: Double,
    val referer: String = "",
    val fastStart: Boolean = false,
    val initUrl: String = "",
    val initByteRange: String = "",
    val keyMethod: String = "",
    val keyUri: String = "",
    val keyIvHex: String = "",
)

data class HsAiHlsRelayInstruction(
    val mode: String, // "playlist" or "segments"
    val m3u8Url: String = "",
    val referer: String = "",
    val batches: List<HsAiRelayBatch> = emptyList(),
)

data class HsAiAudioRelayInstruction(
    val mode: String, // "youtube_audio" or "url_audio"
    val mediaUrl: String = "",
    val backupUrls: List<String> = emptyList(),
    val referer: String = "",
    val stage1Bytes: Long = 420_000L,
    val maxBytes: Long = 24L * 1024L * 1024L,
    val seekSec: Double? = null,
    val windowDurationSec: Double? = null,
)

data class HsAiSessionCreated(
    val sessionId: String,
    val token: String,
    val bvid: String,
    val cid: String,
    val platform: String,
    val durationSec: Double,
    val hlsRelay: HsAiHlsRelayInstruction? = null,
    val audioRelay: HsAiAudioRelayInstruction? = null,
)

data class HsAiSegmentsResponse(
    val bvid: String,
    val cid: String,
    val preparing: Boolean,
    val complete: Boolean,
    val asrComplete: Boolean,
    val durationSec: Double,
    val subtitleUntil: Double,
    val audioUntil: Double,
    val readyUntil: Double,
    val recommendedTargetSeconds: Double,
    val retryAfterMs: Long,
    val stage: String = "",
    val progress: Int = 0,
    val stageText: String = "",
    val preparationError: String = "",
    val preparationErrorCode: String = "",
    val hlsRelay: HsAiHlsRelayInstruction? = null,
    val audioRelay: HsAiAudioRelayInstruction? = null,
    val hlsSyncAnchors: List<HsAiHlsSyncAnchor> = emptyList(),
    val subtitles: List<HsAiSubtitleCue> = emptyList(),
    val deferred: Boolean = false,
    val stage1Ready: Boolean = false,
    val rev: Long = 0L,
    val revEpoch: String = "",
    val windowEnd: Double = 0.0,
    val delta: Boolean = false,
    val sessionExpired: Boolean = false,
) {
    companion object {
        fun expired(): HsAiSegmentsResponse = HsAiSegmentsResponse(
            bvid = "",
            cid = "",
            preparing = false,
            complete = false,
            asrComplete = false,
            durationSec = 0.0,
            subtitleUntil = 0.0,
            audioUntil = 0.0,
            readyUntil = 0.0,
            recommendedTargetSeconds = 120.0,
            retryAfterMs = 1000L,
            sessionExpired = true,
        )
    }
}

object HsAiDefaultVoices {
    const val AUTO_MULTI_VOICE_ID = "auto_multi"

    val autoMultiOption = HsAiVoiceOption(
        id = AUTO_MULTI_VOICE_ID,
        label = "Đa giọng tự động (3–5 vai)",
        description = "Tự phân vai Nam / Nữ & đa nhân vật theo mạch hội thoại",
        gender = "multi",
        isBuiltin = true,
        provider = "",
    )

    val builtinList = listOf(
        HsAiVoiceOption("vieneu_thucdoan", "Thục Đoan (Miền Nam)", "Nữ miền Nam - VieNeu - Kể chuyện truyền cảm (Mặc định)", "female", true, "vieneu_onnx"),
        HsAiVoiceOption("piper_ngochuyen", "Ngọc Huyền Pro (Siêu tốc)", "Nữ - Piper - Nhẹ nhàng, review phim & đọc truyện", "female", true, "piper_onnx"),
        HsAiVoiceOption("ngochuyen", "Ngọc Huyền", "Nữ dịu dàng, truyền cảm (Edge TTS)", "female", true, "edge_tts"),
        HsAiVoiceOption("anhkhoi", "Anh Khôi", "Nam miền Bắc - Sáng rõ, trẻ trung", "male", true, "edge_tts"),
        HsAiVoiceOption("piper_ngocngan", "Nguyễn Ngọc Ngạn (Siêu tốc)", "Nam - Piper - Đọc truyện kinh dị, kể chuyện truyền cảm", "male", true, "piper_onnx"),
        HsAiVoiceOption("piper_minhkhang", "Minh Khang (Siêu tốc)", "Nam - Piper - Tự nhiên, thuyết minh phim tài liệu", "male", true, "piper_onnx"),
        HsAiVoiceOption("piper_manhdung", "Mạnh Dũng (Siêu tốc)", "Nam - Piper - Mạnh mẽ, phim hành động & kiếm hiệp", "male", true, "piper_onnx"),
        HsAiVoiceOption("vieneu_thuydung", "Thùy Dung (Miền Nam)", "Nữ miền Nam - VieNeu - Phong cách tin tức", "female", true, "vieneu_onnx"),
        HsAiVoiceOption("vieneu_trucly", "Trúc Ly (Miền Bắc)", "Nữ miền Bắc - VieNeu - Phong cách tự nhiên", "female", true, "vieneu_onnx"),
        HsAiVoiceOption("clone_c2fbbcdf", "Khang", "Giọng Nam Clone mặc định", "male", false, "local_gpu_f5"),
        HsAiVoiceOption("clone_f1de6509", "Miu", "Giọng Nữ Clone mặc định", "female", false, "local_gpu_f5"),
    )

    fun sanitizeVoiceId(voiceId: String?): String {
        val clean = voiceId?.trim().orEmpty()
        if (clean.isEmpty()) {
            return HsAiDubPreferences.DEFAULT_VOICE_ID
        }
        if (clean.equals(AUTO_MULTI_VOICE_ID, ignoreCase = true)) {
            return AUTO_MULTI_VOICE_ID
        }
        return clean
    }
}
