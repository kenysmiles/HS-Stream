package com.lagradost.cloudstream3.hs.auth

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Patterns
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.GoogleAuthProvider
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.hs.aidub.HsAiDubSettingsRepository
import com.lagradost.cloudstream3.hs.bookmarks.HsBookmarkRepository
import com.lagradost.cloudstream3.hs.history.HsHistoryRepository
import com.lagradost.cloudstream3.hs.skip.HsSkipSettingsRepository
import com.lagradost.cloudstream3.hs.supabase.HsSupabaseClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.security.SecureRandom
import java.util.UUID

data class HsPairingDeviceCredentials(val deviceId: String, val deviceSecret: String)

object HsAuthManager {
    private const val PREFS = "hs_firebase_auth"
    private const val LINKED_OWNER = "linked_owner_uid"
    private const val PAIRING_DEVICE_ID = "pairing_device_id_v2"
    private const val PAIRING_DEVICE_SECRET = "pairing_device_secret_v2"
    private const val LEGACY_PAIRING_DEVICE_UID = "pairing_device_uid"
    private const val PAIRING_POLL_INTERVAL_MS = 2_000L
    private const val PAIRING_POLL_ATTEMPTS = 300

    private lateinit var appContext: Context
    private val auth by lazy { FirebaseAuth.getInstance() }
    private val random = SecureRandom()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pairingWatchJob: Job? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun currentHistoryOwnerUid(): String? = linkedOwnerUid() ?: currentSignedInAccountUid()

    fun currentSignedInAccountUid(): String? = auth.currentUser
        ?.takeUnless { it.isAnonymous || isLegacyPairingDevice(it.uid) }
        ?.uid

    fun currentPairingDeviceCredentials(expectedOwner: String? = null): HsPairingDeviceCredentials? {
        if (!::appContext.isInitialized) return null
        val state = preferences().all
        val owner = state[LINKED_OWNER] as? String ?: return null
        if (owner.isBlank() || (expectedOwner != null && owner != expectedOwner)) return null
        val id = (state[PAIRING_DEVICE_ID] as? String)?.takeIf(String::isNotBlank) ?: return null
        val secret = (state[PAIRING_DEVICE_SECRET] as? String)?.takeIf(String::isNotBlank) ?: return null
        return HsPairingDeviceCredentials(id, secret)
    }

    fun isAccountSignedIn(): Boolean = currentSignedInAccountUid() != null

    fun accountLabel(): String? = auth.currentUser
        ?.takeIf { currentSignedInAccountUid() == it.uid }
        ?.let { user -> user.displayName ?: user.email ?: user.uid }

