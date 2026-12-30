package com.lagradost.cloudstream3.hs.aidub

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import com.lagradost.cloudstream3.hs.HsDeviceProfile
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout

class HsAiOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val statusPill: TextView
    private val subtitleView: TextView
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lowResourceDevice = HsDeviceProfile.isLowResourceDevice(context)
    private val isTvLayout = isLayout(TV or EMULATOR)
    private var lastSubtitleClearAt = 0L
    private var lastStatusText = ""
    private var lastSubtitleText = ""
    private var curNeonText = true
    private var curMaskHardsubBox = true
    private var curSubFontScalePercent = 100
    private var curSubBottomPercent = 9
    private var curSubBgOpacityPercent = 88

    private val maskBackdropDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(10).toFloat()
        setColor(0xE0080C14.toInt())
        setStroke(dp(1), 0x3800E5FF)
    }

    private val plainBackdropDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(10).toFloat()
        setColor(0x66000000)
    }

    private val statusPillDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(18).toFloat()
        setColor(0xDC111827.toInt())
        setStroke(dp(1), 0x88FFFFFF.toInt())
    }

    private val hideStatusRunnable = Runnable {
        statusPill.isVisible = false
    }

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS

        val isTv = isLayout(TV or EMULATOR)

        statusPill = TextView(context).apply {
            background = statusPillDrawable
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 14f else 12.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(14), dp(7), dp(14), dp(7))
            val statusIcon = ContextCompat.getDrawable(context, R.drawable.ic_hs_ai_dub_24)?.mutate()?.apply {
                setTint(Color.WHITE)
                val iconPx = dp(if (isTv) 18 else 15)
                setBounds(0, 0, iconPx, iconPx)
            }
            if (statusIcon != null) {
                setCompoundDrawablesRelative(statusIcon, null, null, null)
                compoundDrawablePadding = dp(7)
            }
            isVisible = false
            layoutParams = LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                topMargin = dp(if (isTv) 64 else 56)
            }
        }

        subtitleView = TextView(context).apply {
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isTv) 22f else 17.5f)
            setTypeface(typeface, Typeface.BOLD)
            setLineSpacing(dp(3).toFloat(), 1.0f)
            maxWidth = dp(if (isTv) 860 else 560)
            minWidth = dp(if (isTv) 340 else 220)
            setPadding(dp(22), dp(10), dp(22), dp(10))
            isVisible = false
            layoutParams = LayoutParams(
                LayoutParams.WRAP_CONTENT,
                LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply {
                bottomMargin = dp(if (isTv) 42 else 28)
                marginStart = dp(24)
                marginEnd = dp(24)
            }
        }

        addView(statusPill)
        addView(subtitleView)
    }

    fun showStatus(message: String, autoHideMs: Long = 0L) {
        mainHandler.removeCallbacks(hideStatusRunnable)
        if (message.isBlank()) {
            if (statusPill.isVisible || lastStatusText.isNotEmpty()) {
                lastStatusText = ""
                statusPill.isVisible = false
            }
            return
        }
        if (message != lastStatusText) {
            lastStatusText = message
            statusPill.text = message
        }
        if (!statusPill.isVisible) {
            statusPill.isVisible = true
        }
        if (autoHideMs > 0L) {
            mainHandler.postDelayed(hideStatusRunnable, autoHideMs)
        }
    }

    fun applyStyle(
        neonText: Boolean,
        maskHardsubBox: Boolean,
        subFontScalePercent: Int = curSubFontScalePercent,
        subBottomPercent: Int = curSubBottomPercent,
        subBgOpacityPercent: Int = curSubBgOpacityPercent,
    ) {
        curNeonText = neonText
        curMaskHardsubBox = maskHardsubBox
        curSubFontScalePercent = HsAiDubPreferences.sanitizeSubFontScalePercent(subFontScalePercent)
        curSubBottomPercent = HsAiDubPreferences.sanitizeSubBottomPercent(subBottomPercent)
        curSubBgOpacityPercent = HsAiDubPreferences.sanitizeSubBgOpacityPercent(subBgOpacityPercent)

        val baseSp = if (isTvLayout) 22f else 17.5f
        subtitleView.setTextSize(TypedValue.COMPLEX_UNIT_SP, baseSp * (curSubFontScalePercent / 100f))

        val refHeight = if (height > 0) height else resources.displayMetrics.heightPixels
        val lp = subtitleView.layoutParams as? LayoutParams
        if (lp != null) {
            val targetBottom = (refHeight * (curSubBottomPercent / 100f)).toInt().coerceAtLeast(dp(8))
            if (lp.bottomMargin != targetBottom) {
                lp.bottomMargin = targetBottom
                subtitleView.layoutParams = lp
            }
        }

        if (maskHardsubBox) {
            val alpha = (curSubBgOpacityPercent * 255 / 100).coerceIn(40, 255)
            maskBackdropDrawable.setColor((alpha shl 24) or 0x00080C14)
            subtitleView.background = maskBackdropDrawable
        } else {
            val alpha = (curSubBgOpacityPercent * 140 / 100).coerceIn(20, 180)
            plainBackdropDrawable.setColor(alpha shl 24)
            subtitleView.background = plainBackdropDrawable
        }

        if (lowResourceDevice) {
            subtitleView.setShadowLayer(2.5f, 0f, 1.5f, Color.BLACK)
        } else if (neonText) {
            subtitleView.setShadowLayer(12f, 0f, 0f, 0xFF00E5FF.toInt())
        } else {
            subtitleView.setShadowLayer(4f, 1.5f, 1.5f, Color.BLACK)
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (h > 0 && h != oldh) {
            post { applyStyle(curNeonText, curMaskHardsubBox, curSubFontScalePercent, curSubBottomPercent, curSubBgOpacityPercent) }
        }
    }

    fun setSubtitleText(text: String?) {
        val clean = text?.trim().orEmpty()
        if (clean.isEmpty()) {
            if (lastSubtitleText.isNotEmpty() || subtitleView.isVisible) {
                lastSubtitleText = ""
                subtitleView.text = ""
                // Keep black box stable across <350ms inter-cue transitions when masking burned-in sub
                if (lastSubtitleClearAt == 0L) lastSubtitleClearAt = System.currentTimeMillis()
                subtitleView.isVisible = false
            }
            return
        }
        lastSubtitleClearAt = 0L
        if (clean != lastSubtitleText) {
            lastSubtitleText = clean
            subtitleView.text = clean
        }
        if (!subtitleView.isVisible) {
            subtitleView.isVisible = true
        }
    }

    fun clearAll() {
        mainHandler.removeCallbacks(hideStatusRunnable)
        lastStatusText = ""
        lastSubtitleText = ""
        statusPill.text = ""
        statusPill.isVisible = false
        subtitleView.text = ""
        subtitleView.isVisible = false
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()
}

