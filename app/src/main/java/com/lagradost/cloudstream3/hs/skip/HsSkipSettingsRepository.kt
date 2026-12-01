package com.lagradost.cloudstream3.hs.skip

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.lagradost.cloudstream3.hs.auth.HsAuthManager
import com.lagradost.cloudstream3.hs.providers.HsBuiltInProviderIdentity
import com.lagradost.cloudstream3.hs.supabase.HsSupabaseClient
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.getLoadResponseIdFromUrl
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

data class HsSkipSettings(
    val movieId: String,
    val movieName: String,
    val skipIntroStartSeconds: Int = 0,
    val skipIntroDurationSeconds: Int = 0,
    val skipAdDurationSeconds: Int = 0,
    val autoSkipIntroEnabled: Boolean = true,
    val isCommunitySuggestion: Boolean = false,
) {
    val hasIntro: Boolean get() = skipIntroDurationSeconds > skipIntroStartSeconds
    val hasAdSkip: Boolean get() = skipAdDurationSeconds > 0
}

object HsSkipSettingsRepository {
    private const val PREFS = "hs_skip_settings"
    private const val FIRESTORE_MIGRATED_PREFIX = "firestore_skip_migrated_"
    private const val COMMUNITY_CACHE_TTL_MS = 30 * 60 * 1_000L

    private data class CachedCommunitySkip(
        val settings: HsSkipSettings?,
        val fetchedAtMs: Long,
    )

