package com.lagradost.cloudstream3.hs.auth

import android.content.Context
import android.content.Intent
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.hs.history.HsHistoryRepository
import java.security.SecureRandom
import java.util.Date

object HsAuthManager {
    private const val PREFS = "hs_firebase_auth"
    private const val LINKED_OWNER = "linked_owner_uid"
    private const val PAIRING_LIFETIME_MS = 10 * 60 * 1000L

    private lateinit var appContext: Context
    private val auth by lazy { FirebaseAuth.getInstance() }
    private val firestore by lazy { FirebaseFirestore.getInstance() }
    private val random = SecureRandom()

    fun init(context: Context) {
        appContext = context.applicationContext
        if (BuildConfig.Q10_LITE && auth.currentUser == null) {
            auth.signInAnonymously()
        }
    }

    fun currentHistoryOwnerUid(): String? {
        val linked = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(LINKED_OWNER, null)
        if (!linked.isNullOrBlank()) return linked
        return auth.currentUser?.takeUnless { it.isAnonymous }?.uid
    }

    fun isAccountSignedIn(): Boolean = auth.currentUser?.isAnonymous == false

    fun accountLabel(): String? = auth.currentUser?.takeUnless { it.isAnonymous }?.let { user ->
        user.displayName ?: user.email ?: user.uid
    }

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
                syncHistoryAfterLogin()
                callback(Result.success(Unit))
            }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    fun signInWithEmail(email: String, password: String, callback: (Result<Unit>) -> Unit) {
        auth.signInWithEmailAndPassword(email.trim(), password)
            .addOnSuccessListener {
                clearLinkedOwner()
                syncHistoryAfterLogin()
                callback(Result.success(Unit))
            }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    fun createEmailAccount(email: String, password: String, callback: (Result<Unit>) -> Unit) {
        auth.createUserWithEmailAndPassword(email.trim(), password)
            .addOnSuccessListener {
                clearLinkedOwner()
                syncHistoryAfterLogin()
                callback(Result.success(Unit))
            }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    fun signOut() {
        auth.signOut()
        clearLinkedOwner()
        if (BuildConfig.Q10_LITE) auth.signInAnonymously()
    }

    fun createPairingCode(callback: (Result<String>) -> Unit) {
        fun createFor(uid: String) {
            val code = (100_000 + random.nextInt(900_000)).toString()
            val data = mapOf(
                "deviceUid" to uid,
                "status" to "pending",
                "createdAt" to FieldValue.serverTimestamp(),
                "expiresAt" to Date(System.currentTimeMillis() + PAIRING_LIFETIME_MS)
            )
            firestore.collection("pairing_codes").document(code).set(data)
                .addOnSuccessListener {
                    watchPairingCode(code, callback)
                    callback(Result.success(code))
                }
                .addOnFailureListener { callback(Result.failure(it)) }
        }

        val user = auth.currentUser
        if (user != null) createFor(user.uid) else auth.signInAnonymously()
            .addOnSuccessListener { createFor(it.user!!.uid) }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    private fun watchPairingCode(code: String, callback: (Result<String>) -> Unit) {
        firestore.collection("pairing_codes").document(code).addSnapshotListener { snapshot, error ->
            if (error != null) {
                callback(Result.failure(error))
                return@addSnapshotListener
            }
            val ownerUid = snapshot?.getString("ownerUid")
            if (snapshot?.getString("status") == "approved" && !ownerUid.isNullOrBlank()) {
                appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(LINKED_OWNER, ownerUid).apply()
                HsHistoryRepository.mergeFromCloud()
                HsHistoryRepository.flushToCloud()
                callback(Result.success(ownerUid))
            }
        }
    }

    fun approvePairingCode(code: String, callback: (Result<Unit>) -> Unit) {
        val owner = auth.currentUser?.takeUnless { it.isAnonymous }
            ?: return callback(Result.failure(IllegalStateException("Cần đăng nhập tài khoản trước")))
        val pairRef = firestore.collection("pairing_codes").document(code.trim())
        firestore.runTransaction { transaction ->
            val pair = transaction.get(pairRef)
            val deviceUid = pair.getString("deviceUid")
                ?: throw IllegalStateException("Mã ghép không hợp lệ")
            val expiresAt = pair.getDate("expiresAt")?.time ?: 0L
            check(expiresAt > System.currentTimeMillis()) { "Mã ghép đã hết hạn" }
            check(pair.getString("status") == "pending") { "Mã ghép đã được sử dụng" }
            val deviceRef = firestore.collection("users").document(owner.uid)
                .collection("devices").document(deviceUid)
            transaction.set(deviceRef, mapOf(
                "deviceUid" to deviceUid,
                "authorized" to true,
                "authorizedAt" to FieldValue.serverTimestamp()
            ))
            transaction.update(pairRef, mapOf("status" to "approved", "ownerUid" to owner.uid))
        }.addOnSuccessListener { callback(Result.success(Unit)) }
            .addOnFailureListener { callback(Result.failure(it)) }
    }

    private fun clearLinkedOwner() {
        if (::appContext.isInitialized) {
            appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(LINKED_OWNER).apply()
        }
    }

    private fun syncHistoryAfterLogin() {
        HsHistoryRepository.mergeFromCloud()
        HsHistoryRepository.flushToCloud()
    }
}
