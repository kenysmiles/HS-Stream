package com.lagradost.cloudstream3.hs.skip

import android.content.Context
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.lagradost.cloudstream3.hs.auth.HsAuthManager
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import org.json.JSONObject

data class HsSkipSettings(
    val movieId: String,
    val movieName: String,
    val skipIntroStartSeconds: Int = 0,
    val skipIntroDurationSeconds: Int = 0,
    val skipAdDurationSeconds: Int = 0,
    val autoSkipIntroEnabled: Boolean = true,
) {
    val hasIntro: Boolean get() = skipIntroDurationSeconds > skipIntroStartSeconds
    val hasAdSkip: Boolean get() = skipAdDurationSeconds > 0
}

object HsSkipSettingsRepository {
    private const val PREFS = "hs_skip_settings"
    private lateinit var appContext: Context
    private val firestore by lazy { FirebaseFirestore.getInstance() }

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun mediaId(meta: ResultEpisode): String {
        val payload = runCatching { JSONObject(meta.data) }.getOrNull()
        return payload?.optString("mediaId")?.takeIf(String::isNotBlank)
            ?: meta.parentId.toString()
    }

    fun load(movieId: String, callback: (HsSkipSettings?) -> Unit) {
        local(movieId)?.let(callback)
        val ownerUid = HsAuthManager.currentHistoryOwnerUid()
        if (ownerUid == null) {
            if (local(movieId) == null) callback(null)
            return
        }
        firestore.collection("users").document(ownerUid)
            .collection("skip_settings").document(safeDocumentId(movieId)).get()
            .addOnSuccessListener { snapshot ->
                val settings = snapshot.data?.toSettings()
                if (settings != null) saveLocal(settings)
                callback(settings ?: local(movieId))
            }
            .addOnFailureListener { callback(local(movieId)) }
    }

    fun save(settings: HsSkipSettings, callback: ((Result<Unit>) -> Unit)? = null) {
        saveLocal(settings)
        val ownerUid = HsAuthManager.currentHistoryOwnerUid()
        if (ownerUid == null) {
            callback?.invoke(Result.success(Unit))
            return
        }
        firestore.collection("users").document(ownerUid)
            .collection("skip_settings").document(safeDocumentId(settings.movieId))
            .set(settings.toMap(), SetOptions.merge())
            .addOnSuccessListener { callback?.invoke(Result.success(Unit)) }
            .addOnFailureListener { callback?.invoke(Result.failure(it)) }
    }

    private fun local(movieId: String): HsSkipSettings? {
        if (!::appContext.isInitialized) return null
        val raw = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(movieId, null) ?: return null
        return runCatching {
            val json = JSONObject(raw)
            HsSkipSettings(
                movieId = json.optString("movieId", movieId),
                movieName = json.optString("movieName"),
                skipIntroStartSeconds = json.optInt("skipIntroStartSeconds"),
                skipIntroDurationSeconds = json.optInt("skipIntroDurationSeconds"),
                skipAdDurationSeconds = json.optInt("skipAdDurationSeconds"),
                autoSkipIntroEnabled = json.optBoolean("autoSkipIntroEnabled", true),
            )
        }.getOrNull()
    }

    private fun saveLocal(settings: HsSkipSettings) {
        if (!::appContext.isInitialized) return
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(settings.movieId, JSONObject(settings.toMap()).toString())
            .apply()
    }

    private fun Map<String, Any>.toSettings(): HsSkipSettings? {
        val movieId = this["movieId"]?.toString()?.takeIf(String::isNotBlank) ?: return null
        return HsSkipSettings(
            movieId = movieId,
            movieName = this["movieName"]?.toString().orEmpty(),
            skipIntroStartSeconds = (this["skipIntroStartSeconds"] as? Number)?.toInt() ?: 0,
            skipIntroDurationSeconds = (this["skipIntroDurationSeconds"] as? Number)?.toInt() ?: 0,
            skipAdDurationSeconds = (this["skipAdDurationSeconds"] as? Number)?.toInt() ?: 0,
            autoSkipIntroEnabled = this["autoSkipIntroEnabled"] as? Boolean ?: true,
        )
    }

    private fun HsSkipSettings.toMap(): Map<String, Any> = mapOf(
        "movieId" to movieId,
        "movieName" to movieName,
        "skipIntroStartSeconds" to skipIntroStartSeconds,
        "skipIntroDurationSeconds" to skipIntroDurationSeconds,
        "skipAdDurationSeconds" to skipAdDurationSeconds,
        "autoSkipIntroEnabled" to autoSkipIntroEnabled,
    )

    // Same document ID transformation as the Flutter release.
    private fun safeDocumentId(movieId: String): String = movieId
        .replace('/', '_')
        .replace('\\', '_')
}
