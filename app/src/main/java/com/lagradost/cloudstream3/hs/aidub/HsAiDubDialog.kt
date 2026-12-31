package com.lagradost.cloudstream3.hs.aidub

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showDialog
import java.text.Normalizer

object HsAiDubDialog {
    private const val ACCENT_GOLD = 0xFFFBBF24.toInt()
    private const val BG_BACKDROP = 0xCC050811.toInt()
    private const val BG_SURFACE = 0xFF0E1420.toInt()
    private const val BG_CARD = 0xFF151C28.toInt()
    private const val BG_CARD_PRESSED = 0xFF1E293B.toInt()
    private const val BG_CARD_FOCUSED = 0xFF233044.toInt()
    private const val BG_INPUT = 0xFF0B0F19.toInt()
    private const val STROKE_CARD = 0x2AFFFFFF
    private const val TEXT_PRIMARY = 0xFFFFFFFF.toInt()
    private const val TEXT_SECONDARY = 0xFF9CA3AF.toInt()
    private const val TEXT_DARK = 0xFF0B0F19.toInt()

    fun show(
        context: Context,
        controller: HsAiNarrationController,
        availableSubtitles: List<SubtitleData>,
        onPickSubtitleFile: () -> Unit,
        onDismissed: () -> Unit = {},
    ): Dialog? {
        val act = context as? Activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return null

        var working = controller.movieSettings
        val dm = context.resources.displayMetrics
        val dp = { v: Int ->
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), dm).toInt()
        }

        val dialog = Dialog(context, R.style.DialogFullscreenPlayer)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(BG_BACKDROP))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        val backdrop = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { dialog.dismiss() }
        }

        val cardBg = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(BG_SURFACE)
            setStroke(dp(1), 0x33FFFFFF)
        }

        val maxCardW = minOf(dp(660), (dm.widthPixels - dp(24)).coerceAtLeast(dp(320)))
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            isClickable = true
            isFocusable = false
            clipToOutline = true
            layoutParams = FrameLayout.LayoutParams(
                maxCardW,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
        }
        backdrop.addView(card)

        ViewCompat.setOnApplyWindowInsetsListener(backdrop) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            v.setPadding(
                maxOf(dp(16), bars.left + dp(12)),
                maxOf(dp(10), bars.top + dp(8)),
                maxOf(dp(16), bars.right + dp(12)),
                maxOf(dp(10), bars.bottom + dp(8)),
            )
            insets
        }

        fun makeCardStateBg(
            normalColor: Int = BG_CARD,
            pressedColor: Int = BG_CARD_PRESSED,
            focusedColor: Int = BG_CARD_FOCUSED,
            normalStroke: Int = STROKE_CARD,
            focusedStroke: Int = ACCENT_GOLD,
            radiusDp: Int = 12,
        ): StateListDrawable {
            val focused = GradientDrawable().apply {
                cornerRadius = dp(radiusDp).toFloat()
                setColor(focusedColor)
                setStroke(dp(2), focusedStroke)
            }
            val pressed = GradientDrawable().apply {
                cornerRadius = dp(radiusDp).toFloat()
                setColor(pressedColor)
                setStroke(dp(1), 0x88FBBF24.toInt())
            }
            val normal = GradientDrawable().apply {
                cornerRadius = dp(radiusDp).toFloat()
                setColor(normalColor)
                setStroke(dp(1), normalStroke)
            }
            return StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focused)
                addState(intArrayOf(android.R.attr.state_pressed), pressed)
                addState(intArrayOf(), normal)
            }
        }

        // Zone A: Pinned Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(12), dp(12), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        val headerIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_hs_ai_dub_24)
            imageTintList = ColorStateList.valueOf(ACCENT_GOLD)
            layoutParams = LinearLayout.LayoutParams(dp(24), dp(24)).apply {
                marginEnd = dp(10)
            }
        }
        val headerTitles = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerTitles.addView(
            TextView(context).apply {
                text = "Suri AI Dịch & Lồng Tiếng"
                setTextColor(TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        headerTitles.addView(
            TextView(context).apply {
                text = "Lưu riêng cho bộ phim này"
                setTextColor(TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 1
            },
        )
        val closeBtn = ImageButton(context).apply {
            setImageResource(R.drawable.ic_baseline_close_24)
            imageTintList = ColorStateList.valueOf(TEXT_PRIMARY)
            background = makeCardStateBg(
                normalColor = 0x1AFFFFFF,
                pressedColor = 0x33FFFFFF,
                focusedColor = ACCENT_GOLD,
                normalStroke = 0x22FFFFFF,
                focusedStroke = TEXT_PRIMARY,
                radiusDp = 20,
            )
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            isFocusable = true
            contentDescription = "Đóng"
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            setOnFocusChangeListener { _, hasFocus ->
                imageTintList = ColorStateList.valueOf(if (hasFocus) TEXT_DARK else TEXT_PRIMARY)
            }
            setOnClickListener { dialog.dismiss() }
        }
        header.addView(headerIcon)
        header.addView(headerTitles)
        header.addView(closeBtn)

        val headerDivider = View(context).apply {
            setBackgroundColor(0x22FFFFFF)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        }

        // Zone B: Scrollable Body
        val rootScroll = ScrollView(context).apply {
            isFocusable = false
            isFillViewport = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(16))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        rootScroll.addView(content)

        fun sectionHeader(title: String): TextView = TextView(context).apply {
            text = title
            setTextColor(ACCENT_GOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.06f
            setPadding(dp(4), dp(14), dp(4), dp(4))
        }

        val switchThumbColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(ACCENT_GOLD, 0xFFCBD5E1.toInt()),
        )
        val switchTrackColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(0x66FBBF24, 0x33FFFFFF),
        )

        fun switchRow(
            title: String,
            subtitle: String,
            initial: Boolean,
            onChanged: (Boolean) -> Unit,
        ): Pair<LinearLayout, SwitchCompat> {
            val sw = SwitchCompat(context).apply {
                isChecked = initial
                isFocusable = false
                isClickable = false
                thumbTintList = switchThumbColors
                trackTintList = switchTrackColors
            }
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                background = makeCardStateBg()
                isFocusable = true
                isClickable = true
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) }
                setOnClickListener {
                    sw.isChecked = !sw.isChecked
                }
            }
            val labels = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(12)
                }
            }
            labels.addView(
                TextView(context).apply {
                    text = title
                    setTextColor(TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTypeface(typeface, Typeface.BOLD)
                },
            )
            if (subtitle.isNotBlank()) {
                labels.addView(
                    TextView(context).apply {
                        text = subtitle
                        setTextColor(TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    },
                )
            }
            sw.setOnCheckedChangeListener { _, checked -> onChanged(checked) }
            row.addView(labels)
            row.addView(sw)
            return row to sw
        }

        data class SelectorRow(val container: LinearLayout, val valueView: TextView)

        fun selectorRow(
            label: String,
            initialValue: String,
            onClick: (SelectorRow) -> Unit,
        ): SelectorRow {
            val valView = TextView(context).apply {
                text = initialValue
                setTextColor(TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(typeface, Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            val holder = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                background = makeCardStateBg()
                isFocusable = true
                isClickable = true
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) }
            }
            val textCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(10)
                }
            }
            textCol.addView(
                TextView(context).apply {
                    text = label
                    setTextColor(TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                },
            )
            textCol.addView(valView)
            val chevron = TextView(context).apply {
                text = "›"
                setTextColor(ACCENT_GOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setTypeface(typeface, Typeface.BOLD)
            }
            holder.addView(textCol)
            holder.addView(chevron)
            val sel = SelectorRow(holder, valView)
            holder.setOnClickListener { onClick(sel) }
            return sel
        }

        // Completely decoupled Dubbing & Subtitle toggles!
        val (dubRow, _) = switchRow(
            title = "Bật Thuyết minh AI",
            subtitle = "Đọc lời thoại bằng giọng AI (độc lập với phụ đề)",
            initial = working.dubEnabled,
        ) { checked ->
            working = working.copy(dubEnabled = checked)
        }
        val (subRow, _) = switchRow(
            title = "Hiển thị Phụ đề Vietsub AI",
            subtitle = "Có thể bật riêng chỉ xem phụ đề không cần thuyết minh",
            initial = working.subVisible,
        ) { checked ->
            working = working.copy(subVisible = checked)
        }
        lateinit var duckingSwitch: SwitchCompat
        val (duckingRow, dSw) = switchRow(
            title = "Hạ âm lượng video gốc khi thuyết minh",
            subtitle = "Giữ tiếng nền phim ở mức đã chỉnh bên dưới",
            initial = working.duckingEnabled,
        ) { checked ->
            working = working.copy(duckingEnabled = checked)
            controller.previewOriginalVolume(checked, working.originalVolumePercent)
        }
        duckingSwitch = dSw

        val volCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(BG_CARD)
                setStroke(dp(1), STROKE_CARD)
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val volHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val volLabel = TextView(context).apply {
            text = "Âm lượng phim gốc khi AI đọc"
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val volPct = TextView(context).apply {
            text = "${working.originalVolumePercent}%"
            setTextColor(ACCENT_GOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
        }
        volHeader.addView(volLabel)
        volHeader.addView(volPct)
        val volSeek = SeekBar(context).apply {
            max = 100
            progress = working.originalVolumePercent
            progressTintList = ColorStateList.valueOf(ACCENT_GOLD)
            thumbTintList = ColorStateList.valueOf(ACCENT_GOLD)
            progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val snapped = ((progress + 2) / 5) * 5
                    working = working.copy(originalVolumePercent = snapped.coerceIn(0, 100))
                    volPct.text = "${working.originalVolumePercent}%"
                    if (fromUser) {
                        if (working.originalVolumePercent < 100 && !working.duckingEnabled) {
                            working = working.copy(duckingEnabled = true)
                            duckingSwitch.isChecked = true
                        }
                        controller.previewOriginalVolume(working.duckingEnabled, working.originalVolumePercent)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        volCard.addView(volHeader)
        volCard.addView(volSeek)

        val speedCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(BG_CARD)
                setStroke(dp(1), STROKE_CARD)
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
        }
        val speedHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val speedLabel = TextView(context).apply {
            text = "Tốc độ đọc giọng AI"
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        lateinit var speedSeek: SeekBar
        val speedText = TextView(context).apply {
            text = HsAiDubPreferences.formatVoiceSpeedLabel(working.voiceSpeedPercent)
            setTextColor(ACCENT_GOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(8), dp(2), dp(4), dp(2))
            setOnClickListener {
                working = working.copy(voiceSpeedPercent = 100)
                speedSeek.progress = 4
                text = HsAiDubPreferences.formatVoiceSpeedLabel(100)
                controller.previewVoiceSpeed(100)
            }
        }
        speedHeader.addView(speedLabel)
        speedHeader.addView(speedText)
        speedSeek = SeekBar(context).apply {
            max = 24
            keyProgressIncrement = 1
            isFocusable = true
            progress = ((HsAiDubPreferences.sanitizeVoiceSpeedPercent(working.voiceSpeedPercent) - 80) / 5).coerceIn(0, 24)
            progressTintList = ColorStateList.valueOf(ACCENT_GOLD)
            thumbTintList = ColorStateList.valueOf(ACCENT_GOLD)
            progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(6) }
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val pct = (80 + progress * 5).coerceIn(80, 200)
                    working = working.copy(voiceSpeedPercent = pct)
                    speedText.text = HsAiDubPreferences.formatVoiceSpeedLabel(pct)
                    if (fromUser) {
                        controller.previewVoiceSpeed(pct)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }
        speedCard.addView(speedHeader)
        speedCard.addView(speedSeek)

        val (neonRow, _) = switchRow(
            title = "Chữ phụ đề sáng Neon nổi bật",
            subtitle = "Dễ đọc hơn trên cảnh phim sáng",
            initial = working.neonText,
        ) { checked ->
            working = working.copy(neonText = checked)
            controller.previewSubtitleStyle(
                working.neonText,
                working.maskHardsubBox,
                working.subFontScalePercent,
                working.subBottomPercent,
                working.subBgOpacityPercent,
            )
        }
        val (maskRow, _) = switchRow(
            title = "Hộp đen che chữ sub cũ trên phim",
            subtitle = "Đặt nền tối phía sau phụ đề AI",
            initial = working.maskHardsubBox,
        ) { checked ->
            working = working.copy(maskHardsubBox = checked)
            controller.previewSubtitleStyle(
                working.neonText,
                working.maskHardsubBox,
                working.subFontScalePercent,
                working.subBottomPercent,
                working.subBgOpacityPercent,
            )
        }

        fun makePercentSliderCard(
            title: String,
            minVal: Int,
            maxVal: Int,
            stepVal: Int,
            defaultVal: Int,
            initialVal: Int,
            onValueChanged: (Int) -> Unit,
        ): LinearLayout {
            val steps = ((maxVal - minVal) / stepVal).coerceAtLeast(1)
            val cardView = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    cornerRadius = dp(12).toFloat()
                    setColor(BG_CARD)
                    setStroke(dp(1), STROKE_CARD)
                }
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(8) }
            }
            val head = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val labelTv = TextView(context).apply {
                text = title
                setTextColor(TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            lateinit var seekBar: SeekBar
            val valueTv = TextView(context).apply {
                text = "$initialVal%"
                setTextColor(ACCENT_GOLD)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(8), dp(2), dp(4), dp(2))
                setOnClickListener {
                    seekBar.progress = ((defaultVal - minVal) / stepVal).coerceIn(0, steps)
                    text = "$defaultVal%"
                    onValueChanged(defaultVal)
                }
            }
            head.addView(labelTv)
            head.addView(valueTv)
            seekBar = SeekBar(context).apply {
                max = steps
                keyProgressIncrement = 1
                isFocusable = true
                progress = ((initialVal - minVal) / stepVal).coerceIn(0, steps)
                progressTintList = ColorStateList.valueOf(ACCENT_GOLD)
                thumbTintList = ColorStateList.valueOf(ACCENT_GOLD)
                progressBackgroundTintList = ColorStateList.valueOf(0x33FFFFFF)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6) }
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                        val v = (minVal + progress * stepVal).coerceIn(minVal, maxVal)
                        valueTv.text = "$v%"
                        if (fromUser) onValueChanged(v)
                    }
                    override fun onStartTrackingTouch(sb: SeekBar?) = Unit
                    override fun onStopTrackingTouch(sb: SeekBar?) = Unit
                })
            }
            cardView.addView(head)
            cardView.addView(seekBar)
            return cardView
        }

        val subScaleCard = makePercentSliderCard(
            title = "Cỡ chữ phụ đề Vietsub AI",
            minVal = 75,
            maxVal = 160,
            stepVal = 5,
            defaultVal = 100,
            initialVal = HsAiDubPreferences.sanitizeSubFontScalePercent(working.subFontScalePercent),
        ) { v ->
            working = working.copy(subFontScalePercent = v)
            controller.previewSubtitleStyle(working.neonText, working.maskHardsubBox, working.subFontScalePercent, working.subBottomPercent, working.subBgOpacityPercent)
        }
        val subBottomCard = makePercentSliderCard(
            title = "Vị trí phụ đề (Thấp / Cao)",
            minVal = 2,
            maxVal = 24,
            stepVal = 1,
            defaultVal = 9,
            initialVal = HsAiDubPreferences.sanitizeSubBottomPercent(working.subBottomPercent),
        ) { v ->
            working = working.copy(subBottomPercent = v)
            controller.previewSubtitleStyle(working.neonText, working.maskHardsubBox, working.subFontScalePercent, working.subBottomPercent, working.subBgOpacityPercent)
        }
        val subOpacityCard = makePercentSliderCard(
            title = "Độ đậm hộp che sub gốc",
            minVal = 30,
            maxVal = 100,
            stepVal = 5,
            defaultVal = 88,
            initialVal = HsAiDubPreferences.sanitizeSubBgOpacityPercent(working.subBgOpacityPercent),
        ) { v ->
            working = working.copy(subBgOpacityPercent = v)
            controller.previewSubtitleStyle(working.neonText, working.maskHardsubBox, working.subFontScalePercent, working.subBottomPercent, working.subBgOpacityPercent)
        }

        val voices = controller.getVoiceChoices()
        val singleVoices = controller.getSingleVoiceChoices()
        val initialPair = controller.effectiveMultiVoicePair(working)
        val activeVoiceId = working.voiceId.trim()
            .takeIf { it.isNotBlank() && voices.any { v -> v.id == it } }
            ?: controller.effectiveVoiceId()
        val currentVoiceLabel = voices.firstOrNull { it.id == activeVoiceId }?.formattedTitle()
            ?: voices.firstOrNull()?.formattedTitle()
            ?: activeVoiceId

        val maleVoiceLabel = singleVoices.firstOrNull { it.id == initialPair.first }?.formattedTitle() ?: initialPair.first
        val femaleVoiceLabel = singleVoices.firstOrNull { it.id == initialPair.second }?.formattedTitle() ?: initialPair.second

        val maleVoiceRow = selectorRow("Giọng Nam (Đa giọng)", maleVoiceLabel) { row ->
            val curMaleId = controller.effectiveMultiVoicePair(working).first
            showVoicePickerDialog(
                context = context,
                title = "Chọn giọng Nam (Đa giọng AI)",
                voices = singleVoices,
                selectedVoiceId = curMaleId,
            ) { picked ->
                working = working.copy(multiMaleVoice = picked.id)
                row.valueView.text = picked.formattedTitle()
            }
        }
        val femaleVoiceRow = selectorRow("Giọng Nữ (Đa giọng)", femaleVoiceLabel) { row ->
            val curFemaleId = controller.effectiveMultiVoicePair(working).second
            showVoicePickerDialog(
                context = context,
                title = "Chọn giọng Nữ (Đa giọng AI)",
                voices = singleVoices,
                selectedVoiceId = curFemaleId,
            ) { picked ->
                working = working.copy(multiFemaleVoice = picked.id)
                row.valueView.text = picked.formattedTitle()
            }
        }

        fun syncMultiPairVisibility(voiceId: String) {
            val show = voiceId.equals(HsAiDefaultVoices.AUTO_MULTI_VOICE_ID, ignoreCase = true)
            maleVoiceRow.container.isVisible = show
            femaleVoiceRow.container.isVisible = show
        }

        val voiceRow = selectorRow("Giọng đọc (${voices.size} giọng)", currentVoiceLabel) { row ->
            val curId = working.voiceId.trim()
                .takeIf { it.isNotBlank() && voices.any { v -> v.id == it } }
                ?: controller.effectiveVoiceId()
            showVoicePickerDialog(
                context = context,
                title = "Chọn giọng thuyết minh AI",
                voices = voices,
                selectedVoiceId = curId,
            ) { picked ->
                val nextPair = controller.effectiveMultiVoicePair(working)
                working = if (picked.id == HsAiDefaultVoices.AUTO_MULTI_VOICE_ID) {
                    working.copy(
                        voiceId = picked.id,
                        multiMaleVoice = working.multiMaleVoice.ifBlank { nextPair.first },
                        multiFemaleVoice = working.multiFemaleVoice.ifBlank { nextPair.second },
                    )
                } else {
                    working.copy(voiceId = picked.id)
                }
                row.valueView.text = picked.formattedTitle()
                syncMultiPairVisibility(picked.id)
            }
        }

        val emotionRow = selectorRow("Biểu cảm giọng đọc", working.emotionMode.label) { row ->
            val modes = HsAiEmotionMode.entries
            val modeLabels = modes.map { it.label }
            val curIdx = modes.indexOf(working.emotionMode).coerceAtLeast(0)
            act?.showDialog(modeLabels, curIdx, "Biểu cảm giọng đọc", true, {}) { idx ->
                val picked = modes[idx]
                working = working.copy(emotionMode = picked)
                row.valueView.text = picked.label
            }
        }

        fun formatSourceSummary(s: HsAiMovieSettings): String = when (s.sourceMode) {
            HsAiSourceMode.FILE -> s.customFileName.ifBlank { s.sourceMode.label }
            HsAiSourceMode.SUB -> availableSubtitles.firstOrNull { it.url == s.selectedTrackUrl }?.name ?: s.sourceMode.label
            else -> s.sourceMode.label
        }

        lateinit var ocrRegionRow: SelectorRow
        lateinit var pickFileBtn: SelectorRow

        fun syncSourceDependentRows() {
            val mode = working.sourceMode
            ocrRegionRow.container.isVisible =
                mode == HsAiSourceMode.AUTO || mode == HsAiSourceMode.OCR || mode == HsAiSourceMode.OCR_TRANSLATE
            pickFileBtn.container.isVisible =
                mode == HsAiSourceMode.FILE || working.customFileName.isNotBlank()
        }

        val sourceRow = selectorRow("Nguồn quét dịch", formatSourceSummary(working)) { row ->
            val modes = HsAiSourceMode.entries
            val modeLabels = modes.map { it.label }
            val curIdx = modes.indexOf(working.sourceMode).coerceAtLeast(0)
            act?.showDialog(modeLabels, curIdx, "Chọn nguồn quét dịch & thuyết minh", true, {}) { idx ->
                val picked = modes[idx]
                when (picked) {
                    HsAiSourceMode.FILE -> {
                        working = working.copy(sourceMode = HsAiSourceMode.FILE)
                        row.valueView.text = formatSourceSummary(working)
                        syncSourceDependentRows()
                        controller.updateSettings(working, restartSession = false)
                        onPickSubtitleFile()
                    }
                    HsAiSourceMode.SUB -> {
                        if (availableSubtitles.isEmpty()) {
                            Toast.makeText(context, "Nguồn phim hiện tại chưa có phụ đề rời", Toast.LENGTH_SHORT).show()
                        } else {
                            val trackNames = availableSubtitles.map { "${it.name} ${it.nameSuffix}".trim() }
                            val tIdx = availableSubtitles.indexOfFirst { it.url == working.selectedTrackUrl }.coerceAtLeast(0)
                            act.showDialog(trackNames, tIdx, "Chọn track phụ đề muốn dịch", true, {}) { trackIdx ->
                                val sub = availableSubtitles[trackIdx]
                                working = working.copy(sourceMode = HsAiSourceMode.SUB, selectedTrackUrl = sub.url)
                                row.valueView.text = formatSourceSummary(working)
                                syncSourceDependentRows()
                            }
                        }
                    }
                    else -> {
                        working = working.copy(sourceMode = picked)
                        row.valueView.text = formatSourceSummary(working)
                        syncSourceDependentRows()
                    }
                }
            }
        }

        ocrRegionRow = selectorRow("Vùng quét chữ trên màn hình", working.ocrRegionMode.label) { row ->
            val modes = HsAiOcrRegionMode.entries
            val modeLabels = modes.map { it.label }
            val curIdx = modes.indexOf(working.ocrRegionMode).coerceAtLeast(0)
            act?.showDialog(modeLabels, curIdx, "Vùng quét chữ trên màn hình", true, {}) { idx ->
                val picked = modes[idx]
                working = working.copy(ocrRegionMode = picked)
                row.valueView.text = picked.label
            }
        }

        pickFileBtn = selectorRow(
            "Nạp file phụ đề từ máy (.srt / .vtt / .ass)",
            working.customFileName.ifBlank { "Bấm để chọn file" },
        ) {
            working = working.copy(sourceMode = HsAiSourceMode.FILE)
            controller.updateSettings(working, restartSession = false)
            onPickSubtitleFile()
        }

        val delayRow = selectorRow(
            "Tinh chỉnh đồng bộ (Khớp miệng)",
            "${if (working.syncDelayMs >= 0) "+" else ""}${working.syncDelayMs / 1000.0}s",
        ) { row ->
            val presets = listOf(-2000L, -1000L, -500L, -250L, 0L, 250L, 500L, 1000L, 2000L)
            val labels = presets.map { ms -> "${if (ms >= 0) "+" else ""}${ms / 1000.0}s" }
            val idx = presets.indexOfFirst { it == working.syncDelayMs }.let { if (it >= 0) it else 4 }
            act?.showDialog(labels, idx, "Độ trễ giọng đọc & phụ đề", true, {}) { pickedIdx ->
                working = working.copy(syncDelayMs = presets[pickedIdx])
                row.valueView.text = labels[pickedIdx]
            }
        }

        val serverRow = selectorRow("Server Hugging Face", HsAiDubPreferences.getServerUrl(context)) { row ->
            val input = EditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                setText(HsAiDubPreferences.getServerUrl(context))
                setTextColor(TEXT_PRIMARY)
            }
            AlertDialog.Builder(context)
                .setTitle("Địa chỉ Server Hugging Face Space")
                .setView(input)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.ok) { _, _ ->
                    HsAiDubPreferences.setServerUrl(context, input.text?.toString().orEmpty())
                    row.valueView.text = HsAiDubPreferences.getServerUrl(context)
                    controller.prefetchConfigAsync()
                }
                .show()
        }

        val predubTitleView = TextView(context).apply {
            text = "Đúc sẵn trọn tập 0s trên Server"
            setTextColor(ACCENT_GOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(typeface, Typeface.BOLD)
        }
        val predubSubView = TextView(context).apply {
            text = "Gửi luồng tập đang mở lên Server đúc ngầm 100% âm thanh (thoát phim vẫn chạy tiếp)"
            setTextColor(TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), 0, 0)
        }
        val predubCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = makeCardStateBg(
                normalColor = 0x22F59E0B,
                pressedColor = 0x38F59E0B,
                focusedColor = 0x44F59E0B,
                normalStroke = 0x77F59E0B,
                focusedStroke = ACCENT_GOLD,
                radiusDp = 12,
            )
            setPadding(dp(14), dp(11), dp(14), dp(11))
            isFocusable = true
            isClickable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(8) }
            addView(predubTitleView)
            addView(predubSubView)
            setOnClickListener {
                if (!isEnabled) return@setOnClickListener
                isEnabled = false
                alpha = 0.7f
                predubSubView.text = "Đang gửi luồng tập này lên Server Hugging Face..."
                controller.enqueueFullEpisodePredub(working) { ok, msg ->
                    isEnabled = true
                    alpha = 1f
                    predubTitleView.text = if (ok) "Đã xếp hàng đúc sẵn 0s" else "Đúc sẵn trọn tập 0s trên Server"
                    predubSubView.text = msg
                    Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
                }
            }
        }

        content.addView(sectionHeader("CHẾ ĐỘ PHÁT"))
        content.addView(dubRow)
        content.addView(subRow)
        content.addView(duckingRow)
        content.addView(volCard)
        content.addView(speedCard)
        content.addView(predubCard)

        content.addView(sectionHeader("HIỂN THỊ PHỤ ĐỀ"))
        content.addView(neonRow)
        content.addView(maskRow)
        content.addView(subScaleCard)
        content.addView(subBottomCard)
        content.addView(subOpacityCard)

        content.addView(sectionHeader("GIỌNG ĐỌC & NGUỒN DỊCH"))
        content.addView(voiceRow.container)
        content.addView(maleVoiceRow.container)
        content.addView(femaleVoiceRow.container)
        content.addView(emotionRow.container)
        content.addView(sourceRow.container)
        content.addView(ocrRegionRow.container)
        content.addView(pickFileBtn.container)
        content.addView(delayRow.container)
        content.addView(serverRow.container)

        syncMultiPairVisibility(activeVoiceId)
        syncSourceDependentRows()

        // Zone C: Pinned Sticky Bottom Action Bar (always reachable in landscape!)
        val footerDivider = View(context).apply {
            setBackgroundColor(0x22FFFFFF)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        }
        val footerBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        fun footerButton(label: String, isPrimary: Boolean, onClick: () -> Unit): TextView {
            val bg = if (isPrimary) {
                makeCardStateBg(
                    normalColor = ACCENT_GOLD,
                    pressedColor = 0xFFE5A910.toInt(),
                    focusedColor = 0xFFFFFFFF.toInt(),
                    normalStroke = ACCENT_GOLD,
                    focusedStroke = ACCENT_GOLD,
                    radiusDp = 10,
                )
            } else {
                makeCardStateBg(
                    normalColor = BG_CARD,
                    pressedColor = BG_CARD_PRESSED,
                    focusedColor = BG_CARD_FOCUSED,
                    normalStroke = 0x38FFFFFF,
                    focusedStroke = ACCENT_GOLD,
                    radiusDp = 10,
                )
            }
            return TextView(context).apply {
                text = label
                background = bg
                gravity = Gravity.CENTER
                minHeight = dp(42)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                setTextColor(if (isPrimary) TEXT_DARK else TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                setTypeface(typeface, Typeface.BOLD)
                isFocusable = true
                isClickable = true
                setOnClickListener { onClick() }
            }
        }

        val rescanBtn = footerButton("Quét lại", isPrimary = false) {
            val nextWorking = if (!working.dubEnabled && !working.subVisible) {
                working.copy(dubEnabled = true)
            } else {
                working
            }
            controller.updateSettings(nextWorking, restartSession = true, forceRefresh = true)
            dialog.dismiss()
        }
        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        val cancelBtn = footerButton("Hủy", isPrimary = false) {
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) }
        }
        val applyBtn = footerButton("Áp dụng", isPrimary = true) {
            controller.updateSettings(working)
            dialog.dismiss()
        }

        footerBar.addView(rescanBtn)
        footerBar.addView(spacer)
        footerBar.addView(cancelBtn)
        footerBar.addView(applyBtn)

        card.addView(header)
        card.addView(headerDivider)
        card.addView(rootScroll)
        card.addView(footerDivider)
        card.addView(footerBar)

        dialog.setContentView(backdrop)
        dialog.setOnDismissListener {
            val saved = controller.movieSettings
            controller.previewOriginalVolume(saved.duckingEnabled, saved.originalVolumePercent)
            controller.previewVoiceSpeed(saved.voiceSpeedPercent)
            onDismissed()
        }
        dialog.show()
        return dialog
    }

    private fun foldSearch(raw: String): String {
        val nfd = Normalizer.normalize(raw.lowercase().replace('đ', 'd'), Normalizer.Form.NFD)
        return nfd.replace(Regex("""\p{Mn}"""), "").trim()
    }

    private fun showVoicePickerDialog(
        context: Context,
        title: String,
        voices: List<HsAiVoiceOption>,
        selectedVoiceId: String,
        onPicked: (HsAiVoiceOption) -> Unit,
    ) {
        val act = context as? Activity
        if (act != null && (act.isFinishing || act.isDestroyed)) return
        if (voices.isEmpty()) return

        val dm = context.resources.displayMetrics
        val dp = { v: Int ->
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), dm).toInt()
        }

        val picker = Dialog(context, R.style.DialogFullscreenPlayer)
        picker.requestWindowFeature(Window.FEATURE_NO_TITLE)
        picker.window?.apply {
            setBackgroundDrawable(ColorDrawable(0xD8050811.toInt()))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        val backdrop = FrameLayout(context).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setOnClickListener { picker.dismiss() }
        }
        ViewCompat.setOnApplyWindowInsetsListener(backdrop) { v, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            v.setPadding(
                maxOf(dp(16), bars.left + dp(12)),
                maxOf(dp(12), bars.top + dp(8)),
                maxOf(dp(16), bars.right + dp(12)),
                maxOf(dp(12), bars.bottom + dp(8)),
            )
            insets
        }

        val maxW = minOf(dp(620), (dm.widthPixels - dp(24)).coerceAtLeast(dp(320)))
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            isClickable = true
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(BG_SURFACE)
                setStroke(dp(1), 0x33FFFFFF)
            }
            layoutParams = FrameLayout.LayoutParams(
                maxW,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER,
            )
        }
        backdrop.addView(card)

        // Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(12), dp(8))
        }
        val titleTxt = TextView(context).apply {
            text = title
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setTypeface(typeface, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = ImageButton(context).apply {
            setImageResource(R.drawable.ic_baseline_close_24)
            imageTintList = ColorStateList.valueOf(TEXT_PRIMARY)
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(0x1AFFFFFF)
            }
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            setOnClickListener { picker.dismiss() }
        }
        header.addView(titleTxt)
        header.addView(closeBtn)

        // Search box
        val searchInput = EditText(context).apply {
            hint = "Tìm tên giọng, TikTok, VieNeu, ngôn ngữ..."
            setHintTextColor(0xFF6B7280.toInt())
            setTextColor(TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(BG_INPUT)
                setStroke(dp(1), 0x33FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(16)
                marginEnd = dp(16)
                topMargin = dp(4)
            }
        }

        // Filter chips
        val chipScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(8)
            }
        }
        val chipRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(16), 0, dp(16), dp(2))
        }
        chipScroll.addView(chipRow)

        val countLabel = TextView(context).apply {
            setTextColor(TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(18), dp(6), dp(18), dp(4))
        }

        val recycler = RecyclerView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
            setPadding(dp(12), dp(4), dp(12), dp(12))
            clipToPadding = false
        }
        val layoutManager = LinearLayoutManager(context)
        recycler.layoutManager = layoutManager

        // Precompute folded search text once for snappy filtering across 1,226+ voices
        val indexed = voices.map { v ->
            val hay = foldSearch("${v.id} ${v.label} ${v.description} ${v.provider}")
            Triple(v, hay, v.provider.lowercase())
        }
        var currentFilter = "all"
        var currentQuery = ""
        var displayed: List<HsAiVoiceOption> = voices

        fun matches(item: Triple<HsAiVoiceOption, String, String>, filterKey: String, qFold: String): Boolean {
            val (v, hay, prov) = item
            val g = v.gender.lowercase()
            when (filterKey) {
                "vn" -> {
                    val isVn = v.id == HsAiDefaultVoices.AUTO_MULTI_VOICE_ID ||
                        prov != "capcut_tts" ||
                        hay.contains("vi ") || hay.contains("vn") || hay.contains("viet") ||
                        hay.contains("mien bac") || hay.contains("mien nam") || hay.contains("mien trung") ||
                        v.id.startsWith("cc_bv") || v.id.startsWith("cc_vi")
                    if (!isVn) return false
                }
                "capcut" -> if (prov != "capcut_tts") return false
                "local" -> if (prov !in setOf("vieneu_onnx", "vieneu_turbo_d3", "vieneu_turbo_int8", "bambu_onnx", "piper_onnx", "zerotts_onnx", "donglao_onnx", "rvc_onnx", "vieneu_lora", "local_gpu_f5")) return false
                "male" -> if (g != "male") return false
                "female" -> if (g != "female") return false
            }
            return qFold.isEmpty() || hay.contains(qFold)
        }

        class VoiceVH(
            val root: LinearLayout,
            val avatar: TextView,
            val name: TextView,
            val desc: TextView,
            val badge: TextView,
            val check: TextView,
        ) : RecyclerView.ViewHolder(root)

        val adapter = object : RecyclerView.Adapter<VoiceVH>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VoiceVH {
                val itemRoot = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(56)
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    isFocusable = true
                    isClickable = true
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(6) }
                }
                val avatar = TextView(context).apply {
                    gravity = Gravity.CENTER
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    setTypeface(typeface, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginEnd = dp(10) }
                }
                val textCol = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = dp(8)
                    }
                }
                val name = TextView(context).apply {
                    setTextColor(TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setTypeface(typeface, Typeface.BOLD)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                val desc = TextView(context).apply {
                    setTextColor(TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
                textCol.addView(name)
                textCol.addView(desc)
                val badge = TextView(context).apply {
                    setTextColor(ACCENT_GOLD)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    setTypeface(typeface, Typeface.BOLD)
                    setPadding(dp(7), dp(3), dp(7), dp(3))
                    background = GradientDrawable().apply {
                        cornerRadius = dp(6).toFloat()
                        setColor(0x22FBBF24)
                        setStroke(dp(1), 0x55FBBF24)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { marginEnd = dp(8) }
                }
                val check = TextView(context).apply {
                    text = "✓"
                    setTextColor(ACCENT_GOLD)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    setTypeface(typeface, Typeface.BOLD)
                }
                itemRoot.addView(avatar)
                itemRoot.addView(textCol)
                itemRoot.addView(badge)
                itemRoot.addView(check)
                return VoiceVH(itemRoot, avatar, name, desc, badge, check)
            }

            override fun getItemCount(): Int = displayed.size

            override fun onBindViewHolder(holder: VoiceVH, position: Int) {
                val v = displayed[position]
                val isSelected = v.id == selectedVoiceId
                val g = v.gender.lowercase()
                val (avText, avBg, avFg) = when (g) {
                    "multi" -> Triple("⚤", 0x33A855F7, 0xFFE9D5FF.toInt())
                    "female" -> Triple("♀", 0x2DF472B6, 0xFFF9A8D4.toInt())
                    "male" -> Triple("♂", 0x2D38BDF8, 0xFF7DD3FC.toInt())
                    else -> Triple("♪", 0x22FFFFFF, TEXT_PRIMARY)
                }
                holder.avatar.text = avText
                holder.avatar.setTextColor(avFg)
                holder.avatar.background = GradientDrawable().apply {
                    cornerRadius = dp(9).toFloat()
                    setColor(avBg)
                }
                holder.name.text = v.label
                holder.desc.text = v.description.ifBlank { v.id }
                val badgeTxt = v.providerBadge()
                holder.badge.isVisible = badgeTxt.isNotBlank()
                holder.badge.text = badgeTxt
                holder.check.visibility = if (isSelected) View.VISIBLE else View.INVISIBLE

                val focusedBg = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(BG_CARD_FOCUSED)
                    setStroke(dp(2), ACCENT_GOLD)
                }
                val normalBg = GradientDrawable().apply {
                    cornerRadius = dp(10).toFloat()
                    setColor(if (isSelected) 0x22FBBF24 else BG_CARD)
                    setStroke(dp(1), if (isSelected) 0x88FBBF24.toInt() else STROKE_CARD)
                }
                holder.root.background = StateListDrawable().apply {
                    addState(intArrayOf(android.R.attr.state_focused), focusedBg)
                    addState(intArrayOf(android.R.attr.state_pressed), focusedBg)
                    addState(intArrayOf(), normalBg)
                }
                holder.root.setOnClickListener {
                    onPicked(v)
                    picker.dismiss()
                }
            }
        }
        recycler.adapter = adapter

        val chipViews = mutableListOf<Pair<String, TextView>>()
        fun styleChips() {
            for ((k, tv) in chipViews) {
                val active = k == currentFilter
                tv.setTextColor(if (active) TEXT_DARK else TEXT_PRIMARY)
                tv.background = GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(if (active) ACCENT_GOLD else BG_CARD)
                    setStroke(dp(1), if (active) ACCENT_GOLD else 0x33FFFFFF)
                }
            }
        }

        fun applyFilter(scrollToSelected: Boolean) {
            val qFold = foldSearch(currentQuery)
            displayed = indexed.filter { matches(it, currentFilter, qFold) }.map { it.first }
            countLabel.text = "Hiển thị ${displayed.size} / ${voices.size} giọng"
            adapter.notifyDataSetChanged()
            if (scrollToSelected) {
                val selIdx = displayed.indexOfFirst { it.id == selectedVoiceId }
                if (selIdx >= 0) {
                    layoutManager.scrollToPositionWithOffset(selIdx, dp(80))
                } else {
                    layoutManager.scrollToPosition(0)
                }
            } else {
                layoutManager.scrollToPosition(0)
            }
        }

        val chipDefs = listOf(
            "all" to "Tất cả",
            "vn" to "Tiếng Việt",
            "capcut" to "TikTok/CapCut",
            "local" to "VieNeu/Nội bộ",
            "male" to "Nam",
            "female" to "Nữ",
        )
        for ((key, label) in chipDefs) {
            val tv = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTypeface(typeface, Typeface.BOLD)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                isFocusable = true
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(6) }
                setOnClickListener {
                    currentFilter = key
                    styleChips()
                    applyFilter(scrollToSelected = true)
                }
            }
            chipViews += key to tv
            chipRow.addView(tv)
        }
        styleChips()

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                currentQuery = s?.toString().orEmpty()
                applyFilter(scrollToSelected = false)
            }
        })

        card.addView(header)
        card.addView(searchInput)
        card.addView(chipScroll)
        card.addView(countLabel)
        card.addView(recycler)

        picker.setContentView(backdrop)
        picker.show()
        applyFilter(scrollToSelected = true)
    }
}