    private lateinit var appContext: Context
    private val firestore by lazy { FirebaseFirestore.getInstance() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val communityCache = ConcurrentHashMap<String, CachedCommunitySkip>()

    fun init(context: Context) {
        appContext = context.applicationContext
        FirebaseAuth.getInstance().addAuthStateListener { syncAccountSettings() }
        syncAccountSettings()
    }

    /** Promote legacy Firestore settings once per account so Google/email and paired devices share Supabase data. */
    fun syncAccountSettings() {
        val ownerUid = HsSupabaseClient.signedInOwnerUid() ?: return
        if (!::appContext.isInitialized) return
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val migratedKey = FIRESTORE_MIGRATED_PREFIX + ownerUid
        if (prefs.getBoolean(migratedKey, false)) return

        firestore.collection("users").document(ownerUid).collection("skip_settings").get()
            .addOnSuccessListener { snapshot ->
                scope.launch {
                    snapshot.documents.forEach { document ->
                        document.data?.toSettings()?.let { settings ->
                            saveLocal(settings)
                            HsSupabaseClient.upsertSkipSettings(
                                settings.toSupabaseMap(ownerUid)
                            )
                        }
                    }
                    prefs.edit().putBoolean(migratedKey, true).apply()
                }
            }
    }

    internal fun chooseEffectiveSkipSettings(
        personal: HsSkipSettings?,
        community: HsSkipSettings?,
    ): HsSkipSettings? = personal ?: community

    fun mediaId(meta: ResultEpisode): String {
        val payload = runCatching { JSONObject(meta.data) }.getOrNull()
        val providerId = payload?.optString("providerId")?.takeIf(String::isNotBlank)
            ?: meta.apiName
        val settingsId = payload?.optString("settingsId")?.takeIf(String::isNotBlank)
            ?: payload?.optString("mediaId")?.takeIf(String::isNotBlank)
            ?: meta.parentId.toString()
        return "$providerId|$settingsId"
    }

    fun mediaId(providerName: String, url: String): String? {
        if (providerName.isBlank() || url.isBlank()) return null
        val builtInProviderId = HsBuiltInProviderIdentity.providerId(providerName)
        val providerId = builtInProviderId ?: providerName
        val settingsId = if (builtInProviderId != null) {
            url.substringBefore('?').trimEnd('/').substringAfterLast('/')
                .takeIf(String::isNotBlank) ?: return null
        } else {
            getLoadResponseIdFromUrl(url, providerName).toString()
        }
        return "$providerId|$settingsId"
    }

    fun load(movieId: String, callback: (HsSkipSettings?) -> Unit) {
        val local = local(movieId)
        local?.let(callback)
        if (HsSupabaseClient.signedInOwnerUid() != null) {
            scope.launch {
                val rows = HsSupabaseClient.fetchSkipSettings(movieId)
                if (rows == null) {
                    loadFromFirestoreOrCommunity(
                        movieId = movieId,
                        ownerUid = HsAuthManager.currentHistoryOwnerUid(),
                        local = local,
                        callback = callback,
                    )
                    return@launch
                }
                val settings = rows.optJSONObject(0)?.toSettings()
                if (settings == null) {
                    loadFromFirestoreOrCommunity(
                        movieId = movieId,
                        ownerUid = HsAuthManager.currentHistoryOwnerUid(),
                        local = local,
                        callback = callback,
                        promoteToSupabase = true,
                    )
                } else {
                    saveLocal(settings)
                    deliver(callback, settings)
                }
            }
            return
        }
        val ownerUid = HsAuthManager.currentHistoryOwnerUid()
        if (ownerUid == null) {
            if (local == null) {
                scope.launch {
                    deliver(callback, fetchCommunitySuggestion(movieId))
                }
            }
            return
        }
        val device = HsAuthManager.currentPairingDeviceCredentials()
        if (device != null) {
            scope.launch {
                val rows = HsSupabaseClient.fetchSkipSettingsForDevice(
                    device.deviceId,
                    device.deviceSecret,
                    movieId,
                )
                if (rows == null) {
                    loadFromFirestoreOrCommunity(movieId, ownerUid, local, callback)
                    return@launch
                }
                val settings = rows.optJSONObject(0)?.toSettings()
                if (settings == null) {
                    loadFromFirestoreOrCommunity(
                        movieId = movieId,
                        ownerUid = HsAuthManager.currentHistoryOwnerUid(),
                        local = local,
                        callback = callback,
                        promoteToSupabase = true,
                    )
                } else {
                    saveLocal(settings)
                    deliver(callback, settings)
                }
            }
            return
        }
        loadFromFirestoreOrCommunity(movieId, ownerUid, local, callback)
    }

    fun loadLatest(movieId: String, callback: (HsSkipSettings?) -> Unit) {
        val local = local(movieId)
        if (HsSupabaseClient.signedInOwnerUid() != null) {
            scope.launch {
                val rows = HsSupabaseClient.fetchSkipSettings(movieId)
                if (rows == null) {
                    loadFromFirestoreOrCommunity(movieId, HsAuthManager.currentHistoryOwnerUid(), local, callback)
                    return@launch
                }
                val settings = rows.optJSONObject(0)?.toSettings()
                if (settings != null) {
                    saveLocal(settings)
                    deliver(callback, settings)
                } else {
                    val effective = chooseEffectiveSkipSettings(local, fetchCommunitySuggestion(movieId))
                    deliver(callback, effective)
                }
            }
            return
        }
        val ownerUid = HsAuthManager.currentHistoryOwnerUid()
        if (ownerUid == null) {
            if (local != null) {
                deliver(callback, local)
            } else {
                scope.launch {
                    deliver(callback, fetchCommunitySuggestion(movieId))
                }
            }
            return
        }
        val device = HsAuthManager.currentPairingDeviceCredentials()
        if (device != null) {
            scope.launch {
                val rows = HsSupabaseClient.fetchSkipSettingsForDevice(
                    device.deviceId,
                    device.deviceSecret,
                    movieId,
                )
                if (rows == null) {
                    loadFromFirestoreOrCommunity(movieId, ownerUid, local, callback)
                    return@launch
                }
                val settings = rows.optJSONObject(0)?.toSettings()
                if (settings != null) {
                    saveLocal(settings)
                    deliver(callback, settings)
                } else {
                    val effective = chooseEffectiveSkipSettings(local, fetchCommunitySuggestion(movieId))
                    deliver(callback, effective)
                }
            }
            return
        }
        loadFromFirestoreOrCommunity(movieId, ownerUid, local, callback)
    }

    fun save(settings: HsSkipSettings, callback: ((Result<Unit>) -> Unit)? = null) {
        val personal = settings.copy(isCommunitySuggestion = false)
        saveLocal(personal)
        val supabaseOwner = HsSupabaseClient.signedInOwnerUid()
        if (supabaseOwner != null) {
            scope.launch {
                val success = HsSupabaseClient.upsertSkipSettings(
                    personal.toSupabaseMap(supabaseOwner)
                )
                if (success) deliver(callback, Result.success(Unit))
                else saveToFirestore(personal, supabaseOwner, callback)
            }
            return
        }
        val ownerUid = HsAuthManager.currentHistoryOwnerUid()
        if (ownerUid == null) {
            callback?.invoke(Result.success(Unit))
            return
        }
        val device = HsAuthManager.currentPairingDeviceCredentials()
        if (device != null) {
            scope.launch {
                val success = HsSupabaseClient.upsertSkipSettingsForDevice(
                    device.deviceId,
                    device.deviceSecret,
                    personal.toSupabaseMap(ownerUid),
                )
                if (success) deliver(callback, Result.success(Unit))
                else deliver(callback, Result.failure(IllegalStateException("Không đồng bộ được cài đặt phim")))
            }
            return
        }
        saveToFirestore(personal, ownerUid, callback)
    }

    private suspend fun fetchCommunitySuggestion(movieId: String): HsSkipSettings? {
        val now = System.currentTimeMillis()
        communityCache[movieId]
            ?.takeIf { now - it.fetchedAtMs < COMMUNITY_CACHE_TTL_MS }
            ?.let { return it.settings }

        val json = HsSupabaseClient.fetchCommunitySkipSettings(movieId)
        val suggestion = json?.let { obj ->
            val start = obj.optInt("intro_start_seconds", 0).coerceAtLeast(0)
            val end = obj.optInt("intro_end_seconds", 0).coerceAtLeast(0)
            if (end > start) {
                HsSkipSettings(
                    movieId = movieId,
                    movieName = "",
                    skipIntroStartSeconds = start,
                    skipIntroDurationSeconds = end,
                    skipAdDurationSeconds = 0,
                    autoSkipIntroEnabled = true,
                    isCommunitySuggestion = true,
                )
            } else {
                null
            }
        }
        if (communityCache.size > 256) communityCache.clear()
        communityCache[movieId] = CachedCommunitySkip(suggestion, now)
        return suggestion
    }

    private fun local(movieId: String): HsSkipSettings? {
        if (!::appContext.isInitialized) return null
        val preferences = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = preferences.getString(localKey(movieId), null)
            ?: preferences.getString(movieId, null)
            ?: return null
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
        if (!::appContext.isInitialized || settings.isCommunitySuggestion) return
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(localKey(settings.movieId), JSONObject(settings.toMap()).toString())
            .apply()
    }

    private fun Map<String, Any>.toSettings(): HsSkipSettings? {
        val movieId = (this["movieId"] ?: this["movie_id"])
            ?.toString()?.takeIf(String::isNotBlank) ?: return null
        return HsSkipSettings(
            movieId = movieId,
            movieName = (this["movieName"] ?: this["movie_name"])?.toString().orEmpty(),
            skipIntroStartSeconds = ((this["skipIntroStartSeconds"]
                ?: this["intro_start_seconds"]) as? Number)?.toInt() ?: 0,
            skipIntroDurationSeconds = ((this["skipIntroDurationSeconds"]
                ?: this["intro_end_seconds"]) as? Number)?.toInt() ?: 0,
            skipAdDurationSeconds = ((this["skipAdDurationSeconds"]
                ?: this["ad_skip_seconds"]) as? Number)?.toInt() ?: 0,
            autoSkipIntroEnabled = (this["autoSkipIntroEnabled"]
                ?: this["auto_skip_intro_enabled"]) as? Boolean ?: true,
        )
    }

    private fun JSONObject.toSettings(): HsSkipSettings? {
        val movieId = optString("movie_id").takeIf(String::isNotBlank) ?: return null
        return HsSkipSettings(
            movieId = movieId,
            movieName = optString("movie_name"),
            skipIntroStartSeconds = optInt("intro_start_seconds"),
            skipIntroDurationSeconds = optInt("intro_end_seconds"),
            skipAdDurationSeconds = optInt("ad_skip_seconds"),
            autoSkipIntroEnabled = optBoolean("auto_skip_intro_enabled", true),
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

    private fun HsSkipSettings.toSupabaseMap(ownerUid: String): Map<String, Any> = mapOf(
        "owner_id" to ownerUid,
        "movie_id" to movieId,
        "movie_name" to movieName,
        "intro_start_seconds" to skipIntroStartSeconds,
        "intro_end_seconds" to skipIntroDurationSeconds,
        "ad_skip_seconds" to skipAdDurationSeconds,
        "auto_skip_intro_enabled" to autoSkipIntroEnabled,
    )

    private fun loadFromFirestoreOrCommunity(
        movieId: String,
        ownerUid: String?,
        local: HsSkipSettings?,
        callback: (HsSkipSettings?) -> Unit,
        promoteToSupabase: Boolean = false,
    ) {
        if (ownerUid == null) {
            scope.launch {
                deliver(callback, chooseEffectiveSkipSettings(local, fetchCommunitySuggestion(movieId)))
            }
            return
        }
        firestore.collection("users").document(ownerUid)
            .collection("skip_settings").document(safeDocumentId(movieId)).get()
            .addOnSuccessListener { snapshot ->
                val settings = snapshot.data?.toSettings()
                if (settings != null) {
                    saveLocal(settings)
                    if (promoteToSupabase) {
                        scope.launch {
                            HsSupabaseClient.upsertSkipSettings(
                                settings.toSupabaseMap(ownerUid)
                            )
                        }
                    }
                    deliver(callback, settings)
                } else {
                    scope.launch {
                        deliver(callback, chooseEffectiveSkipSettings(local, fetchCommunitySuggestion(movieId)))
                    }
                }
            }
            .addOnFailureListener {
                scope.launch {
                    deliver(callback, chooseEffectiveSkipSettings(local, fetchCommunitySuggestion(movieId)))
                }
            }
    }

    private fun saveToFirestore(
        settings: HsSkipSettings,
        ownerUid: String,
        callback: ((Result<Unit>) -> Unit)?,
    ) {
        firestore.collection("users").document(ownerUid)
            .collection("skip_settings").document(safeDocumentId(settings.movieId))
            .set(settings.toMap(), SetOptions.merge())
            .addOnSuccessListener { callback?.invoke(Result.success(Unit)) }
            .addOnFailureListener { callback?.invoke(Result.failure(it)) }
    }

    private fun localKey(movieId: String): String {
        val owner = HsSupabaseClient.signedInOwnerUid()
            ?: HsAuthManager.currentHistoryOwnerUid()?.let { "linked:$it" }
            ?: "app-default"
        return "$owner|$movieId"
    }

    private fun <T> deliver(callback: ((T) -> Unit)?, value: T) {
        if (callback == null) return
        if (Looper.myLooper() == Looper.getMainLooper()) callback(value)
        else mainHandler.post { callback(value) }
    }

    private fun safeDocumentId(movieId: String): String =
        movieId.replace("/", "_").replace("|", "_").take(256)
}
