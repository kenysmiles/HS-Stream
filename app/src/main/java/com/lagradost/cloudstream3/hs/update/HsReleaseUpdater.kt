package com.lagradost.cloudstream3.hs.update

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import okhttp3.Call
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

object HsReleaseUpdater {
    private const val COLLECTION = "app_config"
    private const val DOCUMENT = "android_release"
    private val isDownloading = AtomicBoolean(false)

    fun check(activity: Activity) {
        FirebaseFirestore.getInstance().collection(COLLECTION).document(DOCUMENT).get()
            .addOnSuccessListener { release ->
                if (!release.bool("enabled", true)) return@addOnSuccessListener
                val remoteBuild = release.long("buildNumber") ?: return@addOnSuccessListener
                if (remoteBuild <= BuildConfig.VERSION_CODE) return@addOnSuccessListener
                val versionName = release.getString("versionName").orEmpty()
                val artifact = selectArtifact(release, remoteBuild, versionName) ?: return@addOnSuccessListener
                val notes = release.getString("notes").orEmpty()
                val required = release.bool("required", false)
                activity.runOnUiThread {
                    if (!activity.isAlive()) return@runOnUiThread
                    AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                        .setTitle("Có bản HS Stream $versionName")
                        .setMessage(notes.ifBlank { "Bản cập nhật mới đã sẵn sàng." })
                        .setCancelable(!required)
                        .setPositiveButton("Cập nhật") { _, _ ->
                            if (!isDownloading.compareAndSet(false, true)) {
                                android.widget.Toast.makeText(
                                    activity,
                                    "Đang tải bản cập nhật...",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                                return@setPositiveButton
                            }
                            ioSafe { downloadAndInstall(activity, artifact) }
                        }
                        .apply {
                            if (!required) setNegativeButton("Để sau", null)
                        }
                        .show()
                }
            }
            .addOnFailureListener(::logError)
    }

    private data class Artifact(
        val url: String,
        val expectedSha256: String,
        val buildNumber: Long,
        val versionName: String,
    )

    private fun selectArtifact(
        release: DocumentSnapshot,
        buildNumber: Long,
        versionName: String,
    ): Artifact? {
        val (urlField, hashFields) = when {
            BuildConfig.Q10_LITE -> "armeabiV7aUrl" to listOf("armeabiV7aSha256", "armeabiV7aHash")
            Build.SUPPORTED_ABIS.any { it == "arm64-v8a" } ->
                "arm64Url" to listOf("arm64Sha256", "arm64Hash")
            Build.SUPPORTED_ABIS.any { it == "x86_64" } ->
                "x86_64Url" to listOf("x86_64Sha256", "x86_64Hash")
            Build.SUPPORTED_ABIS.any { it == "armeabi-v7a" } ->
                "armeabiV7aUrl" to listOf("armeabiV7aSha256", "armeabiV7aHash")
            else -> "universalUrl" to listOf("universalSha256", "universalHash")
        }
        val url = release.getString(urlField)
            ?: release.getString("universalUrl")
            ?: return null
        val expected = hashFields.firstNotNullOfOrNull(release::getString)
            ?: release.getString("universalSha256")
            ?: return null
        if (expected.isBlank()) return null
        return Artifact(url, expected, buildNumber, versionName)
    }

    private fun downloadAndInstall(activity: Activity, artifact: Artifact) {
        var progressDialog: AlertDialog? = null
        var progressBar: ProgressBar? = null
        var progressLabel: TextView? = null
        var activeCall: Call? = null
        val cancelled = AtomicBoolean(false)

        try {
            activity.runOnUiThread {
                if (!activity.isAlive()) return@runOnUiThread
                val dp = { v: Int -> (v * activity.resources.displayMetrics.density).toInt() }
                val bar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
                    isIndeterminate = true
                    max = 100
                }
                val label = TextView(activity).apply {
                    text = "Đang kết nối máy chủ tải về..."
                    setPadding(0, dp(10), 0, 0)
                }
                val container = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(24), dp(16), dp(24), dp(8))
                    addView(bar)
                    addView(label)
                }
                progressBar = bar
                progressLabel = label
                progressDialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                    .setTitle("Đang tải HS Stream ${artifact.versionName}".trim())
                    .setView(container)
                    .setCancelable(false)
                    .setNegativeButton("Hủy") { _, _ ->
                        cancelled.set(true)
                        activeCall?.cancel()
                    }
                    .show()
            }

