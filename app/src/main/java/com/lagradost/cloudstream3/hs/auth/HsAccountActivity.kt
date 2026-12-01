package com.lagradost.cloudstream3.hs.auth

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.hs.supabase.HsSupabaseClient

class HsAccountActivity : AppCompatActivity() {
    private lateinit var status: TextView
    private lateinit var loadingBar: ProgressBar
    private lateinit var email: EditText
    private lateinit var password: EditText
    private lateinit var pairingCode: EditText
    private var devicesContainer: LinearLayout? = null
    private val interactiveButtons = mutableListOf<Button>()

    private val googleLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        setBusy(true)
        HsAuthManager.signInWithGoogleResult(result.data) { authResult ->
            setBusy(false)
            showResult(authResult)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Tài khoản HS Stream"
        render()
    }

    override fun onDestroy() {
        if (!isChangingConfigurations) {
            HsAuthManager.stopPairingWatch()
        }
        super.onDestroy()
    }

    private fun buildContent(): View {
        interactiveButtons.clear()
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(24), dp(24), dp(48))
        }
        status = TextView(this).apply { textSize = 18f }
        content.addView(status, matchWrap())
        refreshStatus()

        loadingBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        content.addView(loadingBar, matchWrap(top = 8))

        val signedInAccount = HsAuthManager.isAccountSignedIn()
        val linkedDevice = !signedInAccount && HsAuthManager.currentHistoryOwnerUid() != null
        if (signedInAccount) {
            content.addView(TextView(this).apply {
                text = "Lịch sử xem, tủ phim và cài đặt phim đang được đồng bộ theo tài khoản này."
                textSize = 15f
            }, matchWrap(top = 12))

            pairingCode = input("Nhập mã 6 số từ thiết bị khác", InputType.TYPE_CLASS_NUMBER)
            content.addView(pairingCode, matchWrap(top = 20))
            content.addView(button("Xác nhận mã từ thiết bị khác") {
                setBusy(true)
                HsAuthManager.approvePairingCode(pairingCode.text.toString()) { result ->
                    runOnUiThread {
                        setBusy(false)
                        showResult(result)
                    }
                }
            }, matchWrap(top = 8))

            content.addView(TextView(this).apply {
                text = "Thiết bị TV / máy chiếu đã liên kết"
                textSize = 16f
            }, matchWrap(top = 24))
            val deviceListHolder = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            devicesContainer = deviceListHolder
            content.addView(deviceListHolder, matchWrap(top = 8))
            content.addView(button("Làm mới danh sách thiết bị") {
                loadLinkedDevices()
            }, matchWrap(top = 8))
            loadLinkedDevices()

            content.addView(button("Đăng xuất") {
                HsAuthManager.signOut()
                render()
            }, matchWrap(top = 24))
            return ScrollView(this).apply { addView(content) }
        }

        if (linkedDevice) {
            content.addView(TextView(this).apply {
                text = "Lịch sử xem, tủ phim và cài đặt phim đang được đồng bộ từ tài khoản đã liên kết."
                textSize = 15f
            }, matchWrap(top = 12))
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
                setBusy(true)
                HsAuthManager.signInWithEmail(email.text.toString(), password.text.toString()) { result ->
                    runOnUiThread {
                        setBusy(false)
                        showResult(result)
                    }
                }
            }, matchWrap(top = 8))
            content.addView(button("Tạo tài khoản email") {
                setBusy(true)
                HsAuthManager.createEmailAccount(email.text.toString(), password.text.toString()) { result ->
                    runOnUiThread {
                        setBusy(false)
                        showResult(result)
                    }
                }
            }, matchWrap(top = 8))
            content.addView(button("Quên mật khẩu") {
                setBusy(true)
                HsAuthManager.sendPasswordReset(email.text.toString()) { result ->
                    runOnUiThread {
                        setBusy(false)
                        result.onSuccess {
                            toast("Đã gửi email đặt lại mật khẩu. Vui lòng kiểm tra hộp thư.")
                        }.onFailure {
                            toast(it.message ?: "Không gửi được email đặt lại mật khẩu")
                        }
                    }
                }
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
        content.addView(pairingCode, matchWrap(top = 16))
        content.addView(button("Hiện mã đăng nhập") {
            setBusy(true)
            HsAuthManager.createPairingCode { result ->
                runOnUiThread {
                    setBusy(false)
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

    private fun loadLinkedDevices() {
        val holder = devicesContainer ?: return
        holder.removeAllViews()
        holder.addView(TextView(this).apply {
            text = "Đang tải danh sách thiết bị..."
            textSize = 13f
        })
        HsAuthManager.listLinkedDevices { result ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                renderLinkedDevices(result)
            }
        }
    }

    private fun renderLinkedDevices(result: Result<List<HsSupabaseClient.LinkedDeviceInfo>>) {
        val holder = devicesContainer ?: return
        holder.removeAllViews()
        result.onFailure { error ->
            holder.addView(TextView(this).apply {
                text = error.message ?: "Chưa tải được danh sách thiết bị"
                textSize = 13f
            })
            return
        }
        val devices = result.getOrDefault(emptyList())
        if (devices.isEmpty()) {
            holder.addView(TextView(this).apply {
                text = "Chưa có TV/thiết bị nào đang liên kết."
                textSize = 14f
            })
            return
        }
        devices.forEach { device ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(6), 0, dp(6))
            }
            val label = device.deviceName ?: "Thiết bị ${device.deviceId.take(8)}"
            val seen = device.lastSeenAt?.substringBefore('T')?.let { " • Hoạt động: $it" }.orEmpty()
            val infoView = TextView(this).apply {
                text = "$label$seen"
                textSize = 14f
            }
            val revokeBtn = button("Gỡ") {
                setBusy(true)
                HsAuthManager.revokeLinkedDevice(device.deviceId) { revokeResult ->
                    runOnUiThread {
                        setBusy(false)
                        revokeResult.onSuccess {
                            toast("Đã gỡ thiết bị $label")
                            loadLinkedDevices()
                        }.onFailure {
                            toast(it.message ?: "Không gỡ được thiết bị")
                        }
                    }
                }
            }
            row.addView(infoView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(revokeBtn, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ))
            holder.addView(row, matchWrap(top = 4))
        }
    }

    private fun render() {
        setContentView(buildContent())
    }

    private fun setBusy(busy: Boolean) = runOnUiThread {
        if (::loadingBar.isInitialized) {
            loadingBar.visibility = if (busy) View.VISIBLE else View.GONE
        }
        interactiveButtons.forEach { it.isEnabled = !busy }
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
        minHeight = dp(48)
        setTextColor(Color.WHITE)
        background = buttonFocusBackground()
        setOnClickListener { action() }
        interactiveButtons.add(this)
    }

    private fun buttonFocusBackground(): StateListDrawable {
        val radius = dp(8).toFloat()
        val focused = GradientDrawable().apply {
            setColor(Color.parseColor("#3B82F6"))
            setStroke(dp(2), Color.WHITE)
            cornerRadius = radius
        }
        val pressed = GradientDrawable().apply {
            setColor(Color.parseColor("#2563EB"))
            cornerRadius = radius
        }
        val normal = GradientDrawable().apply {
            setColor(Color.parseColor("#1F2937"))
            setStroke(dp(1), Color.parseColor("#4B5563"))
            cornerRadius = radius
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
    }

    private fun matchWrap(top: Int = 0) = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT,
        LinearLayout.LayoutParams.WRAP_CONTENT
    ).apply { topMargin = dp(top) }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
