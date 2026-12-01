package com.lagradost.cloudstream3.hs.skip

import android.app.Activity
import android.content.Context
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.lagradost.cloudstream3.R

object HsSkipSettingsDialogs {
    fun showIntro(
        context: Context,
        movieId: String,
        movieName: String,
        onSaved: (HsSkipSettings) -> Unit = {},
    ) {
        HsSkipSettingsRepository.loadLatest(movieId) { stored ->
            if (!context.canShowDialog()) return@loadLatest
            val current = stored ?: HsSkipSettings(movieId = movieId, movieName = movieName)
            val start = numberField(context, R.string.hs_skip_intro_start, current.skipIntroStartSeconds)
            val end = numberField(context, R.string.hs_skip_intro_end, current.skipIntroDurationSeconds)
            val autoSkip = CheckBox(context).apply {
                setText(R.string.hs_auto_skip_intro)
                isChecked = current.autoSkipIntroEnabled
            }
            val views = buildList {
                if (current.isCommunitySuggestion) {
                    add(
                        android.widget.TextView(context).apply {
                            text = "Đang dùng mốc gợi ý từ cộng đồng. Bấm OK để lưu riêng cho tài khoản của bạn."
                            textSize = 13f
                            setPadding(0, 0, 0, (8 * resources.displayMetrics.density).toInt())
                        }
                    )
                }
                add(start)
                add(end)
                add(autoSkip)
            }.toTypedArray()
            val content = verticalContent(context, *views)
            val dialog = AlertDialog.Builder(context)
                .setTitle(R.string.hs_skip_intro)
                .setView(content)
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.ok, null)
                .create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val startSeconds = start.nonNegativeSeconds()
                    val endSeconds = end.nonNegativeSeconds()
                    if (endSeconds < startSeconds) {
                        end.error = context.getString(R.string.hs_skip_invalid_range)
                        return@setOnClickListener
                    }
                    val saved = current.copy(
                        movieName = movieName.ifBlank { current.movieName },
                        skipIntroStartSeconds = startSeconds,
                        skipIntroDurationSeconds = endSeconds,
                        autoSkipIntroEnabled = autoSkip.isChecked,
                    )
                    save(context, saved, onSaved)
                    dialog.dismiss()
                }
            }
            dialog.show()
        }
    }

    fun showAd(
        context: Context,
        movieId: String,
        movieName: String,
        onSaved: (HsSkipSettings) -> Unit = {},
    ) {
        HsSkipSettingsRepository.loadLatest(movieId) { stored ->
            if (!context.canShowDialog()) return@loadLatest
            val current = stored ?: HsSkipSettings(movieId = movieId, movieName = movieName)
            val seconds = numberField(context, R.string.hs_skip_ad_duration, current.skipAdDurationSeconds)
            val dialog = AlertDialog.Builder(context)
                .setTitle(R.string.hs_skip_ad)
                .setView(verticalContent(context, seconds))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.ok, null)
                .create()
            dialog.setOnShowListener {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val saved = current.copy(
                        movieName = movieName.ifBlank { current.movieName },
                        skipAdDurationSeconds = seconds.nonNegativeSeconds(),
                    )
                    save(context, saved, onSaved)
                    dialog.dismiss()
                }
            }
            dialog.show()
        }
    }

    fun showChooser(
        context: Context,
        movieId: String,
        movieName: String,
        onSaved: (HsSkipSettings) -> Unit = {},
    ) {
        AlertDialog.Builder(context)
            .setTitle(R.string.hs_skip_settings_title)
            .setItems(arrayOf(
                context.getString(R.string.hs_skip_intro),
                context.getString(R.string.hs_skip_ad),
            )) { _, which ->
                when (which) {
                    0 -> showIntro(context, movieId, movieName, onSaved)
                    1 -> showAd(context, movieId, movieName, onSaved)
                }
            }
            .show()
    }

    private fun save(
        context: Context,
        settings: HsSkipSettings,
        onSaved: (HsSkipSettings) -> Unit,
    ) {
        onSaved(settings)
        HsSkipSettingsRepository.save(settings) { result ->
            Toast.makeText(
                context,
                if (result.isSuccess) R.string.hs_skip_saved else R.string.hs_skip_sync_failed,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    private fun numberField(context: Context, hint: Int, value: Int) = EditText(context).apply {
        setHint(hint)
        inputType = InputType.TYPE_CLASS_NUMBER
        setText(value.toString())
        selectAll()
    }

    private fun verticalContent(context: Context, vararg views: android.view.View) =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padding = (24 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding / 3, padding, 0)
            views.forEach(::addView)
        }

    private fun EditText.nonNegativeSeconds(): Int =
        text.toString().toIntOrNull()?.coerceAtLeast(0) ?: 0

    private fun Context.canShowDialog(): Boolean {
        val activity = this as? Activity ?: return true
        return !activity.isFinishing && !activity.isDestroyed
    }
}
