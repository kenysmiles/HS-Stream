package com.lagradost.cloudstream3.hs.aidub

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.player.SubtitleData
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showDialog

object HsAiDubDialog {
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
        val dp = { v: Int ->
            TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), context.resources.displayMetrics).toInt()
        }

        val rootScroll = ScrollView(context).apply {
            isFocusable = false
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        rootScroll.addView(content)

        fun sectionHeader(title: String): TextView = TextView(context).apply {
            text = title
            setTextColor(0xFF38BDF8.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(10), 0, dp(4))
        }

        fun checkRow(label: String, initial: Boolean, onChanged: (Boolean) -> Unit): CheckBox =
            CheckBox(context).apply {
                text = label
                isChecked = initial
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                isFocusable = true
                setPadding(dp(4), dp(8), dp(4), dp(8))
                setOnCheckedChangeListener { _, checked -> onChanged(checked) }
            }

        fun actionRow(title: String, initialValue: String, onClick: (TextView) -> Unit): TextView {
            val focusedBg = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(0xFF1E3A5F.toInt())
                setStroke(dp(2), 0xFF38BDF8.toInt())
            }
            val normalBg = GradientDrawable().apply {
                cornerRadius = dp(8).toFloat()
                setColor(0xFF151C28.toInt())
                setStroke(dp(1), 0x33FFFFFF)
            }
            val bg = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), focusedBg)
                addState(intArrayOf(android.R.attr.state_pressed), focusedBg)
                addState(intArrayOf(), normalBg)
            }
            return TextView(context).apply {
                text = "$title: $initialValue"
                background = bg
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                isFocusable = true
                isClickable = true
                setPadding(dp(12), dp(10), dp(12), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6) }
                setOnClickListener { onClick(this) }
            }
        }

        lateinit var subToggle: CheckBox
        lateinit var keepBgmToggle: CheckBox
        lateinit var neonToggle: CheckBox
        lateinit var maskToggle: CheckBox

        val dubToggle = checkRow("🎙️ Bật Thuyết minh AI (Lưu riêng bộ phim này)", working.dubEnabled) { checked ->
            working = working.copy(
                dubEnabled = checked,
                subVisible = if (checked && !working.subVisible) true else working.subVisible,
            )
            if (checked && !subToggle.isChecked) subToggle.isChecked = true
        }
        subToggle = checkRow("📝 Hiển thị Phụ đề Vietsub AI", working.subVisible) { checked ->
            working = working.copy(subVisible = checked)
        }
        keepBgmToggle = checkRow("🎵 Giữ nhạc nền & SFX (Giảm riêng giọng gốc)", working.keepBgmSfx) { checked ->
            working = working.copy(keepBgmSfx = checked)
        }
        neonToggle = checkRow("✨ Chữ phụ đề sáng Neon nổi bật", working.neonText) { checked ->
            working = working.copy(neonText = checked)
        }
        maskToggle = checkRow("⬛ Hộp đen che chữ sub cũ trên phim", working.maskHardsubBox) { checked ->
            working = working.copy(maskHardsubBox = checked)
        }

        val volLabel = TextView(context).apply {
            text = "🔉 Âm lượng giọng nhân vật gốc khi đọc: ${working.originalVolumePercent}%"
            setTextColor(0xFFD1D5DB.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(0, dp(8), 0, dp(4))
        }
        val volSeek = SeekBar(context).apply {
            max = 100
            progress = working.originalVolumePercent
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    working = working.copy(originalVolumePercent = progress)
                    volLabel.text = "🔉 Âm lượng giọng nhân vật gốc khi đọc: $progress%"
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
        }

        val voices = controller.getVoiceChoices()
        val currentVoiceLabel = voices.firstOrNull { it.id == (working.voiceId.ifBlank { HsAiDubPreferences.getDefaultVoiceId(context) }) }?.label
            ?: "Đa giọng Nam & Nữ"
        val voiceRow = actionRow("🗣️ Giọng đọc", currentVoiceLabel) { row ->
            val labels = voices.map { it.label }
            val activeId = working.voiceId.ifBlank { HsAiDubPreferences.getDefaultVoiceId(context) }
            val curIdx = voices.indexOfFirst { it.id == activeId }.coerceAtLeast(0)
            act?.showDialog(labels, curIdx, "Chọn giọng thuyết minh AI", true, {}) { idx ->
                val picked = voices[idx]
                working = working.copy(voiceId = picked.id)
                row.text = "🗣️ Giọng đọc: ${picked.label}"
            }
        }

        fun formatSourceSummary(s: HsAiMovieSettings): String = when (s.sourceMode) {
            HsAiSourceMode.FILE -> s.customFileName.ifBlank { s.sourceMode.label }
            HsAiSourceMode.SUB -> availableSubtitles.firstOrNull { it.url == s.selectedTrackUrl }?.name ?: s.sourceMode.label
            else -> s.sourceMode.label
        }

        val sourceRow = actionRow("📥 Nguồn quét dịch", formatSourceSummary(working)) { row ->
            val modes = HsAiSourceMode.entries
            val modeLabels = modes.map { it.label }
            val curIdx = modes.indexOf(working.sourceMode).coerceAtLeast(0)
            act?.showDialog(modeLabels, curIdx, "Chọn nguồn quét dịch & thuyết minh", true, {}) { idx ->
                val picked = modes[idx]
                when (picked) {
                    HsAiSourceMode.FILE -> {
                        working = working.copy(sourceMode = HsAiSourceMode.FILE)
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
                                row.text = "📥 Nguồn quét dịch: ${formatSourceSummary(working)}"
                            }
                        }
                    }
                    else -> {
                        working = working.copy(sourceMode = picked)
                        row.text = "📥 Nguồn quét dịch: ${formatSourceSummary(working)}"
                    }
                }
            }
        }

        val pickFileBtn = actionRow(
            "📂 Nạp file phụ đề từ máy (.srt / .vtt / .ass)",
            working.customFileName.ifBlank { "Bấm để chọn file" },
        ) {
            working = working.copy(sourceMode = HsAiSourceMode.FILE)
            controller.updateSettings(working, restartSession = false)
            onPickSubtitleFile()
        }

        val delayRow = actionRow(
            "⏱️ Tinh chỉnh đồng bộ (Khớp miệng)",
            "${if (working.syncDelayMs >= 0) "+" else ""}${working.syncDelayMs / 1000.0}s",
        ) { row ->
            val presets = listOf(-2000L, -1000L, -500L, -250L, 0L, 250L, 500L, 1000L, 2000L)
            val labels = presets.map { ms -> "${if (ms >= 0) "+" else ""}${ms / 1000.0}s" }
            val idx = presets.indexOfFirst { it == working.syncDelayMs }.let { if (it >= 0) it else 4 }
            act?.showDialog(labels, idx, "Độ trễ giọng đọc & phụ đề", true, {}) { pickedIdx ->
                working = working.copy(syncDelayMs = presets[pickedIdx])
                row.text = "⏱️ Tinh chỉnh đồng bộ: ${labels[pickedIdx]}"
            }
        }

        val serverRow = actionRow("🌐 Server Hugging Face", HsAiDubPreferences.getServerUrl(context)) { row ->
            val input = EditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
                setText(HsAiDubPreferences.getServerUrl(context))
                setTextColor(Color.WHITE)
            }
            AlertDialog.Builder(context)
                .setTitle("Địa chỉ Server Hugging Face Space")
                .setView(input)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.ok) { _, _ ->
                    HsAiDubPreferences.setServerUrl(context, input.text?.toString().orEmpty())
                    row.text = "🌐 Server Hugging Face: ${HsAiDubPreferences.getServerUrl(context)}"
                    controller.prefetchConfigAsync()
                }
                .show()
        }

        content.addView(sectionHeader("CHẾ ĐỘ PHÁT"))
        content.addView(dubToggle)
        content.addView(subToggle)
        content.addView(keepBgmToggle)
        content.addView(volLabel)
        content.addView(volSeek)

        content.addView(sectionHeader("HIỂN THỊ PHỤ ĐỀ"))
        content.addView(neonToggle)
        content.addView(maskToggle)

        content.addView(sectionHeader("GIỌNG ĐỌC & NGUỒN DỊCH"))
        content.addView(voiceRow)
        content.addView(sourceRow)
        content.addView(pickFileBtn)
        content.addView(delayRow)
        content.addView(serverRow)

        val dialog = AlertDialog.Builder(context)
            .setTitle("✨ Suri AI Dịch & Lồng Tiếng")
            .setView(rootScroll)
            .setNeutralButton("🔄 Quét lại") { _, _ ->
                val enabledWorking = working.copy(
                    dubEnabled = true,
                    subVisible = if (!working.subVisible && !working.dubEnabled) true else working.subVisible,
                )
                controller.updateSettings(enabledWorking, restartSession = true, forceRefresh = true)
            }
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton("Áp dụng") { _, _ ->
                controller.updateSettings(working)
            }
            .create()

        dialog.setOnDismissListener { onDismissed() }
        dialog.show()
        return dialog
    }
}

