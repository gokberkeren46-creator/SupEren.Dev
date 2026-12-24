package com.gokberkeren.hesapren

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import java.util.Locale

enum class ProfileSlot(val id: String, val label: String) {
    SHARED("ortak", "Ortak"),
    TV("tv", "TV"),
    TABLET("tablet", "Tablet");

    companion object {
        fun fromId(id: String?): ProfileSlot =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: SHARED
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
        get() = ProfileSlot.fromId(sp.getString(KEY_SLOT, ProfileSlot.SHARED.id))
        set(value) = sp.edit().putString(KEY_SLOT, value.id).apply()

    var includeSupErenSettings: Boolean
        get() = sp.getBoolean(KEY_INCLUDE_SETTINGS, true)
        set(value) = sp.edit().putBoolean(KEY_INCLUDE_SETTINGS, value).apply()

    fun deviceLabel(): String {
        val uiMode = appContext.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val isTv = uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
        val model = Build.MODEL?.take(16)?.trim().orEmpty()
        return if (isTv) "TV ($model)".trim() else "Tablet/Mobil ($model)".trim()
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
        private val PIN_REGEX = Regex("^\\d{6}$")
    }
}
