package com.lagradost.cloudstream3.hs.supabase

import com.google.firebase.auth.FirebaseAuth
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.hs.auth.HsAuthManager
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

/**
 * Minimal Supabase Data API client. Real HS Stream accounts use their Firebase ID token.
 * Paired devices use a random local device id + secret and can only call the restricted RPCs.
 */
object HsSupabaseClient {
    private val movieEpisodeTextMutex = Mutex()
    private val movieEpisodeTextCache = ConcurrentHashMap<String, MovieEpisodeTextCache>()

    val isConfigured: Boolean
        get() = BuildConfig.SUPABASE_URL.isNotBlank() &&
            BuildConfig.SUPABASE_PUBLISHABLE_KEY.isNotBlank()

    fun signedInOwnerUid(): String? = HsAuthManager.currentSignedInAccountUid()

    suspend fun fetchProviderDomains(providerId: String): List<String> = runCatching {
        val headers = publicHeaders() ?: return@runCatching emptyList()
        val encodedProviderId = URLEncoder.encode(providerId, Charsets.UTF_8.name())
        val response = app.get(
            "${BuildConfig.SUPABASE_URL}/rest/v1/hs_provider_domains" +
                "?provider_id=eq.$encodedProviderId&select=domains&limit=1",
            headers = headers + mapOf("Accept" to "application/json"),
            timeout = 5,
        )
        if (!response.isSuccessful) return@runCatching emptyList()
        val domains = JSONArray(response.text)
            .optJSONObject(0)
            ?.optJSONArray("domains")
            ?: return@runCatching emptyList()
        buildList {
            repeat(domains.length()) { index ->
                domains.optString(index).takeIf(String::isNotBlank)?.let(::add)
            }
        }
    }.getOrDefault(emptyList())

    suspend fun fetchMovieEpisodeTexts(source: String): Map<String, String> {
        val normalizedSource = source.trim().lowercase()
        if (normalizedSource.isBlank()) return emptyMap()
        val now = System.currentTimeMillis()
        movieEpisodeTextCache[normalizedSource]
            ?.takeIf { now - it.cachedAtMs < MOVIE_EPISODE_TEXT_TTL_MS }
            ?.let { return it.values }

        return movieEpisodeTextMutex.withLock {
            val lockedNow = System.currentTimeMillis()
            movieEpisodeTextCache[normalizedSource]
                ?.takeIf { lockedNow - it.cachedAtMs < MOVIE_EPISODE_TEXT_TTL_MS }
                ?.let { return@withLock it.values }

            val values = fetchMovieEpisodeTextsFromApi(normalizedSource)
            movieEpisodeTextCache[normalizedSource] = MovieEpisodeTextCache(
                values = values,
                cachedAtMs = lockedNow,
            )
            values
        }
    }

    suspend fun createPairingCode(deviceId: String, deviceSecret: String): Result<String> =
        rpc(
            function = "hs_create_pairing_code",
            body = mapOf("p_device_id" to deviceId, "p_device_secret" to deviceSecret),
        ).mapCatching { raw ->
            scalarString(raw)?.takeIf { it.length == 6 && it.all(Char::isDigit) }
                ?: error("Supabase không trả về mã ghép hợp lệ")
        }

    suspend fun pollPairingCode(
        code: String,
        deviceId: String,
        deviceSecret: String,
    ): String? = rpc(
        function = "hs_poll_pairing_code",
        body = mapOf(
            "p_code" to code,
            "p_device_id" to deviceId,
            "p_device_secret" to deviceSecret,
        ),
    ).getOrNull()?.let(::scalarString)

