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
            timeout = 3,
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
        val normalizedSource = source.trim().lowercase().removePrefix("builtin://hs-stream/")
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

    suspend fun createPairingCode(
        deviceId: String,
        deviceSecret: String,
        deviceName: String? = null,
    ): Result<String> {
        val baseBody = mapOf("p_device_id" to deviceId, "p_device_secret" to deviceSecret)
        val result = if (!deviceName.isNullOrBlank()) {
            rpc(
                function = "hs_create_pairing_code",
                body = baseBody + mapOf("p_device_name" to deviceName),
            ).recoverCatching {
                rpc(function = "hs_create_pairing_code", body = baseBody).getOrThrow()
            }
        } else {
            rpc(function = "hs_create_pairing_code", body = baseBody)
        }
        return result.mapCatching { raw ->
            scalarString(raw)?.takeIf { it.length == 6 && it.all(Char::isDigit) }
                ?: error("Supabase không trả về mã ghép hợp lệ")
        }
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
        val response = postWithFirebaseTokenRetry(
            url = "${BuildConfig.SUPABASE_URL}/functions/v1/hs-approve-pairing",
            headers = headers,
            baseBody = mapOf("code" to code),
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

    suspend fun upsertHistory(ownerId: String, row: Map<String, Any?>): Boolean =
        accountSync(
            action = "history_upsert",
            body = mapOf("row" to row),
            expectedOwner = ownerId,
        ).isSuccess

    data class HistorySnapshot(val rows: JSONArray, val complete: Boolean)

    suspend fun fetchHistory(ownerId: String): HistorySnapshot? {
        val rows = JSONArray()
        var cursor: String? = null
        repeat(100) {
            val page = accountSync(
                action = "history_fetch",
                body = buildMap {
                    put("paged", true)
                    cursor?.let { put("after_key", it) }
                },
                expectedOwner = ownerId,
            ).getOrNull() ?: return null
            val pageRows = page.optJSONArray("rows") ?: return null
            for (index in 0 until pageRows.length()) rows.put(pageRows.get(index))

            // Legacy server responses have no indication that all rows were returned.
            if (!page.has("next_cursor")) return HistorySnapshot(rows, complete = false)
            if (page.isNull("next_cursor")) return HistorySnapshot(rows, complete = true)
            val next = page.optString("next_cursor")
            if (next.isBlank() || next == cursor) return HistorySnapshot(rows, complete = false)
            cursor = next
        }
        return HistorySnapshot(rows, complete = false)
    }

    suspend fun deleteHistory(
        ownerId: String,
        stableKey: String? = null,
        parentId: Int? = null,
        mediaId: String? = null,
        clearAll: Boolean = false,
        deletedAt: Long = System.currentTimeMillis(),
    ): Boolean = accountSync(
        action = "history_delete",
        expectedOwner = ownerId,
        body = buildMap {
            stableKey?.let { put("stable_key", it) }
            parentId?.let { put("parent_id", it) }
            mediaId?.let { put("media_id", it) }
            if (clearAll) put("clear_all", true)
            put("deleted_at", deletedAt)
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
        deletedAt: Long = System.currentTimeMillis(),
    ): Boolean = rpc(
        function = "hs_device_delete_history",
        body = buildMap {
            put("p_device_id", deviceId)
            put("p_device_secret", deviceSecret)
            stableKey?.let { put("p_stable_key", it) }
            parentId?.let { put("p_parent_id", it) }
            mediaId?.let { put("p_media_id", it) }
            if (clearAll) put("p_clear_all", true)
            put("p_deleted_at", deletedAt)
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

    suspend fun fetchCommunitySkipSettings(movieId: String): JSONObject? {
        val raw = rpc(
            function = "hs_get_community_skip_settings",
            body = mapOf("p_movie_id" to movieId),
        ).getOrNull()?.trim() ?: return null
        if (raw.isEmpty() || raw == "null") return null
        return runCatching {
            when (val parsed = JSONTokener(raw).nextValue()) {
                is JSONObject -> parsed
                is String -> JSONObject(parsed)
                else -> null
            }
        }.getOrNull()
    }

    suspend fun fetchBookmarks(ownerId: String): JSONArray? =
        accountSync(
            action = "bookmarks_fetch",
            expectedOwner = ownerId,
        ).getOrNull()?.optJSONArray("rows")

    suspend fun upsertBookmark(ownerId: String, row: Map<String, Any?>): Boolean =
        accountSync(
            action = "bookmarks_upsert",
            body = mapOf("row" to row),
            expectedOwner = ownerId,
        ).isSuccess

    suspend fun deleteBookmark(
        ownerId: String,
        bookmarkKey: String,
        deletedAt: Long = System.currentTimeMillis(),
    ): Boolean = accountSync(
        action = "bookmarks_delete",
        expectedOwner = ownerId,
        body = mapOf(
            "bookmark_key" to bookmarkKey,
            "deleted_at" to deletedAt,
        ),
    ).isSuccess

    suspend fun fetchBookmarksForDevice(deviceId: String, deviceSecret: String): JSONArray? =
        rpc(
            function = "hs_device_fetch_bookmarks",
            body = mapOf("p_device_id" to deviceId, "p_device_secret" to deviceSecret),
        ).getOrNull()?.let(::jsonArray)

    suspend fun upsertBookmarkForDevice(
        deviceId: String,
        deviceSecret: String,
        row: Map<String, Any?>,
    ): Boolean = rpc(
        function = "hs_device_upsert_bookmark",
        body = mapOf(
            "p_device_id" to deviceId,
            "p_device_secret" to deviceSecret,
            "p_row" to row,
        ),
    ).isSuccess

    suspend fun deleteBookmarkForDevice(
        deviceId: String,
        deviceSecret: String,
        bookmarkKey: String,
        deletedAt: Long = System.currentTimeMillis(),
    ): Boolean = rpc(
        function = "hs_device_delete_bookmark",
        body = mapOf(
            "p_device_id" to deviceId,
            "p_device_secret" to deviceSecret,
            "p_bookmark_key" to bookmarkKey,
            "p_deleted_at" to deletedAt,
        ),
    ).isSuccess

    data class LinkedDeviceInfo(
        val deviceId: String,
        val deviceName: String?,
        val authorizedAt: String?,
        val lastSeenAt: String?,
    )

    suspend fun fetchLinkedDevices(ownerId: String): Result<List<LinkedDeviceInfo>> =
        accountSync(action = "devices_list", expectedOwner = ownerId).map { result ->
            val devices = result.optJSONArray("devices") ?: return@map emptyList()
            buildList {
                repeat(devices.length()) { index ->
                    val obj = devices.optJSONObject(index) ?: return@repeat
                    val id = obj.optString("device_id").takeIf(String::isNotBlank) ?: return@repeat
                    add(
                        LinkedDeviceInfo(
                            deviceId = id,
                            deviceName = obj.optString("device_name").takeIf {
                                it.isNotBlank() && it != "null"
                            },
                            authorizedAt = obj.optString("authorized_at").takeIf {
                                it.isNotBlank() && it != "null"
                            },
                            lastSeenAt = obj.optString("last_seen_at").takeIf {
                                it.isNotBlank() && it != "null"
                            },
                        )
                    )
                }
            }
        }

    suspend fun revokeLinkedDevice(ownerId: String, deviceId: String): Result<Unit> =
        accountSync(
            action = "devices_revoke",
            body = mapOf("device_id" to deviceId),
            expectedOwner = ownerId,
        ).map { Unit }

    private suspend fun accountSync(
        action: String,
        body: Map<String, Any?> = emptyMap(),
        expectedOwner: String? = null,
    ): Result<JSONObject> = runCatching {
        val headers = publicHeaders() ?: error("Chưa cấu hình Supabase")
        val response = postWithFirebaseTokenRetry(
            url = "${BuildConfig.SUPABASE_URL}/functions/v1/hs-account-sync",
            headers = headers,
            baseBody = body +
                (expectedOwner?.let { mapOf("expected_owner" to it) } ?: emptyMap()) +
                mapOf("action" to action),
            expectedOwner = expectedOwner,
        )
        if (!response.isSuccessful) {
            val message = runCatching {
                JSONObject(response.text).optString("message").takeIf(String::isNotBlank)
            }.getOrNull()
            error(message ?: "Không đồng bộ được tài khoản (${response.okhttpResponse.code})")
        }
        JSONObject(response.text)
    }

    private suspend fun postWithFirebaseTokenRetry(
        url: String,
        headers: Map<String, String>,
        baseBody: Map<String, Any?>,
        expectedOwner: String? = null,
    ) = run {
        suspend fun send(forceRefresh: Boolean) = run {
            val firebaseToken = firebaseIdToken(expectedOwner, forceRefresh = forceRefresh)
                ?: error("Phiên đăng nhập HS Stream đã hết hạn. Hãy đăng nhập lại.")
            check(expectedOwner == null || HsAuthManager.currentSignedInAccountUid() == expectedOwner) {
                "Tài khoản đồng bộ đã thay đổi"
            }
            app.post(
                url,
                headers = headers + mapOf(
                    "Content-Type" to "application/json",
                    "Accept" to "application/json",
                ),
                // Firebase tokens are verified inside the function. They must not be put in
                // Authorization because the Supabase gateway only accepts Supabase JWTs there.
                json = baseBody + mapOf("firebase_token" to firebaseToken),
            )
        }

        val initial = send(forceRefresh = false)
        if (initial.okhttpResponse.code == 401) {
            initial.okhttpResponse.close()
            send(forceRefresh = true)
        } else {
            initial
        }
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
            val rawError = response.text
            if (function.startsWith("hs_device_") &&
                (response.okhttpResponse.code in setOf(401, 403) ||
                    rawError.contains("Thiết bị chưa được liên kết") ||
                    rawError.contains("28000"))
            ) {
                HsAuthManager.onRemoteDeviceUnlinked()
            }
            val message = runCatching {
                JSONObject(rawError).optString("message").takeIf(String::isNotBlank)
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
                timeout = 4,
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

    private suspend fun firebaseIdToken(
        expectedOwner: String? = null,
        forceRefresh: Boolean = false,
    ): String? = suspendCancellableCoroutine { continuation ->
        val user = FirebaseAuth.getInstance().currentUser
            ?.takeIf { HsAuthManager.currentSignedInAccountUid() == it.uid &&
                (expectedOwner == null || expectedOwner == it.uid) }
        if (user == null) {
            continuation.resume(null)
            return@suspendCancellableCoroutine
        }
        user.getIdToken(forceRefresh)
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
