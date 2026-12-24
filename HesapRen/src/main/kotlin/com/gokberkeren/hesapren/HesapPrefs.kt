package com.gokberkeren.hesapren

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import java.util.Locale

enum class ProfileSlot(val id: String, val label: String) {
    PHONE("telefon", "Telefon"),
    TABLET("tablet", "Tablet"),
    TV("tv", "TV");

    companion object {
        fun fromId(id: String?, fallback: ProfileSlot = TABLET): ProfileSlot =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: fallback
    }
}

class HesapPrefs(context: Context) {

    private val appContext = context.applicationContext
    private val sp = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var serverInput: String
        get() {
            val saved = sp.getString(KEY_SERVER_INPUT, "")?.trim().orEmpty()
            if (saved.isNotEmpty()) return saved
            // Auto-inherit from Senkron / IzlemeGunlugu / BirlikteIzleyelim if already configured
            for (other in listOf("bulut_senkron_prefs", "izleme_gunlugu_prefs", "birlikte_izle_prefs")) {
                val found = appContext.getSharedPreferences(other, Context.MODE_PRIVATE)
                    .getString("server_input", "")?.trim().orEmpty()
                if (found.isNotEmpty()) {
                    sp.edit().putString(KEY_SERVER_INPUT, found).apply()
                    return found
                }
            }
            return ""
        }
        set(value) = sp.edit().putString(KEY_SERVER_INPUT, value.trim()).apply()

    var profilePin: String
        get() {
            val saved = sp.getString(KEY_PIN, "")?.trim().orEmpty()
            if (saved.isNotEmpty()) return saved
            for (other in listOf("bulut_senkron_prefs", "izleme_gunlugu_prefs")) {
                val found = appContext.getSharedPreferences(other, Context.MODE_PRIVATE)
                    .getString("profile_pin", "")?.trim().orEmpty()
                if (found.isNotEmpty()) {
                    sp.edit().putString(KEY_PIN, found).apply()
                    return found
                }
            }
            return ""
        }
        set(value) = sp.edit().putString(KEY_PIN, value.trim()).apply()

    var profileSlot: ProfileSlot
        get() = ProfileSlot.fromId(sp.getString(KEY_SLOT, null), defaultSlotForDevice())
        set(value) = sp.edit().putString(KEY_SLOT, value.id).apply()

    var includeSupErenSettings: Boolean
        get() = sp.getBoolean(KEY_INCLUDE_SETTINGS, true)
        set(value) = sp.edit().putBoolean(KEY_INCLUDE_SETTINGS, value).apply()

    // Default OFF on fresh/reset devices so a blank device never overwrites cloud backup!
    var autoBackupOnStart: Boolean
        get() = sp.getBoolean(KEY_AUTO_BACKUP, false)
        set(value) = sp.edit().putBoolean(KEY_AUTO_BACKUP, value).apply()

    var lastAutoBackupStatus: String
        get() = sp.getString(KEY_LAST_AUTO_STATUS, "")?.trim().orEmpty()
        set(value) = sp.edit().putString(KEY_LAST_AUTO_STATUS, value.trim()).apply()

    fun getLastBackupHash(slot: ProfileSlot): String =
        sp.getString("${KEY_LAST_HASH_PREFIX}${slot.id}", "")?.trim().orEmpty()

    fun setLastBackupHash(slot: ProfileSlot, hash: String) {
        sp.edit().putString("${KEY_LAST_HASH_PREFIX}${slot.id}", hash.trim()).apply()
    }

    fun defaultSlotForDevice(): ProfileSlot {
        val uiMode = appContext.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        if (uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) {
            return ProfileSlot.TV
        }
        val sw = appContext.resources.configuration.smallestScreenWidthDp
        return if (sw >= 600) ProfileSlot.TABLET else ProfileSlot.PHONE
    }

    fun deviceLabel(): String {
        val kind = defaultSlotForDevice().label
        val model = Build.MODEL?.take(16)?.trim().orEmpty()
        return if (model.isNotEmpty()) "$kind ($model)" else kind
    }

    fun isShortCodeMatched(): Boolean = FirebaseVault.tryResolve(serverInput) != null

    fun resolveProfileUrl(slot: ProfileSlot = profileSlot): String? {
        val pin = profilePin.trim()
        if (!PIN_REGEX.matches(pin)) return null
        val input = serverInput.trim()
        val fromVault = FirebaseVault.tryResolve(input)
        return when {
            fromVault != null ->
                "$fromVault/${input.lowercase(Locale.ROOT)}/rooms/$pin/hesapren_${slot.id}_v1.json"
            input.startsWith("https://", ignoreCase = true) || input.startsWith("http://", ignoreCase = true) ->
                "${input.trimEnd('/')}/rooms/$pin/hesapren_${slot.id}_v1.json"
            else -> null
        }
    }

    fun isConfigured(): Boolean = resolveProfileUrl() != null

    companion object {
        private const val PREFS_NAME = "hesap_ren_prefs_v1"
        private const val KEY_SERVER_INPUT = "server_input"
        private const val KEY_PIN = "profile_pin"
        private const val KEY_SLOT = "profile_slot"
        private const val KEY_INCLUDE_SETTINGS = "include_settings"
        private const val KEY_AUTO_BACKUP = "auto_backup_on_start"
        private const val KEY_LAST_AUTO_STATUS = "last_auto_backup_status"
        private const val KEY_LAST_HASH_PREFIX = "last_backup_hash_"
        private val PIN_REGEX = Regex("^\\d{6}$")
    }
}