            val updates = File(activity.cacheDir, "updates").apply { mkdirs() }
            updates.listFiles()?.forEach(File::delete)
            val temp = File.createTempFile("hs-stream-", ".apk.tmp", updates)
            val target = File(updates, "hs-stream-${artifact.buildNumber}.apk")

            val downloadClient = app.baseClient.newBuilder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(60, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .callTimeout(0, TimeUnit.SECONDS)
                .build()
            val call = downloadClient.newCall(Request.Builder().url(artifact.url).build())
            activeCall = call

            call.execute().use { response ->
                check(response.isSuccessful) { "Máy chủ trả về mã ${response.code}" }
                val body = response.body
                val totalBytes = body.contentLength()
                body.byteStream().use { input ->
                    temp.outputStream().use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var downloaded = 0L
                        var lastUiUpdate = 0L
                        while (true) {
                            if (cancelled.get()) throw IOException("Đã hủy tải bản cập nhật")
                            val read = input.read(buffer)
                            if (read <= 0) break
                            output.write(buffer, 0, read)
                            downloaded += read
                            val now = System.currentTimeMillis()
                            if (now - lastUiUpdate >= 150L) {
                                lastUiUpdate = now
                                val snapshot = downloaded
                                activity.runOnUiThread {
                                    if (!activity.isAlive()) return@runOnUiThread
                                    if (totalBytes > 0L) {
                                        val pct = ((snapshot * 100L) / totalBytes).toInt().coerceIn(0, 100)
                                        progressBar?.isIndeterminate = false
                                        progressBar?.progress = pct
                                        progressLabel?.text = "Đã tải %.1f / %.1f MB (%d%%)".format(
                                            snapshot / (1024.0 * 1024.0),
                                            totalBytes / (1024.0 * 1024.0),
                                            pct,
                                        )
                                    } else {
                                        progressBar?.isIndeterminate = true
                                        progressLabel?.text = "Đã tải %.1f MB...".format(
                                            snapshot / (1024.0 * 1024.0),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (cancelled.get()) return
            activity.runOnUiThread {
                if (activity.isAlive()) {
                    progressBar?.isIndeterminate = true
                    progressLabel?.text = "Đang kiểm tra chữ ký SHA-256..."
                }
            }
            val normalized = artifact.expectedSha256.removePrefix("sha256-").lowercase()
            check(sha256(temp) == normalized) { "SHA-256 của APK không khớp Firestore" }
            check(temp.renameTo(target)) { "Không thể hoàn tất file cập nhật" }

            val uri = FileProvider.getUriForFile(
                activity,
                BuildConfig.APPLICATION_ID + ".provider",
                target
            )
            activity.runOnUiThread {
                runCatching { progressDialog?.dismiss() }
                if (activity.isAlive()) openInstaller(activity, uri)
            }
        } catch (error: Throwable) {
            logError(error)
            activity.runOnUiThread {
                runCatching { progressDialog?.dismiss() }
                if (!cancelled.get() && activity.isAlive()) {
                    android.widget.Toast.makeText(
                        activity,
                        error.message ?: "Không tải được bản cập nhật",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                }
            }
        } finally {
            isDownloading.set(false)
        }
    }

    private fun openInstaller(activity: Activity, uri: Uri) {
        activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true)
        })
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count <= 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun Activity.isAlive(): Boolean = !isFinishing && !isDestroyed

    private fun DocumentSnapshot.long(field: String): Long? = when (val value = get(field)) {
        is Number -> value.toLong()
        is String -> value.toLongOrNull()
        else -> null
    }

    private fun DocumentSnapshot.bool(field: String, default: Boolean): Boolean =
        when (val value = get(field)) {
            is Boolean -> value
            is String -> value.equals("true", ignoreCase = true)
            else -> default
        }
}
