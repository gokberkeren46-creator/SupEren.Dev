package com.gokberkeren.hiztesti

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.lagradost.cloudstream3.utils.ExtractorLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.math.min

object SpeedTestDialog {

    private const val COLOR_BG = 0xF7101522.toInt()
    private const val COLOR_CARD = 0xFF1A2236.toInt()
    private const val COLOR_STROKE = 0xFF2B3654.toInt()
    private const val COLOR_PRIMARY = 0xFF6366F1.toInt()
    private const val COLOR_PRIMARY_FOCUS = 0xFF818CF8.toInt()
    private const val COLOR_MUTED = 0xFF252F47.toInt()
    private const val COLOR_MUTED_FOCUS = 0xFF364566.toInt()

    fun show(
        activity: Activity,
        links: List<ExtractorLink>,
        currentLinkName: String?,
        engine: SpeedProbeEngine,
        onSelectLink: (ExtractorLink) -> Unit
    ) {
        if (activity.isFinishing || activity.isDestroyed) return
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        var probeJob: Job? = null

        val dm = activity.resources.displayMetrics
        val d = dm.density
        fun dp(v: Int): Int = (v * d).toInt()

        fun cardBg(color: Int = COLOR_CARD, stroke: Int = COLOR_STROKE, rDp: Int = 11): GradientDrawable {
            return GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(rDp).toFloat()
                if (stroke != 0) setStroke(dp(1), stroke)
            }
        }

        fun focusBtn(normal: Int, focused: Int, strokeColor: Int = 0): StateListDrawable {
            val n = GradientDrawable().apply {
                setColor(normal)
                cornerRadius = dp(9).toFloat()
                if (strokeColor != 0) setStroke(dp(1), strokeColor)
            }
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
            background = cardBg(COLOR_BG, COLOR_STROKE, 15)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }

        root.addView(TextView(activity).apply {
            text = "⚡ Sunucu Hız Testi"
            textSize = 16.5f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
        })
        val subTv = TextView(activity).apply {
            text = "${links.size} kaynak sunucu paralel test ediliyor..."
            textSize = 11f
            setTextColor(0xFF94A3B8.toInt())
            setPadding(0, dp(2), 0, dp(10))
        }
        root.addView(subTv)

        val loadingBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0, dp(18), 0, dp(18))
        }
        loadingBox.addView(ProgressBar(activity))
        root.addView(loadingBox)

        val listBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        root.addView(listBox)

        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val retestBtn = Button(activity).apply {
            text = "🔄 Tekrar Test Et"
            isAllCaps = false
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = focusBtn(COLOR_PRIMARY, COLOR_PRIMARY_FOCUS)
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1.2f).apply {
                marginEnd = dp(6)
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
        actionsRow.addView(retestBtn)
        actionsRow.addView(closeBtn)
        root.addView(actionsRow)

        val scroll = ScrollView(activity).apply { addView(root) }
        val dialog = AlertDialog.Builder(activity).setView(scroll).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        fun runProbe() {
            listBox.visibility = View.GONE
            listBox.removeAllViews()
            loadingBox.visibility = View.VISIBLE
            subTv.text = "${links.size} kaynak sunucu paralel test ediliyor..."

            probeJob?.cancel()
            probeJob = scope.launch {
                val results = engine.probeAll(links)
                loadingBox.visibility = View.GONE
                listBox.visibility = View.VISIBLE

                val okCount = results.count { it.latencyMs != null }
                subTv.text = "$okCount / ${results.size} sunucu yanıt verdi • Geçmek için seçin"

                var firstRow: View? = null
                results.forEachIndexed { idx, res ->
                    val isCurrent = !currentLinkName.isNullOrBlank() &&
                        res.link.name.equals(currentLinkName, ignoreCase = true)
                    val isFastest = idx == 0 && res.latencyMs != null

                    val rowBgNormal = when {
                        isFastest -> 0xFF162925.toInt()
                        isCurrent -> 0xFF1F2744.toInt()
                        else -> COLOR_CARD
                    }
                    val rowStroke = when {
                        isFastest -> 0xFF10B981.toInt()
                        isCurrent -> COLOR_PRIMARY
                        else -> COLOR_STROKE
                    }

                    val row = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        isClickable = true
                        isFocusable = true
                        setPadding(dp(12), dp(10), dp(12), dp(10))
                        background = focusBtn(rowBgNormal, 0xFF283554.toInt(), rowStroke)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(6) }
                    }

                    val nameTv = TextView(activity).apply {
                        val prefix = if (isCurrent) "▶ " else ""
                        text = "$prefix${res.displayName}"
                        textSize = 12.5f
                        setTextColor(Color.WHITE)
                        setTypeface(typeface, Typeface.BOLD)
                        maxLines = 1
                        ellipsize = TextUtils.TruncateAt.END
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = dp(8)
                        }
                    }

                    val statusTv = TextView(activity).apply {
                        text = res.statusText
                        textSize = 11.5f
                        setTextColor(Color.WHITE)
                        setTypeface(typeface, Typeface.BOLD)
                    }

                    row.addView(nameTv)
                    row.addView(statusTv)
                    row.setOnClickListener {
                        dialog.dismiss()
                        onSelectLink(res.link)
                    }

                    listBox.addView(row)
                    if (firstRow == null) firstRow = row
                }

                firstRow?.requestFocus()
            }
        }

        retestBtn.setOnClickListener { runProbe() }
        closeBtn.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener {
            probeJob?.cancel()
            scope.cancel()
        }

        dialog.show()
        val targetWidth = min(dp(470), (dm.widthPixels * 0.88f).toInt())
        dialog.window?.setLayout(targetWidth, WindowManager.LayoutParams.WRAP_CONTENT)
        runProbe()
    }
}
