package com.gokberkeren.kendisunucum

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object KendiSunucumSettingsDialog {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun show(
        activity: Activity,
        prefs: KendiSunucumPrefs,
        scanner: MediaCatalogScanner
    ) {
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
                cornerRadius = 18f * d
                setColor(Color.parseColor("#F50F172A"))
                setStroke((1.5f * d).toInt(), Color.parseColor("#5538BDF8"))
            }
        }

        card.addView(TextView(activity).apply {
            text = "☁️ Depo.Ren — Ayarlar"
            textSize = 18f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
        })
        card.addView(TextView(activity).apply {
            text = "Klasör düzeni: 'Film Adı (2024)/film.geo' veya 'Dizi Adı/1.bolum.geo' — TMDB adı klasörden okunur, .geo doğrudan oynatılır."
            textSize = 11.8f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(4), 0, dp(10))
        })

        // Mode selector chips
        card.addView(makeLabel(activity, "Kaynak Türü", d))
        val modeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        var selectedMode = prefs.serverMode
        val modeViews = ArrayList<Pair<ServerMode, TextView>>()
        fun refreshModes() {
            for ((m, tv) in modeViews) {
                val sel = m == selectedMode
                tv.background = chipBg(sel, d)
                tv.setTextColor(if (sel) Color.WHITE else Color.parseColor("#CBD5E1"))
            }
        }
        for (m in ServerMode.entries) {
            val chip = makeChip(activity, m.label, m == selectedMode, d) {
                selectedMode = m
                refreshModes()
            }
            modeViews.add(m to chip)
            modeRow.addView(chip, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginEnd = dp(4) })
        }
        card.addView(modeRow)

        // URL or short code input
        card.addView(makeLabel(activity, "Özel Kısa Kod veya Google Drive / Sunucu URL", d))
        val etUrl = makeInput(
            activity,
            prefs.serverUrl,
            "Özel kısa kodunuz veya https://drive.google.com/drive/folders/...",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            d
        )
        card.addView(etUrl)

        // Custom video extensions (.geo etc.)
        card.addView(makeLabel(activity, "Özel Video Uzantıları (.mp4/.mkv'ye ek olarak virgülle)", d))
        val etCustomExts = makeInput(
            activity,
            prefs.customVideoExtensions,
            "geo (örn: geo, vid, dat)",
            InputType.TYPE_CLASS_TEXT,
            d
        )
        card.addView(etCustomExts)

        // Optional Drive API Key
        card.addView(makeLabel(activity, "Google Drive API Key (İsteğe Bağlı — alt klasörler & büyük dosyalar için)", d))
        val etApiKey = makeInput(
            activity,
            prefs.driveApiKey,
            "AIzaSy... (boş bırakılırsa genel klasör / Apps Script kullanılır)",
            InputType.TYPE_CLASS_TEXT,
            d
        )
        card.addView(etApiKey)

        // Optional WebDAV / HTTP Basic Auth
        card.addView(makeLabel(activity, "WebDAV / HTTP Kullanıcı Adı & Şifre (İsteğe Bağlı)", d))
        val authRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val etUser = makeInput(activity, prefs.username, "Kullanıcı adı", InputType.TYPE_CLASS_TEXT, d).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = dp(5); marginEnd = dp(6)
            }
        }
        val etPass = makeInput(
            activity,
            prefs.password,
            "Şifre",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
            d
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                topMargin = dp(5)
            }
        }
        authRow.addView(etUser)
        authRow.addView(etPass)
        card.addView(authRow)

        // TMDB Poster toggle
        var tmdbEnabled = prefs.tmdbEnrichEnabled
        val btnTmdb = makeChip(activity, "", tmdbEnabled, d) {}
        fun refreshTmdbBtn() {
            btnTmdb.text = if (tmdbEnabled) "TMDB Klasör Adından Otomatik Poster & Özet: Açık ✓" else "TMDB Otomatik Poster & Özet: Kapalı ✕"
            btnTmdb.background = chipBg(tmdbEnabled, d)
        }
        btnTmdb.setOnClickListener {
            tmdbEnabled = !tmdbEnabled
            refreshTmdbBtn()
        }
        refreshTmdbBtn()
        card.addView(btnTmdb, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(12) })

        // Status feedback text
        val tvStatus = TextView(activity).apply {
            text = ""
            textSize = 12f
            setTextColor(Color.parseColor("#38BDF8"))
            setPadding(0, dp(8), 0, 0)
        }
        card.addView(tvStatus)

        fun saveInputsToPrefs() {
            prefs.serverMode = selectedMode
            prefs.serverUrl = etUrl.text?.toString().orEmpty()
            prefs.customVideoExtensions = etCustomExts.text?.toString().orEmpty()
            prefs.driveApiKey = etApiKey.text?.toString().orEmpty()
            prefs.username = etUser.text?.toString().orEmpty()
            prefs.password = etPass.text?.toString().orEmpty()
            prefs.tmdbEnrichEnabled = tmdbEnabled
            scanner.invalidateCache()
        }

        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

        val btnTest = makeChip(activity, "🔍 Kaydet & Bağlantıyı Test Et", false, d) {
            saveInputsToPrefs()
            if (!prefs.isConfigured()) {
                tvStatus.setTextColor(Color.parseColor("#F87171"))
                tvStatus.text = "Lütfen önce bir Sunucu veya Google Drive URL'si girin."
                return@makeChip
            }
            tvStatus.setTextColor(Color.parseColor("#38BDF8"))
            tvStatus.text = "Sunucu taranıyor (${prefs.effectiveMode().label}, uzantılar: .${prefs.customVideoExtensions})..."
            uiScope.launch {
                val items = scanner.getCatalog(forceRefresh = true)
                val movies = items.count { it is PersonalCatalogItem.Movie }
                val series = items.filterIsInstance<PersonalCatalogItem.Series>()
                val totalEps = series.sumOf { it.episodes.size }
                if (items.isEmpty()) {
                    tvStatus.setTextColor(Color.parseColor("#FBBF24"))
                    tvStatus.text = "⚠️ Video bulunamadı. Klasör paylaşımını, uzantıyı (.${prefs.customVideoExtensions}) veya şifreyi kontrol edin."
                } else {
                    tvStatus.setTextColor(Color.parseColor("#34D399"))
                    val prefix = if (prefs.isShortCodeMatched()) "✓ Özel Kısa Kod Bağlandı" else "✓ Başarılı"
                    tvStatus.text = "$prefix: $movies Film, ${series.size} Dizi ($totalEps Bölüm) hazır!"
                }
            }
        }

        val btnSaveClose = makeChip(activity, "✓ Kaydet & Kapat", true, d) {
            saveInputsToPrefs()
            dialog.dismiss()
        }

        actionsRow.addView(btnTest, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.2f).apply {
            marginEnd = dp(8)
        })
        actionsRow.addView(btnSaveClose, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f))
        card.addView(actionsRow)

        dialog.setContentView(ScrollView(activity).apply { addView(card) })
        val screenW = activity.resources.displayMetrics.widthPixels
        dialog.window?.setLayout((screenW * 0.92f).toInt().coerceAtMost(dp(560)), ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()
    }

    private fun makeLabel(activity: Activity, text: String, d: Float): TextView {
        fun dp(v: Int) = (v * d).toInt()
        return TextView(activity).apply {
            this.text = text
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(10), 0, 0)
        }
    }

    private fun makeInput(
        activity: Activity,
        initial: String,
        hintText: String,
        inputTypeFlags: Int,
        d: Float
    ): EditText {
        fun dp(v: Int) = (v * d).toInt()
        return EditText(activity).apply {
            setText(initial)
            hint = hintText
            textSize = 13f
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            inputType = inputTypeFlags
            setSingleLine(true)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = GradientDrawable().apply {
                cornerRadius = 10f * d
                setColor(Color.parseColor("#1E293B"))
                setStroke((1f * d).toInt(), Color.parseColor("#475569"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5) }
        }
    }

    private fun makeChip(
        activity: Activity,
        label: String,
        selected: Boolean,
        d: Float,
        onClick: () -> Unit
    ): TextView {
        fun dp(v: Int) = (v * d).toInt()
        return TextView(activity).apply {
            text = label
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(if (selected) Color.WHITE else Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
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