    suspend fun approvePairingCode(code: String): Result<Unit> = runCatching {
        val headers = publicHeaders() ?: error("Chưa cấu hình Supabase")
        val firebaseToken = firebaseIdToken()
            ?: error("Phiên đăng nhập HS Stream đã hết hạn. Hãy đăng nhập lại.")
        val response = app.post(
            "${BuildConfig.SUPABASE_URL}/functions/v1/hs-approve-pairing",
            headers = headers + mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
            ),
            json = mapOf(
                "code" to code,
                // Deliberately kept out of Authorization: Supabase's gateway must not try to
                // validate a Firebase token with Supabase signing keys before our handler runs.
                "firebase_token" to firebaseToken,
            ),
        )
        if (!response.isSuccessful) {
            val message = runCatching {
                JSONObject(response.text).optString("message").takeIf(String::isNotBlank)
            }.getOrNull()
            error(message ?: "Không xác nhận được mã ghép (${response.okhttpResponse.code})")
        }
    }

    suspend fun unlinkDevice(deviceId: String, deviceSecret: String): Boolean = rpc(
        function = "hs_unlink_device",
        body = mapOf("p_device_id" to deviceId, "p_device_secret" to deviceSecret),
    ).isSuccess

    suspend fun upsertHistory(row: Map<String, Any?>): Boolean =
        accountSync(
            action = "history_upsert",
            body = mapOf("row" to row),
        ).isSuccess

    suspend fun fetchHistory(): JSONArray? = accountSync(
        action = "history_fetch",
    ).getOrNull()?.optJSONArray("rows")

    suspend fun deleteHistory(
        stableKey: String? = null,
        parentId: Int? = null,
        mediaId: String? = null,
        clearAll: Boolean = false,
    ): Boolean = accountSync(
        action = "history_delete",
        body = buildMap {
            stableKey?.let { put("stable_key", it) }
            parentId?.let { put("parent_id", it) }
            mediaId?.let { put("media_id", it) }
            if (clearAll) put("clear_all", true)
        },
    ).isSuccess

    suspend fun upsertHistoryForDevice(
        deviceId: String,
        deviceSecret: String,
        row: Map<String, Any?>,
    ): Boolean = rpc(
        function = "hs_device_upsert_history",
        body = mapOf(
            "p_device_id" to deviceId,
            "p_device_secret" to deviceSecret,
            "p_row" to row,
        ),
    ).isSuccess

    suspend fun deleteHistoryForDevice(
        deviceId: String,
        deviceSecret: String,
        stableKey: String? = null,
        parentId: Int? = null,
        mediaId: String? = null,
        clearAll: Boolean = false,
    ): Boolean = rpc(
        function = "hs_device_delete_history",
        body = buildMap {
            put("p_device_id", deviceId)
            put("p_device_secret", deviceSecret)
            stableKey?.let { put("p_stable_key", it) }
            parentId?.let { put("p_parent_id", it) }
            mediaId?.let { put("p_media_id", it) }
            if (clearAll) put("p_clear_all", true)
        },
    ).isSuccess

    suspend fun fetchHistoryForDevice(deviceId: String, deviceSecret: String): JSONArray? =
        rpc(
            function = "hs_device_fetch_history",
            body = mapOf("p_device_id" to deviceId, "p_device_secret" to deviceSecret),
        ).getOrNull()?.let(::jsonArray)

    suspend fun upsertSkipSettings(row: Map<String, Any?>): Boolean =
        accountSync(
            action = "skip_upsert",
            body = mapOf("row" to row),
        ).isSuccess

    suspend fun fetchSkipSettings(movieId: String): JSONArray? =
        accountSync(
            action = "skip_fetch",
            body = mapOf("movie_id" to movieId),
        ).getOrNull()?.optJSONArray("rows")

    suspend fun upsertSkipSettingsForDevice(
        deviceId: String,
        deviceSecret: String,
        row: Map<String, Any?>,
    ): Boolean = rpc(
        function = "hs_device_upsert_skip_settings",
        body = mapOf(
            "p_device_id" to deviceId,
            "p_device_secret" to deviceSecret,
            "p_row" to row,
        ),
    ).isSuccess

    suspend fun fetchSkipSettingsForDevice(
        deviceId: String,
        deviceSecret: String,
        movieId: String,
    ): JSONArray? = rpc(
        function = "hs_device_fetch_skip_settings",
        body = mapOf(
            "p_device_id" to deviceId,
            "p_device_secret" to deviceSecret,
            "p_movie_id" to movieId,
        ),
    ).getOrNull()?.let(::jsonArray)

    private suspend fun accountSync(
        action: String,
        body: Map<String, Any?> = emptyMap(),
    ): Result<JSONObject> = runCatching {
        val headers = publicHeaders() ?: error("Chưa cấu hình Supabase")
        val firebaseToken = firebaseIdToken()
            ?: error("Phiên đăng nhập HS Stream đã hết hạn. Hãy đăng nhập lại.")
        val response = app.post(
            "${BuildConfig.SUPABASE_URL}/functions/v1/hs-account-sync",
            headers = headers + mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
            ),
            json = body + mapOf(
                "action" to action,
                // Firebase tokens are verified inside the function. They must not be put in
                // Authorization because the Supabase gateway only accepts Supabase JWTs there.
                "firebase_token" to firebaseToken,
            ),
        )
        if (!response.isSuccessful) {
            val message = runCatching {
                JSONObject(response.text).optString("message").takeIf(String::isNotBlank)
            }.getOrNull()
            error(message ?: "Không đồng bộ được tài khoản (${response.okhttpResponse.code})")
        }
        JSONObject(response.text)
    }

    private suspend fun rpc(
        function: String,
        body: Map<String, Any?>,
    ): Result<String> = runCatching {
        val headers = publicHeaders() ?: error("Chưa cấu hình Supabase")
        val response = app.post(
            "${BuildConfig.SUPABASE_URL}/rest/v1/rpc/$function",
            headers = headers + mapOf(
                "Content-Type" to "application/json",
                "Accept" to "application/json",
            ),
            json = body,
        )
        if (!response.isSuccessful) {
            val message = runCatching {
                JSONObject(response.text).optString("message").takeIf(String::isNotBlank)
            }.getOrNull()
            error(message ?: "Không kết nối được máy chủ (${response.okhttpResponse.code})")
        }
        response.text
    }

    private suspend fun fetchMovieEpisodeTextsFromApi(source: String): Map<String, String> =
        runCatching {
            val headers = publicHeaders() ?: return@runCatching emptyMap()
            val encodedSource = URLEncoder.encode(source, Charsets.UTF_8.name())
            val response = app.get(
                "${BuildConfig.SUPABASE_URL}/rest/v1/movies" +
                    "?source=eq.$encodedSource" +
                    "&ep_text=not.is.null" +
                    "&select=title,ep_text" +
                    "&order=updated_at.desc.nullslast" +
                    "&limit=1000",
                headers = headers + mapOf("Accept" to "application/json"),
                timeout = 7,
            )
            if (!response.isSuccessful) return@runCatching emptyMap()

            val rows = JSONArray(response.text)
            buildMap {
                repeat(rows.length()) { index ->
                    val row = rows.optJSONObject(index) ?: return@repeat
                    val title = row.optString("title").trim()
                    val episodeText = row.optString("ep_text").trim()
                    if (title.isNotBlank() && episodeText.isNotBlank()) {
                        putIfAbsent(title, episodeText)
                    }
                }
            }
        }.getOrDefault(emptyMap())

    private fun publicHeaders(): Map<String, String>? {
        if (!isConfigured) return null
        return mapOf("apikey" to BuildConfig.SUPABASE_PUBLISHABLE_KEY)
    }

    private suspend fun firebaseIdToken(): String? = suspendCancellableCoroutine { continuation ->
        val user = FirebaseAuth.getInstance().currentUser
            ?.takeIf { HsAuthManager.currentSignedInAccountUid() == it.uid }
        if (user == null) {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        user.getIdToken(false)
            .addOnSuccessListener { result ->
                if (continuation.isActive) continuation.resume(result.token)
            }
            .addOnFailureListener {
                if (continuation.isActive) continuation.resume(null)
            }
            .addOnCanceledListener {
                if (continuation.isActive) continuation.resume(null)
            }
    }

    private fun scalarString(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty() || value == "null") return null
        return (runCatching { JSONTokener(value).nextValue() }.getOrNull() as? String)
            ?: value.trim('"').takeIf(String::isNotBlank)
    }

    private fun jsonArray(raw: String): JSONArray? = runCatching {
        when (val parsed = JSONTokener(raw).nextValue()) {
            is JSONArray -> parsed
            is String -> JSONArray(parsed)
            else -> null
        }
    }.getOrNull()

    private data class MovieEpisodeTextCache(
        val values: Map<String, String>,
        val cachedAtMs: Long,
    )

    private const val MOVIE_EPISODE_TEXT_TTL_MS = 15 * 60 * 1_000L
}
