package com.lagradost.cloudstream3.hs.aidub

enum class HsAiSourceMode(val wireValue: String, val label: String) {
    AUTO("auto", "Tự động (Ưu tiên Sub -> OCR -> Âm thanh)"),
    SUB("sub", "Dùng phụ đề có sẵn trên nguồn phim"),
    FILE("file", "Nạp file phụ đề rời (.srt / .vtt / .ass)"),
    OCR("ocr", "Quét chữ Vietsub trên màn hình (OCR)"),
    AUDIO("audio", "AI nghe âm thanh video để dịch");

    companion object {
        fun fromWire(value: String?): HsAiSourceMode {
            val clean = value?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.wireValue == clean } ?: AUTO
        }
    }
}

data class HsAiVoiceOption(
    val id: String,
    val label: String,
    val description: String = "",
    val gender: String = "",
    val isBuiltin: Boolean = false,
)

data class HsAiHubConfig(
    val voices: List<HsAiVoiceOption>,
    val multiMaleVoice: String,
    val multiFemaleVoice: String,
)

data class HsAiMovieSettings(
    val dubEnabled: Boolean = false,
    val subVisible: Boolean = false,
    val keepBgmSfx: Boolean = true,
    val originalVolumePercent: Int = 25,
    val neonText: Boolean = true,
    val maskHardsubBox: Boolean = true,
    val voiceId: String = "",
    val sourceMode: HsAiSourceMode = HsAiSourceMode.AUTO,
    val selectedTrackUrl: String = "",
    val customFileUri: String = "",
    val customFileName: String = "",
    val syncDelayMs: Long = 0L,
) {
    val isActive: Boolean
        get() = dubEnabled || subVisible

    val originalVolumeFraction: Float
        get() = (originalVolumePercent.coerceIn(0, 100)) / 100f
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
    val subtitles: List<HsAiSubtitleCue> = emptyList(),
)

object HsAiDefaultVoices {
    val builtinList = listOf(
        HsAiVoiceOption("auto_multi", "🎭 Tự động Đa giọng (Nam & Nữ)", "Phân vai Nam/Nữ tự nhiên", "multi", true),
        HsAiVoiceOption("clone_0174ce5a", "🔥 Khang (Nam - Truyền cảm)", "Giọng nam clone HF Space", "male", false),
        HsAiVoiceOption("clone_a8ea9e88", "🌸 Lily (Nữ - Tự nhiên)", "Giọng nữ clone HF Space", "female", false),
        HsAiVoiceOption("clone_seed_dantruyen", "📖 Dẫn Truyện (Nam trầm)", "Kể chuyện / review phim", "male", false),
        HsAiVoiceOption("clone_f1de6509", "🎀 Miu (Nữ trẻ)", "Nhân vật nữ trẻ trung", "female", false),
        HsAiVoiceOption("ngochuyen", "🎙️ Ngọc Huyền (Nữ chuẩn)", "Edge TTS tốc độ cao", "female", true),
        HsAiVoiceOption("namtram", "🎙️ Nam Trầm (Nam chuẩn)", "Edge TTS trầm ấm", "male", true),
        HsAiVoiceOption("cophong", "⚔️ Cổ Phong (Tiên hiệp)", "Hợp phim kiếm hiệp / 3D", "male", true),
    )

    fun withAutoMulti(serverVoices: List<HsAiVoiceOption>): List<HsAiVoiceOption> {
        val out = mutableListOf(builtinList.first())
        serverVoices.forEach { v ->
            if (v.id.isNotBlank() && out.none { it.id == v.id }) {
                out += v
            }
        }
        return out
    }
}

