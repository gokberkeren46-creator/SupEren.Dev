package com.gokberkeren.hesapren

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.lagradost.cloudstream3.CommonActivity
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
        val localPluginCount = try {
            var cnt = 0
            for (p in PluginManager.getPluginsOnline()) {
                if (!HesapSyncEngine.isDeprecatedPlugin(p.internalName, p.filePath)) cnt++
            }
            cnt
        } catch (_: Throwable) { 0 }
        titleCol.addView(TextView(activity).apply {
            text = "Bu cihazda: $localRepoCount depo • $localPluginCount aktif eklenti"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
        })
        headerRow.addView(titleCol)
        headerRow.addView(makeChip(activity, "✕", false, d) { dialog.dismiss() })
        card.addView(headerRow)

        // Custom device name input (for backing up THIS device)
        card.addView(makeLabel(activity, "Bu Cihazın Adı (Yedekleme Adı)", d))
        val etDeviceName = makeInput(
            activity,
            prefs.deviceName,
            "Örn: Ana Tablet, Salon TV, Mutfak Tablet",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS,
            d
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(5) }
        }
        card.addView(etDeviceName)

        // Account inputs: Short Code / Server + 6-digit PIN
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

        // CloudStream general settings + library + accounts toggle
        var includeCsSettings = prefs.includeCloudStreamSettings
        val btnCsSettingsToggle = makeChip(activity, "", includeCsSettings, d) {}
        fun refreshCsSettingsToggle() {
            btnCsSettingsToggle.text = if (includeCsSettings) {
                "CloudStream Ayarları, Kitaplık & Hesaplar: Dahil ✓"
            } else {
                "CloudStream Ayarları, Kitaplık & Hesaplar: Hariç"
            }
            btnCsSettingsToggle.background = chipBg(includeCsSettings, d)
        }
        btnCsSettingsToggle.setOnClickListener {
            includeCsSettings = !includeCsSettings
            prefs.includeCloudStreamSettings = includeCsSettings
            refreshCsSettingsToggle()
        }
        refreshCsSettingsToggle()
        card.addView(btnCsSettingsToggle, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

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

        // Cloud devices list section
        card.addView(makeLabel(activity, "Buluttaki Kayıtlı Cihazlar (Kurulum İçin Seç)", d))
        val cloudListBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                cornerRadius = 10f * d
                setColor(Color.parseColor("#1E293B"))
                setStroke((1f * d).toInt(), Color.parseColor("#334155"))
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        }
        card.addView(cloudListBox)

        val tvAutoNote = TextView(activity).apply {
            textSize = 11.5f
            setTextColor(Color.parseColor("#94A3B8"))
            setPadding(0, dp(6), 0, 0)
        }
        card.addView(tvAutoNote)

        // Live progress / status message
        val tvStatus = TextView(activity).apply {
            text = ""
            textSize = 12.2f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.parseColor("#C084FC"))
            setPadding(0, dp(6), 0, 0)
        }
        card.addView(tvStatus)

        var cloudDevices: List<CloudDeviceSummary> = emptyList()
        var selectedDevice: CloudDeviceSummary? = null
        var deleteConfirmKey: String? = null
        var busy = false

        var btnDelete: TextView? = null
        var btnRestore: TextView? = null
        var btnRestoreSettingsOnly: TextView? = null

        fun resetDeleteConfirm() {
            deleteConfirmKey = null
            btnDelete?.let { b ->
                b.text = "🗑️ Seçili Yedeği Sil"
                b.background = chipBg(false, d)
                b.setTextColor(Color.parseColor("#CBD5E1"))
            }
        }

        fun updateSelectionButtons() {
            val sel = selectedDevice
            btnRestore?.text = if (sel != null) "⬇️ '${sel.displayName}' İndir" else "⬇️ Eklenti + Ayar İndir"
            btnRestoreSettingsOnly?.text = if (sel != null) "🎨 Sadece '${sel.displayName}' Ayarlarını Yükle" else "🎨 Sadece Ayarları Yükle"
            if (deleteConfirmKey != sel?.deviceKey) {
                resetDeleteConfirm()
            }
        }

        fun renderCloudList() {
            cloudListBox.removeAllViews()
            if (cloudDevices.isEmpty()) {
                cloudListBox.addView(TextView(activity).apply {
                    text = "📭 Henüz bulutta kayıtlı cihaz yok. Yukarıdan bu cihaza isim verip 'Bu Cihazı Yedekle' butonuna basabilirsiniz."
                    textSize = 12f
                    setTextColor(Color.parseColor("#CBD5E1"))
                })
                selectedDevice = null
                updateSelectionButtons()
                return
            }

            if (selectedDevice == null || cloudDevices.none { it.deviceKey == selectedDevice?.deviceKey }) {
                val myKey = prefs.currentDeviceKey()
                selectedDevice = cloudDevices.firstOrNull { it.deviceKey == myKey } ?: cloudDevices.first()
            }

            for ((idx, item) in cloudDevices.withIndex()) {
                val isSel = item.deviceKey == selectedDevice?.deviceKey
                val isMine = item.deviceKey == prefs.currentDeviceKey()
                val mineTag = if (isMine) " (Bu Cihaz)" else ""
                val settingsTag = buildString {
                    if (item.hasCloudStreamSettings) append(" • CS Ayar")
                    if (item.hasSettings) append(" • SupEren")
                }
                val timeTag = if (item.updatedAtText.isNotBlank()) " • ${item.updatedAtText}" else ""
                val prefix = if (isSel) "● " else "○ "

                val rowView = TextView(activity).apply {
                    text = "$prefix${item.displayName}$mineTag\n   ${item.repoCount} depo • ${item.pluginCount} eklenti$settingsTag$timeTag"
                    textSize = 12.2f
                    typeface = if (isSel) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                    setTextColor(if (isSel) Color.WHITE else Color.parseColor("#CBD5E1"))
                    setPadding(dp(10), dp(8), dp(10), dp(8))
                    isFocusable = true
                    isClickable = true
                    background = chipBg(isSel, d)
                    setOnClickListener {
                        selectedDevice = item
                        resetDeleteConfirm()
                        renderCloudList()
                    }
                }
                cloudListBox.addView(rowView, LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { if (idx > 0) topMargin = dp(6) })
            }
            updateSelectionButtons()
        }

        fun saveInputs() {
            val typedName = etDeviceName.text?.toString()?.trim().orEmpty()
            prefs.deviceName = typedName.ifBlank { prefs.defaultDeviceName() }
            prefs.serverInput = etServer.text?.toString().orEmpty()
            prefs.profilePin = etPin.text?.toString().orEmpty()
            prefs.includeSupErenSettings = includeSettings
            prefs.includeCloudStreamSettings = includeCsSettings
            prefs.autoBackupOnStart = autoBackup
        }

        fun refreshCloudList() {
            saveInputs()
            val autoNote = prefs.lastAutoBackupStatus
            tvAutoNote.text = if (autoNote.isNotBlank()) "Otomatik kontrol: $autoNote" else ""
            if (!prefs.isConfigured()) {
                cloudListBox.removeAllViews()
                cloudListBox.addView(TextView(activity).apply {
                    text = "ℹ️ Giriş yapmak için kısa kodunuzu (veya Firebase adresinizi) ve 6 haneli PIN'inizi girin."
                    textSize = 12f
                    setTextColor(Color.parseColor("#CBD5E1"))
                })
                cloudDevices = emptyList()
                selectedDevice = null
                updateSelectionButtons()
                return
            }
            cloudListBox.removeAllViews()
            cloudListBox.addView(TextView(activity).apply {
                text = "☁️ Kayıtlı cihazlar buluttan yükleniyor..."
                textSize = 12f
                setTextColor(Color.parseColor("#94A3B8"))
            })
            uiScope.launch {
                val res = engine.listCloudDevices()
                res.onSuccess { list ->
                    cloudDevices = list
                    renderCloudList()
                }.onFailure { err ->
                    cloudListBox.removeAllViews()
                    cloudListBox.addView(TextView(activity).apply {
                        text = "⚠️ ${err.message ?: "Bulut okunamadı"}"
                        textSize = 12f
                        setTextColor(Color.parseColor("#F87171"))
                    })
                }
            }
        }

        // Primary action buttons
        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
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
            resetDeleteConfirm()
            tvStatus.setTextColor(Color.parseColor("#38BDF8"))
            tvStatus.text = "Yedekleme başlatılıyor..."
            val targetName = prefs.deviceName
            uiScope.launch {
                val res = engine.backupCurrentDevice(targetName) { msg ->
                    uiScope.launch { tvStatus.text = msg }
                }
                busy = false
                res.onSuccess { sum ->
                    tvStatus.setTextColor(Color.parseColor("#34D399"))
                    tvStatus.text = "✅ '${sum.displayName}' yedeklendi: ${sum.repoCount} depo, ${sum.pluginCount} eklenti!"
                    selectedDevice = sum
                    refreshCloudList()
                }.onFailure { err ->
                    tvStatus.setTextColor(Color.parseColor("#F87171"))
                    tvStatus.text = "❌ ${err.message ?: "Yedekleme başarısız"}"
                }
            }
        }

        fun runRestore(restorePlugins: Boolean) {
            if (busy) return
            saveInputs()
            if (!prefs.isConfigured()) {
                tvStatus.setTextColor(Color.parseColor("#F87171"))
                tvStatus.text = "Lütfen kısa kod / sunucu ve 6 haneli PIN girin."
                return
            }
            val target = selectedDevice
            if (target == null) {
                tvStatus.setTextColor(Color.parseColor("#F87171"))
                tvStatus.text = "Lütfen buluttaki listeden bir cihaz yedeği seçin."
                return
            }
            busy = true
            resetDeleteConfirm()
            tvStatus.setTextColor(Color.parseColor("#C084FC"))
            tvStatus.text = if (restorePlugins) {
                "'${target.displayName}' yedeği indiriliyor (çakışmasız mod)..."
            } else {
                "'${target.displayName}' ayarları yükleniyor..."
            }
            uiScope.launch {
                val report = engine.restoreFromCloudDevice(
                    activity = activity,
                    deviceKey = target.deviceKey,
                    displayName = target.displayName,
                    restorePlugins = restorePlugins
                ) { msg ->
                    uiScope.launch { tvStatus.text = msg }
                }
                busy = false
                if (report.error != null) {
                    tvStatus.setTextColor(Color.parseColor("#F87171"))
                    tvStatus.text = "❌ ${report.error}"
                    return@launch
                }

                tvStatus.setTextColor(Color.parseColor("#34D399"))
                val parts = ArrayList<String>()
                if (restorePlugins) {
                    parts.add("${report.reposAdded} depo, ${report.pluginsInstalled} eklenti indirildi (${report.pluginsSkippedExisting} güncel)")
                    if (report.pluginsFailed > 0) parts.add("${report.pluginsFailed} hata")
                }
                if (report.cloudStreamRestored) {
                    parts.add("${report.csSettingsCount} CS ayarı + ${report.csDataStoreCount} kitaplık/hesap")
                } else if (prefs.includeCloudStreamSettings) {
                    parts.add("Not: Bu yedekte CS ayarı yok (kaynak cihazda güncel sürümle tekrar yedekleyin)")
                }
                if (report.settingsRestored) {
                    parts.add("${report.supErenFilesCount} SupEren ayarı")
                }
                val summary = "✅ " + parts.joinToString(" • ") +
                    if (restorePlugins) "\nİndirilen eklentiler CloudStream yeniden açıldığında çakışmadan devreye girer." else ""
                tvStatus.text = summary

                if (report.cloudStreamRestored || report.settingsRestored) {
                    Toast.makeText(activity.applicationContext, summary, Toast.LENGTH_LONG).show()
                    Handler(Looper.getMainLooper()).postDelayed({
                        try { dialog.dismiss() } catch (_: Throwable) {}
                        try { CommonActivity.loadThemes(activity) } catch (_: Throwable) {}
                        try { activity.recreate() } catch (_: Throwable) {}
                    }, 900L)
                }
            }
        }

        val restoreBtnView = makeChip(activity, "⬇️ Eklenti + Ayar İndir", true, d) {
            runRestore(restorePlugins = true)
        }
        btnRestore = restoreBtnView

        actionsRow.addView(btnBackup, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        })
        actionsRow.addView(restoreBtnView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f))
        card.addView(actionsRow)

        val settingsOnlyBtnView = makeChip(activity, "🎨 Sadece Ayarları Yükle", false, d) {
            runRestore(restorePlugins = false)
        }
        btnRestoreSettingsOnly = settingsOnlyBtnView
        card.addView(settingsOnlyBtnView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8) })

        // Secondary row: Refresh + 2-tap confirm Delete
        val secondaryRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val btnCheck = makeChip(activity, "🔄 Listeyi Yenile / Kaydet", false, d) {
            if (!busy) {
                resetDeleteConfirm()
                refreshCloudList()
            }
        }

        val deleteBtnView = makeChip(activity, "🗑️ Seçili Yedeği Sil", false, d) {
            if (busy) return@makeChip
            val target = selectedDevice
            if (target == null) {
                tvStatus.setTextColor(Color.parseColor("#F87171"))
                tvStatus.text = "Silmek için önce listeden bir cihaz yedeği seçin."
                return@makeChip
            }
            if (deleteConfirmKey != target.deviceKey) {
                deleteConfirmKey = target.deviceKey
                btnDelete?.let { b ->
                    b.text = "⚠️ Emin misin? Tekrar Bas"
                    b.background = dangerChipBg(d)
                    b.setTextColor(Color.WHITE)
                }
                tvStatus.setTextColor(Color.parseColor("#FBBF24"))
                tvStatus.text = "'${target.displayName}' bulut yedeğini kalıcı silmek için tekrar basın."
                return@makeChip
            }
            busy = true
            resetDeleteConfirm()
            tvStatus.setTextColor(Color.parseColor("#F87171"))
            tvStatus.text = "'${target.displayName}' buluttan siliniyor..."
            uiScope.launch {
                val res = engine.deleteCloudDevice(target.deviceKey)
                busy = false
                res.onSuccess {
                    tvStatus.setTextColor(Color.parseColor("#34D399"))
                    tvStatus.text = "🗑️ '${target.displayName}' yedeği buluttan silindi."
                    selectedDevice = null
                    refreshCloudList()
                }.onFailure { err ->
                    tvStatus.setTextColor(Color.parseColor("#F87171"))
                    tvStatus.text = "❌ ${err.message ?: "Silme başarısız"}"
                }
            }
        }
        btnDelete = deleteBtnView

        secondaryRow.addView(btnCheck, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f).apply {
            marginEnd = dp(8)
        })
        secondaryRow.addView(deleteBtnView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        card.addView(secondaryRow)

        dialog.setContentView(ScrollView(activity).apply { addView(card) })
        val screenW = activity.resources.displayMetrics.widthPixels
        dialog.window?.setLayout((screenW * 0.92f).toInt().coerceAtMost(dp(580)), ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.show()

        refreshCloudList()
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

    private fun dangerChipBg(d: Float): StateListDrawable {
        val r = 10f * d
        val normal = GradientDrawable().apply {
            cornerRadius = r
            setColor(Color.parseColor("#B91C1C"))
            setStroke((1f * d).toInt(), Color.parseColor("#FCA5A5"))
        }
        val focused = GradientDrawable().apply {
            cornerRadius = r
            setColor(Color.parseColor("#991B1B"))
            setStroke((2f * d).toInt(), Color.WHITE)
        }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_pressed), focused)
            addState(intArrayOf(), normal)
        }
    }
}
