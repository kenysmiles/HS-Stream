package com.lagradost.cloudstream3.hs

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import com.lagradost.cloudstream3.BuildConfig

/**
 * Runtime hardware profile detector so 32-bit ARM (`armeabi-v7a`) and low-RAM projectors/TV boxes
 * automatically receive lightweight ExoPlayer, relay streaming, and AI dubbing limits even when
 * running the `standard` APK flavor (`BuildConfig.Q10_LITE == false`).
 */
object HsDeviceProfile {
    private const val LOW_HEAP_LIMIT_BYTES = 268_435_456L // 256 MB
    private const val LOW_TOTAL_RAM_BYTES = 2_900L * 1024L * 1024L // ~2.83 GB

    @Volatile
    private var cachedLowResource: Boolean? = null

    fun is32BitProcess(): Boolean =
        runCatching { !Process.is64Bit() }.getOrDefault(false)

    fun isLowResourceDevice(context: Context? = null): Boolean {
        cachedLowResource?.let { return it }
        val result = computeLowResource(context)
        if (context != null || result) {
            cachedLowResource = result
        }
        return result
    }

    fun isLightweightPlayerMode(context: Context? = null): Boolean =
        isLowResourceDevice(context)

    private fun computeLowResource(context: Context?): Boolean {
        if (BuildConfig.Q10_LITE) return true
        if (is32BitProcess()) return true
        val maxHeap = runCatching { Runtime.getRuntime().maxMemory() }.getOrDefault(Long.MAX_VALUE)
        if (maxHeap in 1..LOW_HEAP_LIMIT_BYTES) return true
        if (context != null) {
            val appCtx = context.applicationContext ?: context
            val am = runCatching {
                appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            }.getOrNull()
            if (am != null) {
                if (runCatching { am.isLowRamDevice }.getOrDefault(false)) return true
                val info = ActivityManager.MemoryInfo()
                if (runCatching { am.getMemoryInfo(info) }.isSuccess && info.totalMem in 1..LOW_TOTAL_RAM_BYTES) {
                    return true
                }
            }
        }
        return false
    }
}
