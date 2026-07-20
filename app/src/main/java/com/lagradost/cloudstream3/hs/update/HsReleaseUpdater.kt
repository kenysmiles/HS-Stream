package com.lagradost.cloudstream3.hs.update

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.appcompat.app.AlertDialog
import androidx.core.content.FileProvider
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import java.io.File
import java.security.MessageDigest

object HsReleaseUpdater {
    private const val COLLECTION = "app_config"
    private const val DOCUMENT = "android_release"

    fun check(activity: Activity) {
        FirebaseFirestore.getInstance().collection(COLLECTION).document(DOCUMENT).get()
            .addOnSuccessListener { release ->
                if (!release.bool("enabled", true)) return@addOnSuccessListener
                val remoteBuild = release.long("buildNumber") ?: return@addOnSuccessListener
                if (remoteBuild <= BuildConfig.VERSION_CODE) return@addOnSuccessListener
                val artifact = selectArtifact(release) ?: return@addOnSuccessListener
                val notes = release.getString("notes").orEmpty()
                val required = release.bool("required", false)
                activity.runOnUiThread {
                    AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                        .setTitle("Có bản HS Stream ${release.getString("versionName").orEmpty()}")
                        .setMessage(notes.ifBlank { "Bản cập nhật mới đã sẵn sàng." })
                        .setCancelable(!required)
                        .setPositiveButton("Cập nhật") { _, _ ->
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

    private data class Artifact(val url: String, val expectedSha256: String)

    private fun selectArtifact(release: DocumentSnapshot): Artifact? {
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
        return Artifact(url, expected)
    }

    private suspend fun downloadAndInstall(activity: Activity, artifact: Artifact) {
        try {
            val updates = File(activity.cacheDir, "updates").apply { mkdirs() }
            updates.listFiles()?.forEach(File::delete)
            val temp = File.createTempFile("hs-stream-", ".apk.tmp", updates)
            val target = File(updates, "hs-stream-${BuildConfig.VERSION_CODE + 1}.apk")
            app.get(artifact.url).okhttpResponse.body.byteStream().use { input ->
                temp.outputStream().use { output -> input.copyTo(output, 64 * 1024) }
            }
            val normalized = artifact.expectedSha256.removePrefix("sha256-").lowercase()
            check(sha256(temp) == normalized) { "SHA-256 của APK không khớp Firestore" }
            check(temp.renameTo(target)) { "Không thể hoàn tất file cập nhật" }
            val uri = FileProvider.getUriForFile(
                activity,
                BuildConfig.APPLICATION_ID + ".provider",
                target
            )
            activity.runOnUiThread { openInstaller(activity, uri) }
        } catch (error: Throwable) {
            logError(error)
            activity.runOnUiThread {
                android.widget.Toast.makeText(
                    activity,
                    error.message ?: "Không tải được bản cập nhật",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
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
