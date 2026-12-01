package com.lagradost.cloudstream3.hs.diagnostics

import android.content.Intent
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.lagradost.cloudstream3.R

class HsDiagnosticsActivity : AppCompatActivity() {
    private lateinit var reportView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = getString(R.string.hs_q10_diagnostics)
        val density = resources.displayMetrics.density
        fun dp(value: Int) = (value * density).toInt()

        reportView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 15f
            setTextIsSelectable(true)
            isFocusable = true
        }
        val refresh = Button(this).apply {
            text = getString(R.string.hs_refresh_report)
            isFocusable = true
            setOnClickListener { refresh() }
        }
        val share = Button(this).apply {
            text = getString(R.string.hs_share_report)
            isFocusable = true
            setOnClickListener {
                val report = HsPlayerDiagnostics.report(this@HsDiagnosticsActivity)
                startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_SUBJECT, "HS Stream diagnostics")
                    putExtra(Intent.EXTRA_TEXT, report)
                }, getString(R.string.hs_share_report)))
            }
        }

        val copy = Button(this).apply {
            text = getString(R.string.hs_copy_diagnostics)
            setOnClickListener {
                getSystemService(ClipboardManager::class.java)?.setPrimaryClip(
                    ClipData.newPlainText("HS Stream", HsPlayerDiagnostics.report(this@HsDiagnosticsActivity))
                )
                Toast.makeText(this@HsDiagnosticsActivity, R.string.hs_diagnostics_copied, Toast.LENGTH_SHORT).show()
            }
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            addView(refresh, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(copy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(share, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(20))
            addView(actions)
            addView(reportView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(16)
            })
        }
        setContentView(ScrollView(this).apply { addView(content) })
        refresh()
        refresh.requestFocus()
    }

    private fun refresh() {
        reportView.text = HsPlayerDiagnostics.report(this)
    }
}
