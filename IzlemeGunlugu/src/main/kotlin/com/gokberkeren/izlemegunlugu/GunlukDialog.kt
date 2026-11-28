package com.gokberkeren.izlemegunlugu

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.min

object GunlukDialog {

    private const val COLOR_BG = 0xF7101522.toInt()
    private const val COLOR_CARD = 0xFF1A2236.toInt()
    private const val COLOR_STROKE = 0xFF2B3654.toInt()
    private const val COLOR_PRIMARY = 0xFF10B981.toInt()
    private const val COLOR_PRIMARY_FOCUS = 0xFF34D399.toInt()
    private const val COLOR_INDIGO = 0xFF6366F1.toInt()
    private const val COLOR_INDIGO_FOCUS = 0xFF818CF8.toInt()
    private const val COLOR_MUTED = 0xFF252F47.toInt()
    private const val COLOR_MUTED_FOCUS = 0xFF364566.toInt()

    fun show(activity: Activity, prefs: GunlukPrefs, store: WatchLogStore) {
        if (activity.isFinishing || activity.isDestroyed) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val dm = activity.resources.displayMetrics
        val d = dm.density
        fun dp(v: Int): Int = (v * d).toInt()

        fun cardBg(color: Int = COLOR_CARD, stroke: Int = COLOR_STROKE, rDp: Int = 12): GradientDrawable {
            return GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(rDp).toFloat()
                if (stroke != 0) setStroke(dp(1), stroke)
            }
        }

