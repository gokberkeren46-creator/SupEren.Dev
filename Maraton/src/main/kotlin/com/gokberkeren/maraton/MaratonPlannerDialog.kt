package com.gokberkeren.maraton

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

object MaratonPlannerDialog {

    private val SPEED_OPTIONS = listOf(1.0f, 1.1f, 1.25f, 1.5f, 2.0f)
    private val DAILY_PRESETS = listOf(1, 2, 3, 5, 8)

    fun show(
        activity: Activity,
        seriesTitle: String,
        seasonEpisodes: List<MarathonEpisodeInfo>,
        allEpisodes: List<MarathonEpisodeInfo>,
        prefs: MaratonPrefs,
        onPrefsChanged: () -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val d = activity.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()

        var useAllSeries = prefs.defaultScopeAllSeries && allEpisodes.size > seasonEpisodes.size
        var dailyCount = prefs.dailyEpisodes
        var speed = prefs.playbackSpeed

        val dialog = Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val rootCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(18), dp(20), dp(18))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 18f * d
                setColor(Color.parseColor("#F50F172A"))
                setStroke((1.5f * d).toInt(), Color.parseColor("#5538BDF8"))
            }
        }

        // Header
        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        titleCol.addView(TextView(activity).apply {
            text = "🏁 Maraton Planlayıcı"
            textSize = 18f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
        })
        titleCol.addView(TextView(activity).apply {
            text = seriesTitle
            textSize = 12.5f
            setTextColor(Color.parseColor("#94A3B8"))
            maxLines = 1
        })
        headerRow.addView(titleCol)

        val closeBtn = createChip(activity, "✕", false, d) { dialog.dismiss() }
        headerRow.addView(closeBtn)
        rootCard.addView(headerRow)

        // Scope Toggle (only show if allEpisodes has more than seasonEpisodes, otherwise show single badge)
        val scopeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        lateinit var btnSeason: TextView
        lateinit var btnAll: TextView

        // Progress section
        val progressLabel = TextView(activity).apply {
            textSize = 12.5f
            setTextColor(Color.parseColor("#CBD5E1"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        val progressTrack = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(8)
            ).apply { topMargin = dp(6) }
            background = GradientDrawable().apply {
                cornerRadius = 4f * d
                setColor(Color.parseColor("#334155"))
            }
        }
        val progressFill = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0f)
            background = GradientDrawable().apply {
                cornerRadius = 4f * d
                setColor(Color.parseColor("#38BDF8"))
            }
        }
        val progressEmpty = View(activity).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        progressTrack.addView(progressFill)
        progressTrack.addView(progressEmpty)

        // Stats cards
        val tvRemainingTime = TextView(activity)
        val tvFinishDate = TextView(activity)
        val tvTodayFinish = TextView(activity)
        val tvNonstopFinish = TextView(activity)

        val statsGrid = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        val row1 = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        row1.addView(createStatCard(activity, "⏱ Toplam Kalan Süre", tvRemainingTime, d, marginEnd = dp(8)))
        row1.addView(createStatCard(activity, "📅 Tahmini Bitiş", tvFinishDate, d, marginEnd = 0))
        statsGrid.addView(row1)

        val row2 = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        row2.addView(createStatCard(activity, "🌙 Bugünkü Hedef", tvTodayFinish, d, marginEnd = dp(8)))
        row2.addView(createStatCard(activity, "⚡ Aralıksız Bitiş", tvNonstopFinish, d, marginEnd = 0))
        statsGrid.addView(row2)

        // Daily episodes selector
        val dailyTitle = TextView(activity).apply {
            text = "Günde kaç bölüm izlersin?"
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        val dailyRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val tvDailyValue = TextView(activity).apply {
            textSize = 15f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#38BDF8"))
            gravity = Gravity.CENTER
            minWidth = dp(40)
        }
        val dailyPresetViews = ArrayList<Pair<Int, TextView>>()

        // Speed selector
        val speedTitle = TextView(activity).apply {
            text = "İzleme Hızı"
            textSize = 13f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#E2E8F0"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        val speedRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        val speedViews = ArrayList<Pair<Float, TextView>>()

        fun updateUI() {
            val list = if (useAllSeries && allEpisodes.isNotEmpty()) allEpisodes else seasonEpisodes
            val stats = MaratonCalculator.calculate(list, dailyCount, speed)

            btnSeason.background = createChipDrawable(!useAllSeries, d)
            btnSeason.setTextColor(if (!useAllSeries) Color.WHITE else Color.parseColor("#94A3B8"))
            btnAll.background = createChipDrawable(useAllSeries, d)
            btnAll.setTextColor(if (useAllSeries) Color.WHITE else Color.parseColor("#94A3B8"))

            progressLabel.text = "İlerleme: ${stats.watchedEpisodes} / ${stats.totalEpisodes} bölüm (%${stats.progressPercent}) • Ort. ${stats.avgEpisodeMinutes} dk"
            val fillWeight = (stats.progressPercent / 100f).coerceIn(0f, 1f)
            (progressFill.layoutParams as LinearLayout.LayoutParams).weight = fillWeight
            (progressEmpty.layoutParams as LinearLayout.LayoutParams).weight = 1f - fillWeight
            progressTrack.requestLayout()

            if (stats.remainingEpisodes <= 0) {
                tvRemainingTime.text = "Tamamlandı 🎉"
                tvFinishDate.text = "0 gün kaldı"
                tvTodayFinish.text = "—"
                tvNonstopFinish.text = "—"
            } else {
                tvRemainingTime.text = "${MaratonCalculator.formatDuration(stats.effectiveRemainingMinutes)} (${stats.remainingEpisodes} blm)"
                tvFinishDate.text = "${stats.daysToFinish} günde • ${stats.finishDateLabel}"
                tvTodayFinish.text = "${stats.todayEpisodesCount} blm → ${stats.todayFinishTimeLabel}"
                tvNonstopFinish.text = "Şimdi başla → ${stats.nonstopFinishTimeLabel}"
            }

            tvDailyValue.text = "$dailyCount"
            for ((v, chip) in dailyPresetViews) {
                val sel = v == dailyCount
                chip.background = createChipDrawable(sel, d)
                chip.setTextColor(if (sel) Color.WHITE else Color.parseColor("#CBD5E1"))
            }
            for ((spVal, chip) in speedViews) {
                val sel = kotlin.math.abs(spVal - speed) < 0.01f
                chip.background = createChipDrawable(sel, d)
                chip.setTextColor(if (sel) Color.WHITE else Color.parseColor("#CBD5E1"))
            }
        }

        btnSeason = createChip(activity, "Bu Sezon (${seasonEpisodes.size})", !useAllSeries, d) {
            useAllSeries = false
            prefs.defaultScopeAllSeries = false
            onPrefsChanged()
            updateUI()
        }
        btnAll = createChip(activity, "Tüm Dizi (${allEpisodes.size})", useAllSeries, d) {
            useAllSeries = true
            prefs.defaultScopeAllSeries = true
            onPrefsChanged()
            updateUI()
        }
        scopeRow.addView(btnSeason, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(8) })
        scopeRow.addView(btnAll)

        // Daily controls: − [val] + | presets
        val btnMinus = createChip(activity, "−", false, d) {
            if (dailyCount > 1) {
                dailyCount--
                prefs.dailyEpisodes = dailyCount
                onPrefsChanged()
                updateUI()
            }
        }
        val btnPlus = createChip(activity, "+", false, d) {
            if (dailyCount < 10) {
                dailyCount++
                prefs.dailyEpisodes = dailyCount
                onPrefsChanged()
                updateUI()
            }
        }
        dailyRow.addView(btnMinus)
        dailyRow.addView(tvDailyValue)
        dailyRow.addView(btnPlus, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(10) })

        for (preset in DAILY_PRESETS) {
            val chip = createChip(activity, "$preset", preset == dailyCount, d) {
                dailyCount = preset
                prefs.dailyEpisodes = dailyCount
                onPrefsChanged()
                updateUI()
            }
            dailyPresetViews.add(preset to chip)
            dailyRow.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) })
        }

        // Speed chips
        for (spVal in SPEED_OPTIONS) {
            val label = if (spVal == 1.0f) "1x" else if (spVal == 2.0f) "2x" else "${spVal}x"
            val chip = createChip(activity, label, kotlin.math.abs(spVal - speed) < 0.01f, d) {
                speed = spVal
                prefs.playbackSpeed = speed
                onPrefsChanged()
                updateUI()
            }
            speedViews.add(spVal to chip)
            speedRow.addView(chip, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) })
        }

        rootCard.addView(scopeRow)
        rootCard.addView(progressLabel)
        rootCard.addView(progressTrack)
        rootCard.addView(statsGrid)
        rootCard.addView(dailyTitle)
        rootCard.addView(dailyRow)
        rootCard.addView(speedTitle)
        rootCard.addView(speedRow)

        val scroll = ScrollView(activity).apply {
            addView(rootCard)
        }
        dialog.setContentView(scroll)

        val screenW = activity.resources.displayMetrics.widthPixels
        val dialogW = (screenW * 0.90f).toInt().coerceAtMost(dp(520))
        dialog.window?.setLayout(dialogW, ViewGroup.LayoutParams.WRAP_CONTENT)

        updateUI()
        dialog.show()
    }

    private fun createStatCard(
        activity: Activity,
        label: String,
        valueView: TextView,
        d: Float,
        marginEnd: Int
    ): LinearLayout {
        fun dp(v: Int) = (v * d).toInt()
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                this.marginEnd = marginEnd
            }
            background = GradientDrawable().apply {
                cornerRadius = 12f * d
                setColor(Color.parseColor("#1E293B"))
                setStroke((1f * d).toInt(), Color.parseColor("#334155"))
            }
            addView(TextView(activity).apply {
                text = label
                textSize = 11f
                setTextColor(Color.parseColor("#94A3B8"))
            })
            valueView.apply {
                textSize = 13.5f
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(Color.WHITE)
                setPadding(0, dp(4), 0, 0)
            }
            addView(valueView)
        }
    }

    private fun createChip(
        activity: Activity,
        text: String,
        selected: Boolean,
        d: Float,
        onClick: () -> Unit
    ): TextView {
        fun dp(v: Int) = (v * d).toInt()
        return TextView(activity).apply {
            this.text = text
            textSize = 12.5f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(if (selected) Color.WHITE else Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setPadding(dp(11), dp(6), dp(11), dp(6))
            isFocusable = true
            isClickable = true
            background = createChipDrawable(selected, d)
            setOnClickListener { onClick() }
        }
    }

    private fun createChipDrawable(selected: Boolean, d: Float): StateListDrawable {
        val radius = 10f * d
        val normal = GradientDrawable().apply {
            cornerRadius = radius
            setColor(if (selected) Color.parseColor("#0284C7") else Color.parseColor("#1E293B"))
            setStroke((1f * d).toInt(), if (selected) Color.parseColor("#38BDF8") else Color.parseColor("#475569"))
        }
        val focused = GradientDrawable().apply {
            cornerRadius = radius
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
