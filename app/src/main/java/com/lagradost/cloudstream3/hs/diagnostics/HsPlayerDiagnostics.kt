package com.lagradost.cloudstream3.hs.diagnostics

import android.app.ActivityManager
import android.content.Context
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.PlaybackException
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.hs.HsDeviceProfile
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

object HsPlayerDiagnostics {
    private val processStartedAtMs = SystemClock.elapsedRealtime()
    private val firstActivityReadyMs = AtomicLong(0L)
    private val bufferingCount = AtomicInteger(0)
    private val droppedFrames = AtomicLong(0L)
    private val processedFrames = AtomicLong(0L)

    @Volatile
    private var activeVideoDecoder: String = "Chưa phát video"

    @Volatile
    private var lastPlaybackFailure: String? = null

    fun recordNoLinks(provider: String?) {
        recordFailure(provider, "Không lấy được liên kết phát", null)
    }

    fun recordPlaybackFailure(provider: String?, url: String?, error: Throwable) {
        val mediaError = error as? PlaybackException
        val reason = when (mediaError?.errorCode ?: 0) {
            in 2000..2999 -> "Không tải được dữ liệu video"
            in 3000..3999 -> "Playlist hoặc định dạng video không hợp lệ"
            in 4000..4999 -> "Không giải mã được video"
            else -> "Lỗi trình phát"
        }
        val detail = mediaError?.errorCodeName ?: error.javaClass.simpleName
        recordFailure(provider, "$reason ($detail)", url?.toHttpUrlOrNull()?.host)
    }

    private fun recordFailure(provider: String?, reason: String, host: String?) {
        // Reports do not include request URLs, headers or exception messages.
        val source = provider?.filter { it.isLetterOrDigit() || it in " -_." }?.take(80)
        lastPlaybackFailure = listOfNotNull(source, host, reason).joinToString(" · ")
        Log.w("HsPlayerDiagnostics", lastPlaybackFailure.orEmpty())
    }

    fun markActivityReady() {
        firstActivityReadyMs.compareAndSet(0L, SystemClock.elapsedRealtime())
    }

    fun recordBuffering() = Unit.also { bufferingCount.incrementAndGet() }

    fun recordDroppedFrames(count: Int) {
        droppedFrames.addAndGet(count.coerceAtLeast(0).toLong())
    }

    fun recordProcessedFrames(count: Int) {
        processedFrames.addAndGet(count.coerceAtLeast(0).toLong())
    }

    fun recordVideoDecoder(name: String) {
        activeVideoDecoder = name
    }

    fun report(context: Context): String {
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val memory = ActivityManager.MemoryInfo().also(activityManager::getMemoryInfo)
        val pssMb = Debug.getPss() / 1024
        val dropped = droppedFrames.get()
        val processed = processedFrames.get()
        val denominator = (processed + dropped).coerceAtLeast(1L)
        val droppedPercent = dropped * 100.0 / denominator
        val readyAt = firstActivityReadyMs.get()
        val startup = if (readyAt > 0L) readyAt - processStartedAtMs else 0L

        val hardwareCodecs = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos
                .asSequence()
                .filterNot(MediaCodecInfo::isEncoder)
                .filter { info ->
                    info.supportedTypes.any { type ->
                        type.equals("video/avc", true) || type.equals("video/hevc", true)
                    }
                }
                .filter { info -> Build.VERSION.SDK_INT < 29 || info.isHardwareAccelerated }
                .map(MediaCodecInfo::getName)
                .distinct()
                .take(8)
                .joinToString()
        }.getOrElse { "Không đọc được: ${it.message}" }

        return buildString {
            appendLine("HS Stream - Báo cáo chẩn đoán")
            appendLine("Lỗi phát gần nhất: ${lastPlaybackFailure ?: "Chưa ghi nhận"}")
            appendLine("Phiên bản: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
            appendLine("Biến thể Q10 Lite: ${BuildConfig.Q10_LITE}")
            appendLine("Tối ưu thiết bị 32-bit / RAM thấp: ${HsDeviceProfile.isLowResourceDevice(context)}")
            appendLine("Thiết bị: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
            appendLine("ABI: ${Build.SUPPORTED_ABIS.joinToString()}")
            appendLine("Khởi tạo Activity: $startup ms")
            appendLine("PSS tiến trình: $pssMb MB")
            appendLine("RAM khả dụng: ${memory.availMem / 1024 / 1024} MB / ${memory.totalMem / 1024 / 1024} MB")
            appendLine("Bộ nhớ thấp: ${memory.lowMemory}")
            appendLine("Decoder đang dùng: $activeVideoDecoder")
            appendLine("Số lần buffering: ${bufferingCount.get()}")
            appendLine("Dropped frames: $dropped (${String.format("%.3f", droppedPercent)}%)")
            appendLine("Hardware AVC/HEVC decoder: $hardwareCodecs")
        }
    }
}