        fun focusBtn(normal: Int, focused: Int): StateListDrawable {
            val n = cardBg(normal, 0, 9)
            val f = GradientDrawable().apply {
                setColor(focused)
                cornerRadius = dp(9).toFloat()
                setStroke(dp(2), Color.WHITE)
            }
            return StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_focused), f)
                addState(intArrayOf(android.R.attr.state_pressed), f)
                addState(intArrayOf(), n)
            }
        }

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(COLOR_BG, COLOR_STROKE, 16)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        // Header
        val titleTv = TextView(activity).apply {
            text = "📊 İzleme Günlüğü"
            textSize = 17f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
        }
        val statusTv = TextView(activity).apply {
            text = "⏳ Kayıtlar yükleniyor..."
            textSize = 11f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, dp(2), 0, dp(10))
        }
        root.addView(titleTv)
        root.addView(statusTv)

        // Top 3 Summary KPI cards
        val kpiRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        fun makeKpiBox(label: String): Pair<LinearLayout, TextView> {
            val box = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                background = cardBg()
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(3)
                    marginEnd = dp(3)
                }
            }
            val valTv = TextView(activity).apply {
                text = "0 dk"
                textSize = 14.5f
                setTextColor(0xFF34D399.toInt())
                setTypeface(typeface, Typeface.BOLD)
            }
            val lblTv = TextView(activity).apply {
                text = label
                textSize = 10f
                setTextColor(0xFFAAB4CF.toInt())
            }
            box.addView(valTv)
            box.addView(lblTv)
            return box to valTv
        }

        val (todayBox, todayVal) = makeKpiBox("BUGÜN")
        val (weekBox, weekVal) = makeKpiBox("SON 7 GÜN")
        val (totalBox, totalVal) = makeKpiBox("TOPLAM")
        kpiRow.addView(todayBox)
        kpiRow.addView(weekBox)
        kpiRow.addView(totalBox)
        root.addView(kpiRow)

        // 7-day mini bar chart container
        val chartCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg()
            setPadding(dp(10), dp(8), dp(10), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        chartCard.addView(TextView(activity).apply {
            text = "SON 7 GÜN AKTİVİTESİ"
            textSize = 10f
            setTextColor(0xFF94A3B8.toInt())
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        })
        val barsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        chartCard.addView(barsRow)
        root.addView(chartCard)

        // Collapsible Cloud Sync Settings Panel
        val settingsPanel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = cardBg(0xFF151D30.toInt(), COLOR_INDIGO, 12)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        settingsPanel.addView(TextView(activity).apply {
            text = "☁️ Cihazlar Arası Bulut Senkron (Senkron ile aynı kodu kullanabilirsiniz)"
            textSize = 11f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        })
        val serverInputEt = EditText(activity).apply {
            hint = "Sunucu Kısa Kodu veya Firebase URL"
            setHintTextColor(0xFF64748B.toInt())
            setText(prefs.serverInput)
            setTextColor(Color.WHITE)
            textSize = 12f
            setSingleLine(true)
            background = cardBg(0xFF0E1320.toInt(), COLOR_STROKE, 8)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val pinInputEt = EditText(activity).apply {
            hint = "6 Haneli Profil PIN (ör. 123456)"
            setHintTextColor(0xFF64748B.toInt())
            setText(prefs.profilePin)
            setTextColor(Color.WHITE)
            textSize = 12f
            inputType = InputType.TYPE_CLASS_NUMBER
            setSingleLine(true)
            background = cardBg(0xFF0E1320.toInt(), COLOR_STROKE, 8)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) }
        }
        val devNameEt = EditText(activity).apply {
            hint = "Bu Cihazın Adı (ör. Salon TV / Tablet)"
            setHintTextColor(0xFF64748B.toInt())
            setText(prefs.deviceLabel)
            setTextColor(Color.WHITE)
            textSize = 12f
            setSingleLine(true)
            background = cardBg(0xFF0E1320.toInt(), COLOR_STROKE, 8)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        val saveSyncBtn = Button(activity).apply {
            text = "💾 Kaydet ve Cihazları Eşitle"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = focusBtn(COLOR_PRIMARY, COLOR_PRIMARY_FOCUS)
            isFocusable = true
        }
        settingsPanel.addView(serverInputEt)
        settingsPanel.addView(pinInputEt)
        settingsPanel.addView(devNameEt)
        settingsPanel.addView(saveSyncBtn)
        root.addView(settingsPanel)

        // Daily history list container
        val historyBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(historyBox)

        // Bottom action buttons
        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val syncNowBtn = Button(activity).apply {
            text = "🔄 Eşitle"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = focusBtn(COLOR_PRIMARY, COLOR_PRIMARY_FOCUS)
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(5)
            }
        }
        val configBtn = Button(activity).apply {
            text = "☁️ Bulut Ayarı"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = focusBtn(COLOR_INDIGO, COLOR_INDIGO_FOCUS)
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.1f).apply {
                marginEnd = dp(5)
            }
        }
        val closeBtn = Button(activity).apply {
            text = "Kapat"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = focusBtn(COLOR_MUTED, COLOR_MUTED_FOCUS)
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.8f)
        }
        actionsRow.addView(syncNowBtn)
        actionsRow.addView(configBtn)
        actionsRow.addView(closeBtn)
        root.addView(actionsRow)

        fun renderSummary(summary: WatchSummary) {
            statusTv.text = summary.syncStatusText
            todayVal.text = formatDuration(summary.todaySeconds)
            weekVal.text = formatDuration(summary.weekSeconds)
            totalVal.text = formatDuration(summary.totalSeconds)

            // Render 7-day bars
            barsRow.removeAllViews()
            val maxSec = summary.last7Days.maxOfOrNull { it.second }?.coerceAtLeast(60L) ?: 60L
            summary.last7Days.forEach { (dayLbl, sec) ->
                val col = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val mins = sec / 60L
                val minTv = TextView(activity).apply {
                    text = if (mins > 0) "${mins}d" else ""
                    textSize = 9f
                    setTextColor(0xFFCBD5E1.toInt())
                }
                val ratio = (sec.toFloat() / maxSec.toFloat()).coerceIn(0.08f, 1f)
                val barH = (dp(44) * ratio).toInt().coerceAtLeast(dp(4))
                val barView = View(activity).apply {
                    background = GradientDrawable().apply {
                        setColor(if (sec > 0L) COLOR_PRIMARY else 0xFF27324B.toInt())
                        cornerRadius = dp(4).toFloat()
                    }
                    layoutParams = LinearLayout.LayoutParams(dp(14), barH).apply {
                        topMargin = dp(2)
                        bottomMargin = dp(3)
                    }
                }
                val dTv = TextView(activity).apply {
                    text = dayLbl
                    textSize = 9.5f
                    setTextColor(0xFF94A3B8.toInt())
                    maxLines = 1
                }
                col.addView(minTv)
                col.addView(barView)
                col.addView(dTv)
                barsRow.addView(col)
            }

            // Render daily buckets
            historyBox.removeAllViews()
            if (summary.dailyBuckets.isEmpty()) {
                historyBox.addView(TextView(activity).apply {
                    text = "Henüz kayıtlı bir izleme yok. Bir film veya dizi izlediğinizde gün ve dakika bazında burada listelenecek."
                    textSize = 12f
                    setTextColor(0xFF94A3B8.toInt())
                    background = cardBg()
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                })
                return
            }

            summary.dailyBuckets.forEach { bucket ->
                val dayCard = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    background = cardBg()
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = dp(8) }
                }

                val dayHeader = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 0, 0, dp(5))
                }
                dayHeader.addView(TextView(activity).apply {
                    text = "📅 ${bucket.displayDate}"
                    textSize = 12f
                    setTextColor(Color.WHITE)
                    setTypeface(typeface, Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                dayHeader.addView(TextView(activity).apply {
                    text = formatDuration(bucket.totalSeconds)
                    textSize = 11.5f
                    setTextColor(0xFF34D399.toInt())
                    setTypeface(typeface, Typeface.BOLD)
                })
                dayCard.addView(dayHeader)

                bucket.items.forEach { entry ->
                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(3), 0, dp(3))
                    }
                    val fullName = if (entry.episodeLabel.isNotBlank()) {
                        "${entry.title} • ${entry.episodeLabel}"
                    } else {
                        entry.title
                    }
                    row.addView(TextView(activity).apply {
                        text = "• $fullName"
                        textSize = 11.5f
                        setTextColor(0xFFE2E8F0.toInt())
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(6)
                        }
                    })
                    val devShort = if (entry.deviceLabel.contains("TV", ignoreCase = true)) "📺 TV" else "📱 Tablet"
                    row.addView(TextView(activity).apply {
                        text = "$devShort  ${formatDuration(entry.watchedSeconds)}"
                        textSize = 10.5f
                        setTextColor(0xFF94A3B8.toInt())
                    })
                    dayCard.addView(row)
                }

                historyBox.addView(dayCard)
            }
        }

        fun refreshData(pullCloud: Boolean) {
            scope.launch {
                val localSnap = store.syncAndBuildSummary(pullRemote = false)
                renderSummary(localSnap)
                if (pullCloud && prefs.isSyncConfigured()) {
                    statusTv.text = "🔄 Bulut ile eşitleniyor..."
                    val synced = store.syncAndBuildSummary(pullRemote = true)
                    renderSummary(synced)
                }
            }
        }

        syncNowBtn.setOnClickListener {
            if (!prefs.isSyncConfigured()) {
                settingsPanel.visibility = View.VISIBLE
                Toast.makeText(activity, "Önce Kısa Kod ve 6 haneli PIN girin", Toast.LENGTH_SHORT).show()
            } else {
                refreshData(pullCloud = true)
            }
        }
        configBtn.setOnClickListener {
            settingsPanel.visibility = if (settingsPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        saveSyncBtn.setOnClickListener {
            prefs.serverInput = serverInputEt.text?.toString().orEmpty()
            prefs.profilePin = pinInputEt.text?.toString().orEmpty()
            val customDev = devNameEt.text?.toString()?.trim().orEmpty()
            if (customDev.isNotEmpty()) prefs.deviceLabel = customDev
            settingsPanel.visibility = View.GONE
            refreshData(pullCloud = true)
        }

        val scroll = ScrollView(activity).apply { addView(root) }
        val dialog = AlertDialog.Builder(activity).setView(scroll).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        closeBtn.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener { scope.cancel() }

        dialog.show()
        val targetWidth = min(dp(560), (dm.widthPixels * 0.90f).toInt())
        dialog.window?.setLayout(targetWidth, WindowManager.LayoutParams.WRAP_CONTENT)
        closeBtn.requestFocus()

        refreshData(pullCloud = true)
    }

    private fun formatDuration(seconds: Long): String {
        val totalMins = (seconds + 29L) / 60L
        if (totalMins <= 0L) return "0 dk"
        val h = totalMins / 60L
        val m = totalMins % 60L
        return when {
            h > 0L && m > 0L -> "${h}s ${m}dk"
            h > 0L -> "${h} saat"
            else -> "$m dk"
        }
    }
}
