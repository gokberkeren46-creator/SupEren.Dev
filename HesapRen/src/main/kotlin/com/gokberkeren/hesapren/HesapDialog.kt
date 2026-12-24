package com.gokberkeren.hesapren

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
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.plugins.RepositoryManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

object HesapDialog {

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    fun show(
        activity: Activity,
        prefs: HesapPrefs,
        engine: HesapSyncEngine
    ) {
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
                setStroke((1.5f * d).toInt(), Color.parseColor("#66A855F7"))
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
            text = "👤 Hesap.Ren"
            textSize = 19f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
        })
        val localRepoCount = try { RepositoryManager.getRepositories().size } catch (_: Throwable) { 0 }
        val localPluginCount = try { PluginManager.getPluginsOnline().size } catch (_: Throwable) { 0 }
        titleCol.addView(TextView(activity).apply {
            text = "Bu cihazda: $localRepoCount depo • $localPluginCount aktif eklenti"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
        })
        headerRow.addView(titleCol)
        headerRow.addView(makeChip(activity, "✕", false, d) { dialog.dismiss() })
        card.addView(headerRow)

        // Profile slot selector (Ortak / TV / Tablet)
        card.addView(makeLabel(activity, "Yedek Profili", d))
        val slotRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        var selectedSlot = prefs.profileSlot
        val slotViews = ArrayList<Pair<ProfileSlot, TextView>>()

        // Account inputs: Short Code / Server + 6-digit PIN
        card.addView(slotRow)
        card.addView(makeLabel(activity, "Sunucu / Kısa Kod ve 6 Haneli PIN", d))
        val credRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val etServer = makeInput(
            activity,
            prefs.serverInput,
            "Kısa kod veya Firebase URL",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI,
            d
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f).apply {
                topMargin = dp(5); marginEnd = dp(6)
            }
        }
        val etPin = makeInput(
            activity,
            prefs.profilePin,
            "6 haneli PIN",
            InputType.TYPE_CLASS_NUMBER,
            d
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f).apply {
                topMargin = dp(5)
            }
        }
        credRow.addView(etServer)
        credRow.addView(etPin)
        card.addView(credRow)

        // Auto-backup on startup toggle (default OFF on fresh devices)
        var autoBackup = prefs.autoBackupOnStart
        val btnAutoToggle = makeChip(activity, "", autoBackup, d) {}
        fun refreshAutoToggle() {
            btnAutoToggle.text = if (autoBackup) {
                "Açılışta Otomatik Yedekleme (Değişiklik Varsa): Açık ✓"
            } else {
                "Açılışta Otomatik Yedekleme: Kapalı (Yeni Cihaz Korumalı)"
            }
            btnAutoToggle.background = chipBg(autoBackup, d)
        }
        btnAutoToggle.setOnClickListener {
            autoBackup = !autoBackup
            prefs.autoBackupOnStart = autoBackup
            refreshAutoToggle()
        }
        refreshAutoToggle()
        card.addView(btnAutoToggle, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) })

        // Settings backup toggle
        var includeSettings = prefs.includeSupErenSettings
        val btnSettingsToggle = makeChip(activity, "", includeSettings, d) {}
        fun refreshSettingsToggle() {
            btnSettingsToggle.text = if (includeSettings) {
                "SupEren Eklenti Ayarları (Tema, Depo.Ren, Maraton vb.): Dahil ✓"
            } else {
                "SupEren Eklenti Ayarları: Hariç (Sadece Depo & Eklentiler)"
            }
            btnSettingsToggle.background = chipBg(includeSettings, d)
        }
        btnSettingsToggle.setOnClickListener {
            includeSettings = !includeSettings
            prefs.includeSupErenSettings = includeSettings
            refreshSettingsToggle()
        }
        refreshSettingsToggle()
        card.addView(btnSettingsToggle, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        // Cloud profile info card
        val tvCloudInfo = TextView(activity).apply {
            text = "Bulut durumu kontrol ediliyor..."
            textSize = 12.2f
            setTextColor(Color.parseColor("#E2E8F0"))
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = 10f * d
                setColor(Color.parseColor("#1E293B"))
                setStroke((1f * d).toInt(), Color.parseColor("#334155"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        card.addView(tvCloudInfo)

        // Live progress / status message
        val tvStatus = TextView(activity).apply {
            text = ""
            textSize = 12.2f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#C084FC"))
            setPadding(0, dp(8), 0, 0)
        }
        card.addView(tvStatus)

        fun saveInputs() {
            prefs.serverInput = etServer.text?.toString().orEmpty()
            prefs.profilePin = etPin.text?.toString().orEmpty()
            prefs.profileSlot = selectedSlot
            prefs.includeSupErenSettings = includeSettings
            prefs.autoBackupOnStart = autoBackup
        }

        fun refreshCloudSummary() {
            saveInputs()
            if (!prefs.isConfigured()) {
                tvCloudInfo.text = "ℹ️ Giriş yapmak için kısa kodunuzu (veya Firebase adresinizi) ve 6 haneli PIN'inizi girin."
                return
            }
            tvCloudInfo.text = "☁️ '${selectedSlot.label}' profili buluttan kontrol ediliyor..."
            uiScope.launch {
                val sum = engine.inspectCloudProfile(selectedSlot)
                val autoLine = prefs.lastAutoBackupStatus.takeIf { it.isNotBlank() }
                    ?.let { "\nOtomatik kontrol: $it" } ?: ""
                tvCloudInfo.text = when {
                    sum.error != null -> "⚠️ ${sum.error}$autoLine"
                    !sum.exists -> "📭 '${selectedSlot.label}' profilinde henüz yedek yok. Önce 'Bu Cihazı Yedekle' butonuna basabilirsiniz.$autoLine"
                    else -> {
                        val settingsTxt = if (sum.hasSettings) " • SupEren ayarları dahil" else ""
                        val meta = listOf(sum.deviceLabel, sum.updatedAtText).filter { it.isNotBlank() }.joinToString(" • ")
                        "☁️ '${selectedSlot.label}' Bulut Yedeği Hazır:\n${sum.repoCount} depo • ${sum.pluginCount} eklenti$settingsTxt" +
                            (if (meta.isNotBlank()) "\nSon yedek: $meta" else "") +
                            autoLine
                    }
                }
            }
        }

        fun refreshSlots() {
            for ((slot, tv) in slotViews) {
                val sel = slot == selectedSlot
                tv.background = chipBg(sel, d)
                tv.setTextColor(if (sel) Color.WHITE else Color.parseColor("#CBD5E1"))
            }
        }
        for (slot in ProfileSlot.entries) {
            val chip = makeChip(activity, slot.label, slot == selectedSlot, d) {
                selectedSlot = slot
                refreshSlots()
                refreshCloudSummary()
            }
            slotViews.add(slot to chip)
            slotRow.addView(chip, LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginEnd = dp(6) })
        }

        var busy = false

        // Primary action buttons
        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }

        val btnBackup = makeChip(activity, "☁️ Bu Cihazı Yedekle", false, d) {
            if (busy) return@makeChip
            saveInputs()
            if (!prefs.isConfigured()) {
                tvStatus.setTextColor(Color.parseColor("#F87171"))
                tvStatus.text = "Lütfen kısa kod / sunucu ve 6 haneli PIN girin."
                return@makeChip
            }
            busy = true
            tvStatus.setTextColor(Color.parseColor("#38BDF8"))
            tvStatus.text = "Yedekleme başlatılıyor..."
            uiScope.launch {
                val res = engine.backupCurrentDevice(selectedSlot) { msg ->
                    uiScope.launch { tvStatus.text = msg }
                }
                busy = false
                res.onSuccess { sum ->
                    tvStatus.setTextColor(Color.parseColor("#34D399"))
                    tvStatus.text = "✅ Yedeklendi (${selectedSlot.label}): ${sum.repoCount} depo, ${sum.pluginCount} eklenti!"
                    refreshCloudSummary()
                }.onFailure { err ->
                    tvStatus.setTextColor(Color.parseColor("#F87171"))
                    tvStatus.text = "❌ ${err.message ?: "Yedekleme başarısız"}"
                }
            }
        }

        val btnRestore = makeChip(activity, "⬇️ Tüm Eklentilerimi Kur", true, d) {
            if (busy) return@makeChip
            saveInputs()
            if (!prefs.isConfigured()) {
                tvStatus.setTextColor(Color.parseColor("#F87171"))
                tvStatus.text = "Lütfen kısa kod / sunucu ve 6 haneli PIN girin."
                return@makeChip
            }
            busy = true
            tvStatus.setTextColor(Color.parseColor("#C084FC"))
            tvStatus.text = "Kurulum başlatılıyor..."
            uiScope.launch {
                val report = engine.restoreToCurrentDevice(activity, selectedSlot) { msg ->
                    uiScope.launch { tvStatus.text = msg }
                }
                busy = false
                if (report.error != null) {
                    tvStatus.setTextColor(Color.parseColor("#F87171"))
                    tvStatus.text = "❌ ${report.error}"
                } else {
                    tvStatus.setTextColor(Color.parseColor("#34D399"))
                    val failTxt = if (report.pluginsFailed > 0) " (${report.pluginsFailed} hata)" else ""
                    val setTxt = if (report.settingsRestored) " • Ayarlar yüklendi" else ""
                    tvStatus.text = "✅ Tamamlandı: ${report.reposAdded} yeni depo, ${report.pluginsInstalled} eklenti kuruldu, " +
                        "${report.pluginsSkippedExisting} zaten güncel$failTxt$setTxt. Tam etki için CloudStream'i yeniden başlatın."
                }
            }
        }

        actionsRow.addView(btnBackup, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        actionsRow.addView(btnRestore, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f))
        card.addView(actionsRow)

        val btnCheck = makeChip(activity, "🔄 Bulutu Kontrol Et / Kaydet", false, d) {
            if (!busy) refreshCloudSummary()
        }
        card.addView(btnCheck, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        dialog.setContentView(ScrollView(activity).apply { addView(card) })
        val screenW = activity.resources.displayMetrics.widthPixels
        dialog.window?.setLayout((screenW * 0.92f).toInt().coerceAtMost(dp(560)), ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()

        refreshCloudSummary()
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
            textSize = 12.2f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(if (selected) Color.WHITE else Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(9), dp(10), dp(9))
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
            setColor(if (selected) Color.parseColor("#7C3AED") else Color.parseColor("#1E293B"))
            setStroke((1f * d).toInt(), if (selected) Color.parseColor("#C084FC") else Color.parseColor("#475569"))
        }
        val focused = GradientDrawable().apply {
            cornerRadius = r
            setColor(if (selected) Color.parseColor("#6D28D9") else Color.parseColor("#334155"))
            setStroke((2f * d).toInt(), Color.WHITE)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }
}
