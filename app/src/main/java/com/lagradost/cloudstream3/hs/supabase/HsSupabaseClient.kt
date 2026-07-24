package com.lagradost.cloudstream3.hs.supabase

import com.google.firebase.auth.FirebaseAuth
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.hs.auth.HsAuthManager
import kotlinx.coroutines.suspendCancellableCoroutine
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import kotlin.coroutines.resume

/**
 * Minimal Supabase Data API client. Real HS Stream accounts use their Firebase ID token.
 * Paired devices use a random local device id + secret and can only call the restricted RPCs.
 */
object HsSupabaseClient {
    val isConfigured: Boolean
        get() = BuildConfig.SUPABASE_URL.isNotBlank() &&
            BuildConfig.SUPABASE_PUBLISHABLE_KEY.isNotBlank()

    fun signedInOwnerUid(): String? = HsAuthManager.currentSignedInAccountUid()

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

}