    fun signInWithGoogleResult(data: Intent?, callback: (Result<Unit>) -> Unit) {
        GoogleSignIn.getSignedInAccountFromIntent(data)
            .addOnSuccessListener { account ->
                val token = account.idToken
                    ?: return@addOnSuccessListener callback(
                        Result.failure(IllegalStateException("Google không trả về ID token"))
                    )
                signInWithGoogleIdToken(token, callback)
            }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    fun googleSignInIntent(context: Context): Intent {
        val options = GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestIdToken(context.getString(R.string.default_web_client_id))
            .build()
        return GoogleSignIn.getClient(context, options).signInIntent
    }

    fun signInWithGoogleIdToken(idToken: String, callback: (Result<Unit>) -> Unit) {
        auth.signInWithCredential(GoogleAuthProvider.getCredential(idToken, null))
            .addOnSuccessListener {
                clearLinkedOwner()
                clearLegacyPairingDevice()
                syncHistoryAfterLogin()
                callback(Result.success(Unit))
            }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    fun signInWithEmail(email: String, password: String, callback: (Result<Unit>) -> Unit) {
        val normalizedEmail = email.trim()
        emailInputError(normalizedEmail, password, creatingAccount = false)?.let {
            callback(Result.failure(IllegalArgumentException(it)))
            return
        }
        auth.signInWithEmailAndPassword(normalizedEmail, password)
            .addOnSuccessListener {
                clearLinkedOwner()
                clearLegacyPairingDevice()
                syncHistoryAfterLogin()
                callback(Result.success(Unit))
            }
            .addOnFailureListener {
                callback(Result.failure(friendlyEmailAuthError(it, creatingAccount = false)))
            }
    }

    fun createEmailAccount(email: String, password: String, callback: (Result<Unit>) -> Unit) {
        val normalizedEmail = email.trim()
        emailInputError(normalizedEmail, password, creatingAccount = true)?.let {
            callback(Result.failure(IllegalArgumentException(it)))
            return
        }
        auth.createUserWithEmailAndPassword(normalizedEmail, password)
            .addOnSuccessListener {
                clearLinkedOwner()
                clearLegacyPairingDevice()
                syncHistoryAfterLogin()
                callback(Result.success(Unit))
            }
            .addOnFailureListener {
                callback(Result.failure(friendlyEmailAuthError(it, creatingAccount = true)))
            }
    }

    fun signOut() {
        stopPairingWatch()
        val linkedCredentials = currentPairingDeviceCredentials()
        if (linkedCredentials != null) {
            scope.launch {
                HsSupabaseClient.unlinkDevice(
                    linkedCredentials.deviceId,
                    linkedCredentials.deviceSecret,
                )
            }
        }
        clearLinkedOwner()
        auth.signOut()
        HsHistoryRepository.onAccountChanged()
        HsBookmarkRepository.onAccountChanged()
        HsAiDubSettingsRepository.onAccountChanged()
    }

    fun stopPairingWatch() {
        pairingWatchJob?.cancel()
        pairingWatchJob = null
    }

    @Synchronized
    fun onRemoteDeviceUnlinked() {
        if (linkedOwnerUid() == null) return
        stopPairingWatch()
        clearLinkedOwner()
        HsHistoryRepository.onAccountChanged()
        HsBookmarkRepository.onAccountChanged()
        HsAiDubSettingsRepository.onAccountChanged()
    }

    fun createPairingCode(callback: (Result<String>) -> Unit) {
        if (linkedOwnerUid() != null) {
            callback(Result.failure(IllegalStateException("Hãy ngắt liên kết thiết bị trước khi ghép mã mới")))
            return
        }
        if (!HsSupabaseClient.isConfigured) {
            callback(Result.failure(IllegalStateException("Chưa cấu hình Supabase cho mã đăng nhập")))
            return
        }
        val credentials = getOrCreateDeviceCredentials()
        stopPairingWatch()
        scope.launch {
            HsSupabaseClient.createPairingCode(
                credentials.deviceId,
                credentials.deviceSecret,
                deviceLabel(),
            ).onSuccess { code ->
                callback(Result.success(code))
                watchPairingCode(code, credentials, callback)
            }.onFailure { callback(Result.failure(it)) }
        }
    }

    private fun watchPairingCode(
        code: String,
        credentials: HsPairingDeviceCredentials,
        callback: (Result<String>) -> Unit,
    ) {
        pairingWatchJob = scope.launch {
            repeat(PAIRING_POLL_ATTEMPTS) {
                delay(PAIRING_POLL_INTERVAL_MS)
                val ownerUid = HsSupabaseClient.pollPairingCode(
                    code,
                    credentials.deviceId,
                    credentials.deviceSecret,
                )
                if (!ownerUid.isNullOrBlank()) {
                    preferences().edit().putString(LINKED_OWNER, ownerUid).apply()
                    HsHistoryRepository.onAccountChanged()
                    HsBookmarkRepository.onAccountChanged()
                    HsAiDubSettingsRepository.onAccountChanged()
                    callback(Result.success(ownerUid))
                    return@launch
                }
            }
        }
    }

    fun sendPasswordReset(email: String, callback: (Result<Unit>) -> Unit) {
        val normalizedEmail = email.trim()
        if (normalizedEmail.isBlank() || !Patterns.EMAIL_ADDRESS.matcher(normalizedEmail).matches()) {
            callback(Result.failure(IllegalArgumentException("Vui lòng nhập email hợp lệ trước khi đặt lại mật khẩu")))
            return
        }
        auth.sendPasswordResetEmail(normalizedEmail)
            .addOnSuccessListener { callback(Result.success(Unit)) }
            .addOnFailureListener {
                callback(Result.failure(friendlyEmailAuthError(it, creatingAccount = false)))
            }
    }

    fun listLinkedDevices(callback: (Result<List<HsSupabaseClient.LinkedDeviceInfo>>) -> Unit) {
        val ownerUid = currentSignedInAccountUid()
        if (ownerUid == null) {
            callback(Result.failure(IllegalStateException("Cần đăng nhập tài khoản trước")))
            return
        }
        scope.launch {
            callback(HsSupabaseClient.fetchLinkedDevices(ownerUid))
        }
    }

    fun revokeLinkedDevice(deviceId: String, callback: (Result<Unit>) -> Unit) {
        val ownerUid = currentSignedInAccountUid()
        if (ownerUid == null) {
            callback(Result.failure(IllegalStateException("Cần đăng nhập tài khoản trước")))
            return
        }
        scope.launch {
            callback(HsSupabaseClient.revokeLinkedDevice(ownerUid, deviceId))
        }
    }

    fun approvePairingCode(code: String, callback: (Result<Unit>) -> Unit) {
        val normalized = code.trim()
        if (currentSignedInAccountUid() == null) {
            callback(Result.failure(IllegalStateException("Cần đăng nhập tài khoản trước")))
            return
        }
        if (normalized.length != 6 || !normalized.all(Char::isDigit)) {
            callback(Result.failure(IllegalArgumentException("Mã ghép phải gồm đúng 6 chữ số")))
            return
        }
        scope.launch {
            callback(HsSupabaseClient.approvePairingCode(normalized))
        }
    }

    private fun linkedOwnerUid(): String? {
        if (!::appContext.isInitialized) return null
        return preferences().getString(LINKED_OWNER, null)?.takeIf(String::isNotBlank)
    }

    private fun clearLinkedOwner() {
        if (::appContext.isInitialized) {
            preferences().edit()
                .remove(LINKED_OWNER)
                .remove(PAIRING_DEVICE_ID)
                .remove(PAIRING_DEVICE_SECRET)
                .apply()
        }
    }

    @Synchronized
    private fun getOrCreateDeviceCredentials(): HsPairingDeviceCredentials {
        readDeviceCredentials()?.let { return it }
        val deviceId = UUID.randomUUID().toString()
        val secretBytes = ByteArray(32).also(random::nextBytes)
        val deviceSecret = secretBytes.joinToString("") {
            (it.toInt() and 0xff).toString(16).padStart(2, '0')
        }
        preferences().edit()
            .putString(PAIRING_DEVICE_ID, deviceId)
            .putString(PAIRING_DEVICE_SECRET, deviceSecret)
            .apply()
        return HsPairingDeviceCredentials(deviceId, deviceSecret)
    }

    private fun readDeviceCredentials(): HsPairingDeviceCredentials? {
        if (!::appContext.isInitialized) return null
        val deviceId = preferences().getString(PAIRING_DEVICE_ID, null)
            ?.takeIf(String::isNotBlank) ?: return null
        val deviceSecret = preferences().getString(PAIRING_DEVICE_SECRET, null)
            ?.takeIf(String::isNotBlank) ?: return null
        return HsPairingDeviceCredentials(deviceId, deviceSecret)
    }

    private fun isLegacyPairingDevice(uid: String): Boolean = ::appContext.isInitialized &&
        preferences().getString(LEGACY_PAIRING_DEVICE_UID, null) == uid

    private fun clearLegacyPairingDevice() {
        if (::appContext.isInitialized) {
            preferences().edit().remove(LEGACY_PAIRING_DEVICE_UID).apply()
        }
    }

    private fun preferences() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun syncHistoryAfterLogin() {
        HsHistoryRepository.onAccountChanged()
        HsBookmarkRepository.onAccountChanged()
        HsSkipSettingsRepository.syncAccountSettings()
        HsAiDubSettingsRepository.onAccountChanged()
    }

    private fun deviceLabel(): String? {
        val manufacturer = Build.MANUFACTURER.orEmpty().trim()
        val model = Build.MODEL.orEmpty().trim()
        val combined = when {
            model.isBlank() -> manufacturer
            manufacturer.isBlank() || model.startsWith(manufacturer, ignoreCase = true) -> model
            else -> "$manufacturer $model"
        }
        return combined.trim().takeIf(String::isNotBlank)?.take(80)
    }

    private fun emailInputError(
        email: String,
        password: String,
        creatingAccount: Boolean,
    ): String? = when {
        email.isBlank() -> "Vui lòng nhập email"
        !Patterns.EMAIL_ADDRESS.matcher(email).matches() -> "Địa chỉ email không hợp lệ"
        password.isBlank() -> "Vui lòng nhập mật khẩu"
        creatingAccount && password.length < 6 ->
            "Mật khẩu phải có ít nhất 6 ký tự"
        else -> null
    }

    private fun friendlyEmailAuthError(
        error: Exception,
        creatingAccount: Boolean,
    ): Exception {
        val code = (error as? FirebaseAuthException)?.errorCode.orEmpty()
        val message = when (code) {
            "ERROR_INVALID_EMAIL" -> "Địa chỉ email không hợp lệ"
            "ERROR_WEAK_PASSWORD" -> "Mật khẩu quá yếu; hãy dùng ít nhất 6 ký tự"
            "ERROR_EMAIL_ALREADY_IN_USE" ->
                "Email này đã có tài khoản. Hãy đăng nhập bằng email hoặc Google thay vì đăng ký lại."
            "ERROR_USER_NOT_FOUND", "ERROR_WRONG_PASSWORD", "ERROR_INVALID_CREDENTIAL" ->
                "Email hoặc mật khẩu không đúng"
            "ERROR_USER_DISABLED" -> "Tài khoản này đã bị vô hiệu hóa"
            "ERROR_TOO_MANY_REQUESTS" ->
                "Có quá nhiều lần thử. Vui lòng chờ một lúc rồi thử lại."
            "ERROR_NETWORK_REQUEST_FAILED" ->
                "Không kết nối được Firebase. Hãy kiểm tra mạng và thử lại."
            "ERROR_OPERATION_NOT_ALLOWED" ->
                "Đăng nhập Email/Password chưa được bật trên Firebase"
            "ERROR_INVALID_API_KEY", "ERROR_APP_NOT_AUTHORIZED", "ERROR_API_NOT_AVAILABLE" ->
                "Ứng dụng chưa được Firebase cấp quyền dùng Email/Password"
            else -> when {
                error.message.orEmpty().contains("API key", ignoreCase = true) ->
                    "Khóa Firebase của ứng dụng không hợp lệ hoặc đang bị giới hạn"
                creatingAccount -> "Không tạo được tài khoản email (${code.ifBlank { "Firebase" }})"
                else -> "Không đăng nhập được bằng email (${code.ifBlank { "Firebase" }})"
            }
        }
        return IllegalStateException(message, error)
    }
}
