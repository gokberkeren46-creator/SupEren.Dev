package com.gokberkeren.izlemegunlugu

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import java.util.UUID

class GunlukPrefs(
    context: Context,
    private val privateFirebaseUrl: String,
    private val privateShortCode: String
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    val deviceId: String = prefs.getString(KEY_DEVICE_ID, null) ?: run {
        val id = UUID.randomUUID().toString().replace("-", "").take(10)
        prefs.edit().putString(KEY_DEVICE_ID, id).apply()
        id
    }

    var deviceLabel: String
        get() {
            val saved = prefs.getString(KEY_DEVICE_LABEL, "")?.trim().orEmpty()
            if (saved.isNotEmpty()) return saved
            val uiMode = appContext.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            val isTv = uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION
            val model = Build.MODEL?.take(12)?.trim().orEmpty()
            return if (isTv) "TV ($model)".trim() else "Tablet/Mobil ($model)".trim()
        }
        set(value) = prefs.edit().putString(KEY_DEVICE_LABEL, value.trim()).apply()

    var serverInput: String
        get() {
            val saved = prefs.getString(KEY_SERVER_INPUT, "")?.trim().orEmpty()
            if (saved.isNotEmpty()) return saved
            // Auto-inherit from Senkron or Birlikteİzleyelim
            val fromSenkron = appContext.getSharedPreferences("bulut_senkron_prefs", Context.MODE_PRIVATE)
                .getString("server_input", "")?.trim().orEmpty()
            if (fromSenkron.isNotEmpty()) {
                prefs.edit().putString(KEY_SERVER_INPUT, fromSenkron).apply()
                return fromSenkron
            }
            val fromBirlikte = appContext.getSharedPreferences("birlikte_izle_prefs", Context.MODE_PRIVATE)
                .getString("server_input", "")?.trim().orEmpty()
            if (fromBirlikte.isNotEmpty()) {
                prefs.edit().putString(KEY_SERVER_INPUT, fromBirlikte).apply()
            }
            return fromBirlikte
        }
        set(value) = prefs.edit().putString(KEY_SERVER_INPUT, value.trim()).apply()

    var profilePin: String
        get() {
            val saved = prefs.getString(KEY_PIN, "")?.trim().orEmpty()
            if (saved.isNotEmpty()) return saved
            // Auto-inherit 6-digit PIN from Senkron!
            val fromSenkron = appContext.getSharedPreferences("bulut_senkron_prefs", Context.MODE_PRIVATE)
                .getString("profile_pin", "")?.trim().orEmpty()
            if (fromSenkron.isNotEmpty()) {
                prefs.edit().putString(KEY_PIN, fromSenkron).apply()
            }
            return fromSenkron
        }
        set(value) = prefs.edit().putString(KEY_PIN, value.trim()).apply()

    private fun resolveShortCode(input: String): Pair<String, String>? {
        val clean = input.trim()
        if (privateShortCode.isNotBlank() &&
            privateFirebaseUrl.isNotBlank() &&
            clean.equals(privateShortCode, ignoreCase = true)
        ) {
            return privateFirebaseUrl.trimEnd('/') to privateShortCode
        }
        val fromVault = FirebaseVault.tryResolve(clean) ?: return null
        return fromVault to clean.lowercase(java.util.Locale.ROOT)
    }

    fun isUsingPrivateShortCode(): Boolean {
        return resolveShortCode(serverInput) != null
    }

    private fun baseWatchLogNodeUrl(): String? {
        val pin = profilePin
        if (!PIN_REGEX.matches(pin)) return null
        val input = serverInput
        val resolvedShort = resolveShortCode(input)
        return when {
            resolvedShort != null ->
                "${resolvedShort.first}/${resolvedShort.second}/rooms/$pin/watchlog_v1"
            input.startsWith("https://", ignoreCase = true) || input.startsWith("http://", ignoreCase = true) ->
                "${input.trimEnd('/')}/rooms/$pin/watchlog_v1"
            else -> null
        }
    }

    /** Per-device PUT endpoint so Tablet & TV never overwrite each other's watch history! */
    fun resolveMyDevicePushUrl(): String? = baseWatchLogNodeUrl()?.let { "$it/$deviceId.json" }

    /** Merged GET endpoint reading all devices under the same 6-digit PIN! */
    fun resolveAllDevicesReadUrl(): String? = baseWatchLogNodeUrl()?.let { "$it.json" }

    fun isSyncConfigured(): Boolean = resolveAllDevicesReadUrl() != null

    companion object {
        private const val PREFS_NAME = "izleme_gunlugu_prefs"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_DEVICE_LABEL = "device_label"
        private const val KEY_SERVER_INPUT = "server_input"
        private const val KEY_PIN = "profile_pin"
        private val PIN_REGEX = Regex("^\\d{6}$")
    }
}
