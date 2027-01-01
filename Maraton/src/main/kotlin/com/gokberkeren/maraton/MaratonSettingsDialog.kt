package com.gokberkeren.maraton

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

object MaratonSettingsDialog {

    private val FALLBACK_OPTIONS = listOf(20, 30, 45, 60)

    fun show(activity: Activity, prefs: MaratonPrefs, onChanged: () -> Unit) {
        if (activity.isFinishing || activity.isDestroyed) return
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = GradientDrawable().apply {
                cornerRadius = 16f * d
                setColor(Color.parseColor("#F50F172A"))
                setStroke((1.5f * d).toInt(), Color.parseColor("#5538BDF8"))
            }
        }

        card.addView(TextView(activity).apply {
            text = "🏁 Maraton Ayarları"
            textSize = 18f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
        })

        // Enable toggle
        val btnToggle = makeButton(activity, "", prefs.enabled, d) {
            prefs.enabled = !prefs.enabled
            onChanged()
        }
        fun refreshToggle() {
            btnToggle.text = if (prefs.enabled) "Durum: Aktif ✓" else "Durum: Devre Dışı ✕"
            btnToggle.background = chipBg(prefs.enabled, d)
        }
        btnToggle.setOnClickListener {
            prefs.enabled = !prefs.enabled
            refreshToggle()
            onChanged()
        }
        refreshToggle()
        card.addView(btnToggle, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(14) })

        // Default fallback duration
        card.addView(TextView(activity).apply {
            text = "Varsayılan Bölüm Süresi (süre bilgisi yoksa)"
            textSize = 12.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        })

        val fallbackRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val fallbackChips = ArrayList<Pair<Int, TextView>>()
        fun refreshFallback() {
            for ((min, tv) in fallbackChips) {
                val sel = prefs.fallbackEpisodeMinutes == min
                tv.background = chipBg(sel, d)
                tv.setTextColor(if (sel) Color.WHITE else Color.parseColor("#CBD5E1"))
            }
        }
        for (min in FALLBACK_OPTIONS) {
            val chip = makeButton(activity, "$min dk", prefs.fallbackEpisodeMinutes == min, d) {
                prefs.fallbackEpisodeMinutes = min
                refreshFallback()
                onChanged()
            }
            fallbackChips.add(min to chip)
            fallbackRow.addView(chip, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginEnd = dp(6) })
        }
        card.addView(fallbackRow)

        // Close button
        val closeBtn = makeButton(activity, "Kapat", false, d) { dialog.dismiss() }
        card.addView(closeBtn, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(18) })

        dialog.setContentView(ScrollView(activity).apply { addView(card) })
        val screenW = activity.resources.displayMetrics.widthPixels
        dialog.window?.setLayout((screenW * 0.85f).toInt().coerceAtMost(dp(420)), ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
    }

    private fun makeButton(
        activity: Activity,
        label: String,
        selected: Boolean,
        d: Float,
        onClick: () -> Unit
    ): TextView {
        fun dp(v: Int) = (v * d).toInt()
        return TextView(activity).apply {
            text = label
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(if (selected) Color.WHITE else Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(9), dp(12), dp(9))
            isFocusable = true
            isClickable = true
            background = chipBg(selected, d)
            setOnClickListener { onClick() }
        }
    }

    private fun chipBg(selected: Boolean, d: Float): StateListDrawable {
        val r = 10f * d
        val normal = GradientDrawable().apply {
            cornerRadius = r
            setColor(if (selected) Color.parseColor("#0284C7") else Color.parseColor("#1E293B"))
            setStroke((1f * d).toInt(), if (selected) Color.parseColor("#38BDF8") else Color.parseColor("#475569"))
        }
        val focused = GradientDrawable().apply {
            cornerRadius = r
            setColor(if (selected) Color.parseColor("#0369A1") else Color.parseColor("#334155"))
            setStroke((2f * d).toInt(), Color.parseColor("#7DD3FC"))
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }
}
