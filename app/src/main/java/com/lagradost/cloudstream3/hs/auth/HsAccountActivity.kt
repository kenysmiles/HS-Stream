package com.lagradost.cloudstream3.hs.auth

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.BuildConfig

class HsAccountActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var email: EditText
    private lateinit var password: EditText
    private lateinit var pairingCode: EditText

    private val googleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        HsAuthManager.signInWithGoogleResult(result.data, ::showResult)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Tài khoản HS Stream"
        render()
    }

    private fun buildContent(): View {
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(24), dp(24), dp(48))
        }
        status = TextView(this).apply { textSize = 18f }
        content.addView(status, matchWrap())
        refreshStatus()

        val signedInAccount = HsAuthManager.isAccountSignedIn()
        val linkedDevice = !signedInAccount && HsAuthManager.currentHistoryOwnerUid() != null
        if (signedInAccount) {
            content.addView(TextView(this).apply {
                text = "Lịch sử xem và cài đặt phim đang được đồng bộ theo tài khoản này."
                textSize = 15f
            }, matchWrap(top = 16))

            pairingCode = input("Nhập mã 6 số từ thiết bị khác", InputType.TYPE_CLASS_NUMBER)
            content.addView(pairingCode, matchWrap(top = 24))
            content.addView(button("Xác nhận mã từ thiết bị khác") {
                HsAuthManager.approvePairingCode(pairingCode.text.toString(), ::showResult)
            }, matchWrap(top = 8))
            content.addView(button("Đăng xuất") {
                HsAuthManager.signOut()
                render()
            }, matchWrap(top = 24))
            return ScrollView(this).apply { addView(content) }
        }

        if (linkedDevice) {
            content.addView(TextView(this).apply {
                text = "Lịch sử xem và cài đặt phim đang được đồng bộ từ tài khoản đã liên kết."
                textSize = 15f
            }, matchWrap(top = 16))
            content.addView(button("Ngắt liên kết") {
                HsAuthManager.signOut()
                render()
            }, matchWrap(top = 24))
            return ScrollView(this).apply { addView(content) }
        }

        if (!BuildConfig.Q10_LITE) {
            content.addView(button("Đăng nhập bằng Google") {
                googleLauncher.launch(HsAuthManager.googleSignInIntent(this))
            }, matchWrap(top = 20))

            email = input("Email", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
            password = input(
                "Mật khẩu",
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            )
            content.addView(email, matchWrap(top = 16))
            content.addView(password, matchWrap(top = 8))
            content.addView(button("Đăng nhập email") {
                HsAuthManager.signInWithEmail(email.text.toString(), password.text.toString(), ::showResult)
            }, matchWrap(top = 8))
            content.addView(button("Tạo tài khoản email") {
                HsAuthManager.createEmailAccount(email.text.toString(), password.text.toString(), ::showResult)
            }, matchWrap(top = 8))
        }

        content.addView(TextView(this).apply {
            text = "Đăng nhập bằng mã"
            textSize = 17f
        }, matchWrap(top = 24))
        pairingCode = input("Mã đăng nhập sẽ hiện ở đây", InputType.TYPE_CLASS_NUMBER).apply {
            isFocusable = false
            isClickable = false
        }
        content.addView(pairingCode, matchWrap(top = 24))
        content.addView(button("Hiện mã đăng nhập") {
            HsAuthManager.createPairingCode { result ->
                runOnUiThread {
                    result.onSuccess { value ->
                        if (value.length == 6 && value.all(Char::isDigit)) {
                            pairingCode.setText(value)
                            toast("Nhập mã này trên một thiết bị đã đăng nhập HS Stream")
                        } else {
                            toast("Thiết bị đã đăng nhập thành công")
                            render()
                        }
                    }.onFailure { toast(it.message ?: "Không tạo được mã đăng nhập") }
                }
            }
        }, matchWrap(top = 8))

        return ScrollView(this).apply { addView(content) }
    }

    private fun render() {
        setContentView(buildContent())
    }

    private fun showResult(result: Result<Unit>) = runOnUiThread {
        result.onSuccess {
            toast("Thành công")
            setResult(Activity.RESULT_OK)
            finish()
        }.onFailure { toast(it.message ?: "Không thể đăng nhập") }
    }

    private fun refreshStatus() {
        val label = HsAuthManager.accountLabel()
        status.text = when {
            label != null -> "Đang đăng nhập: $label"
            HsAuthManager.currentHistoryOwnerUid() != null -> "Máy chiếu đã liên kết tài khoản"
            BuildConfig.Q10_LITE -> "Chưa liên kết tài khoản – lịch sử đang lưu cục bộ"
            else -> "Chưa đăng nhập – lịch sử đang lưu cục bộ"
        }
    }

    private fun input(hint: String, type: Int) = EditText(this).apply {
        this.hint = hint
        inputType = type
        isSingleLine = true
        minHeight = dp(52)
    }

    private fun button(label: String, action: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        isFocusable = true
        minHeight = dp(52)
        setOnClickListener { action() }
    }

    private fun matchWrap(top: Int = 0) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(top) }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
