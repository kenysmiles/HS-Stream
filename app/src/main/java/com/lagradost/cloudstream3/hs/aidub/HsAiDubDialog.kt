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
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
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
            setTextColor(0xFFFFFFFF.toInt())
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
                setColor(0xFF1F2937.toInt())
                setStroke(dp(2), Color.WHITE)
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
        lateinit var duckingToggle: CheckBox
        lateinit var neonToggle: CheckBox
        lateinit var maskToggle: CheckBox

        val dubToggle = checkRow("Bật Thuyết minh AI (Lưu riêng bộ phim này)", working.dubEnabled) { checked ->
            working = working.copy(
                dubEnabled = checked,
                subVisible = if (checked && !working.subVisible) true else working.subVisible,
            )
            if (checked && !subToggle.isChecked) subToggle.isChecked = true
        }
        subToggle = checkRow("Hiển thị Phụ đề Vietsub AI", working.subVisible) { checked ->
            working = working.copy(subVisible = checked)
        }
        duckingToggle = checkRow("Hạ âm lượng video gốc khi thuyết minh", working.duckingEnabled) { checked ->
            working = working.copy(duckingEnabled = checked)
            controller.previewOriginalVolume(checked, working.originalVolumePercent)
        }
        neonToggle = checkRow("Chữ phụ đề sáng Neon nổi bật", working.neonText) { checked ->
            working = working.copy(neonText = checked)
        }
        maskToggle = checkRow("Hộp đen che chữ sub cũ trên phim", working.maskHardsubBox) { checked ->
            working = working.copy(maskHardsubBox = checked)
        }

        val volLabel = TextView(context).apply {
            text = "Âm lượng video gốc khi thuyết minh: ${working.originalVolumePercent}%"
            setTextColor(0xFFD1D5DB.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setPadding(0, dp(8), 0, dp(4))
        }
        val volSeek = SeekBar(context).apply {
            max = 100
            progress = working.originalVolumePercent
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val snapped = ((progress + 2) / 5) * 5
                    working = working.copy(originalVolumePercent = snapped.coerceIn(0, 100))
                    volLabel.text = "Âm lượng video gốc khi thuyết minh: ${working.originalVolumePercent}%"
                    if (fromUser) {
                        if (working.originalVolumePercent < 100 && !working.duckingEnabled) {
                            working = working.copy(duckingEnabled = true)
                            duckingToggle.isChecked = true
                        }
                        controller.previewOriginalVolume(working.duckingEnabled, working.originalVolumePercent)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) = Unit
                override fun onStopTrackingTouch(seekBar: SeekBar?) = Unit
            })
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
        val maleVoiceRow = actionRow("Giọng Nam (Đa giọng)", maleVoiceLabel) { row ->
            val labels = singleVoices.map { it.formattedTitle() }
            val curMaleId = controller.effectiveMultiVoicePair(working).first
            val curIdx = singleVoices.indexOfFirst { it.id == curMaleId }.coerceAtLeast(0)
            act?.showDialog(labels, curIdx, "Chọn giọng Nam (Đa giọng AI)", true, {}) { idx ->
                val picked = singleVoices[idx]
                working = working.copy(multiMaleVoice = picked.id)
                row.text = "Giọng Nam (Đa giọng): ${picked.formattedTitle()}"
            }
        }
        val femaleVoiceRow = actionRow("Giọng Nữ (Đa giọng)", femaleVoiceLabel) { row ->
            val labels = singleVoices.map { it.formattedTitle() }
            val curFemaleId = controller.effectiveMultiVoicePair(working).second
            val curIdx = singleVoices.indexOfFirst { it.id == curFemaleId }.coerceAtLeast(0)
            act?.showDialog(labels, curIdx, "Chọn giọng Nữ (Đa giọng AI)", true, {}) { idx ->
                val picked = singleVoices[idx]
                working = working.copy(multiFemaleVoice = picked.id)
                row.text = "Giọng Nữ (Đa giọng): ${picked.formattedTitle()}"
            }
        }
        fun syncMultiPairVisibility(voiceId: String) {
            val show = voiceId.equals(HsAiDefaultVoices.AUTO_MULTI_VOICE_ID, ignoreCase = true)
            maleVoiceRow.visibility = if (show) View.VISIBLE else View.GONE
            femaleVoiceRow.visibility = if (show) View.VISIBLE else View.GONE
        }
        syncMultiPairVisibility(activeVoiceId)

        val voiceRow = actionRow("Giọng đọc", currentVoiceLabel) { row ->
            val labels = voices.map { it.formattedTitle() }
            val curId = working.voiceId.trim()
                .takeIf { it.isNotBlank() && voices.any { v -> v.id == it } }
                ?: controller.effectiveVoiceId()
            val curIdx = voices.indexOfFirst { it.id == curId }.coerceAtLeast(0)
            act?.showDialog(labels, curIdx, "Chọn giọng thuyết minh AI", true, {}) { idx ->
                val picked = voices[idx]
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
                row.text = "Giọng đọc: ${picked.formattedTitle()}"
                syncMultiPairVisibility(picked.id)
            }
        }

        val emotionRow = actionRow("Biểu cảm giọng đọc", working.emotionMode.label) { row ->
            val modes = HsAiEmotionMode.entries
            val modeLabels = modes.map { it.label }
            val curIdx = modes.indexOf(working.emotionMode).coerceAtLeast(0)
            act?.showDialog(modeLabels, curIdx, "Biểu cảm giọng đọc", true, {}) { idx ->
                val picked = modes[idx]
                working = working.copy(emotionMode = picked)
                row.text = "Biểu cảm giọng đọc: ${picked.label}"
            }
        }

        fun formatSourceSummary(s: HsAiMovieSettings): String = when (s.sourceMode) {
            HsAiSourceMode.FILE -> s.customFileName.ifBlank { s.sourceMode.label }
            HsAiSourceMode.SUB -> availableSubtitles.firstOrNull { it.url == s.selectedTrackUrl }?.name ?: s.sourceMode.label
            else -> s.sourceMode.label
        }

        val sourceRow = actionRow("Nguồn quét dịch", formatSourceSummary(working)) { row ->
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
                                row.text = "Nguồn quét dịch: ${formatSourceSummary(working)}"
                            }
                        }
                    }
                    else -> {
                        working = working.copy(sourceMode = picked)
                        row.text = "Nguồn quét dịch: ${formatSourceSummary(working)}"
                    }
                }
            }
        }

        val ocrRegionRow = actionRow("Vùng quét chữ Vietsub", working.ocrRegionMode.label) { row ->
            val modes = HsAiOcrRegionMode.entries
            val modeLabels = modes.map { it.label }
            val curIdx = modes.indexOf(working.ocrRegionMode).coerceAtLeast(0)
            act?.showDialog(modeLabels, curIdx, "Vùng quét chữ Vietsub trên màn hình", true, {}) { idx ->
                val picked = modes[idx]
                working = working.copy(ocrRegionMode = picked)
                row.text = "Vùng quét chữ Vietsub: ${picked.label}"
            }
        }

        val pickFileBtn = actionRow(
            "Nạp file phụ đề từ máy (.srt / .vtt / .ass)",
            working.customFileName.ifBlank { "Bấm để chọn file" },
        ) {
            working = working.copy(sourceMode = HsAiSourceMode.FILE)
            controller.updateSettings(working, restartSession = false)
            onPickSubtitleFile()
        }

        val delayRow = actionRow(
            "Tinh chỉnh đồng bộ (Khớp miệng)",
            "${if (working.syncDelayMs >= 0) "+" else ""}${working.syncDelayMs / 1000.0}s",
        ) { row ->
            val presets = listOf(-2000L, -1000L, -500L, -250L, 0L, 250L, 500L, 1000L, 2000L)
            val labels = presets.map { ms -> "${if (ms >= 0) "+" else ""}${ms / 1000.0}s" }
            val idx = presets.indexOfFirst { it == working.syncDelayMs }.let { if (it >= 0) it else 4 }
            act?.showDialog(labels, idx, "Độ trễ giọng đọc & phụ đề", true, {}) { pickedIdx ->
                working = working.copy(syncDelayMs = presets[pickedIdx])
                row.text = "Tinh chỉnh đồng bộ: ${labels[pickedIdx]}"
            }
        }

        val serverRow = actionRow("Server Hugging Face", HsAiDubPreferences.getServerUrl(context)) { row ->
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
                    row.text = "Server Hugging Face: ${HsAiDubPreferences.getServerUrl(context)}"
                    controller.prefetchConfigAsync()
                }
                .show()
        }

        content.addView(sectionHeader("CHẾ ĐỘ PHÁT"))
        content.addView(dubToggle)
        content.addView(subToggle)
        content.addView(duckingToggle)
        content.addView(volLabel)
        content.addView(volSeek)

        content.addView(sectionHeader("HIỂN THỊ PHỤ ĐỀ"))
        content.addView(neonToggle)
        content.addView(maskToggle)

        content.addView(sectionHeader("GIỌNG ĐỌC & NGUỒN DỊCH"))
        content.addView(voiceRow)
        content.addView(maleVoiceRow)
        content.addView(femaleVoiceRow)
        content.addView(emotionRow)
        content.addView(sourceRow)
        content.addView(ocrRegionRow)
        content.addView(pickFileBtn)
        content.addView(delayRow)
        content.addView(serverRow)

        val dialogIcon = ContextCompat.getDrawable(context, R.drawable.ic_hs_ai_dub_24)?.mutate()?.apply {
            setTint(Color.WHITE)
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle("Suri AI Dịch & Lồng Tiếng")
            .apply { if (dialogIcon != null) setIcon(dialogIcon) }
            .setView(rootScroll)
            .setNeutralButton("Quét lại") { _, _ ->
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

        dialog.setOnDismissListener {
            val saved = controller.movieSettings
            controller.previewOriginalVolume(saved.duckingEnabled, saved.originalVolumePercent)
            onDismissed()
        }
        dialog.show()
        return dialog
    }
}
