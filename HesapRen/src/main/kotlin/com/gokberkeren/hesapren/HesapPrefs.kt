package com.gokberkeren.hesapren

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import java.util.Locale

class HesapPrefs(context: Context) {

    private val appContext = context.applicationContext
    private val sp = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var serverInput: String
        get() {
            val saved = sp.getString(KEY_SERVER_INPUT, "")?.trim().orEmpty()
            if (saved.isNotEmpty()) return saved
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

    var deviceName: String
        get() {
            val saved = sp.getString(KEY_DEVICE_NAME, "")?.trim().orEmpty()
            return if (saved.isNotEmpty()) saved else defaultDeviceName()
        }
        set(value) {
            val clean = value.trim().take(36)
            sp.edit().putString(KEY_DEVICE_NAME, clean).apply()
        }

    fun currentDeviceKey(): String = normalizeDeviceKey(deviceName)

    var includeSupErenSettings: Boolean
        get() = sp.getBoolean(KEY_INCLUDE_SETTINGS, true)
        set(value) = sp.edit().putBoolean(KEY_INCLUDE_SETTINGS, value).apply()

    var includeCloudStreamSettings: Boolean
        get() = sp.getBoolean(KEY_INCLUDE_CS_SETTINGS, true)
        set(value) = sp.edit().putBoolean(KEY_INCLUDE_CS_SETTINGS, value).apply()

    // Default OFF on fresh/reset devices so a blank device never overwrites cloud backup!
    var autoBackupOnStart: Boolean
        get() = sp.getBoolean(KEY_AUTO_BACKUP, false)
        set(value) = sp.edit().putBoolean(KEY_AUTO_BACKUP, value).apply()

    var lastAutoBackupStatus: String
        get() = sp.getString(KEY_LAST_AUTO_STATUS, "")?.trim().orEmpty()
        set(value) = sp.edit().putString(KEY_LAST_AUTO_STATUS, value.trim()).apply()

    fun getLastBackupHash(deviceKey: String): String =
        sp.getString("${KEY_LAST_HASH_PREFIX}$deviceKey", "")?.trim().orEmpty()

    fun setLastBackupHash(deviceKey: String, hash: String) {
        sp.edit().putString("${KEY_LAST_HASH_PREFIX}$deviceKey", hash.trim()).apply()
    }

    fun clearLastBackupHash(deviceKey: String) {
        sp.edit()
            .remove("${KEY_LAST_HASH_PREFIX}$deviceKey")
            .remove("${KEY_LAST_SECTIONS_PREFIX}$deviceKey")
            .apply()
    }

    fun getLastSectionHashes(deviceKey: String): String =
        sp.getString("${KEY_LAST_SECTIONS_PREFIX}$deviceKey", "")?.trim().orEmpty()

    fun setLastSectionHashes(deviceKey: String, json: String) {
        sp.edit().putString("${KEY_LAST_SECTIONS_PREFIX}$deviceKey", json.trim()).apply()
    }

    fun defaultDeviceName(): String {
        val model = Build.MODEL?.trim()?.take(24).orEmpty()
        if (model.isNotEmpty()) return model
        val uiMode = appContext.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        if (uiMode?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) return "TV"
        val sw = appContext.resources.configuration.smallestScreenWidthDp
        return if (sw >= 600) "Tablet" else "Telefon"
    }

    fun isShortCodeMatched(): Boolean = FirebaseVault.tryResolve(serverInput) != null

    private fun resolveRoomBaseUrl(): String? {
        val pin = profilePin.trim()
        if (!PIN_REGEX.matches(pin)) return null
        val input = serverInput.trim()
        val fromVault = FirebaseVault.tryResolve(input)
        return when {
            fromVault != null ->
                "$fromVault/${input.lowercase(Locale.ROOT)}/rooms/$pin/hesapren_devices_v1"
            input.startsWith("https://", ignoreCase = true) || input.startsWith("http://", ignoreCase = true) ->
                "${input.trimEnd('/')}/rooms/$pin/hesapren_devices_v1"
            else -> null
        }
    }

    fun resolveDevicesRootUrl(): String? = resolveRoomBaseUrl()?.let { "$it.json" }

    fun resolveDeviceUrl(deviceKey: String = currentDeviceKey()): String? {
        val safeKey = normalizeDeviceKey(deviceKey)
        return resolveRoomBaseUrl()?.let { "$it/$safeKey.json" }
    }

    fun isConfigured(): Boolean = resolveDevicesRootUrl() != null

    companion object {
        private const val PREFS_NAME = "hesap_ren_prefs_v1"
        private const val KEY_SERVER_INPUT = "server_input"
        private const val KEY_PIN = "profile_pin"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_INCLUDE_SETTINGS = "include_settings"
        private const val KEY_INCLUDE_CS_SETTINGS = "include_cs_settings"
        private const val KEY_AUTO_BACKUP = "auto_backup_on_start"
        private const val KEY_LAST_AUTO_STATUS = "last_auto_backup_status"
        private const val KEY_LAST_HASH_PREFIX = "last_backup_hash_"
        private const val KEY_LAST_SECTIONS_PREFIX = "last_backup_sections_"
        private val PIN_REGEX = Regex("^\\d{6}$")

        fun normalizeDeviceKey(raw: String): String {
            val mapped = buildString(raw.length) {
                for (ch in raw.trim()) {
                    when (ch) {
                        'ç', 'Ç' -> append('c')
                        'ğ', 'Ğ' -> append('g')
                        'ı', 'İ', 'I' -> append('i')
                        'ö', 'Ö' -> append('o')
                        'ş', 'Ş' -> append('s')
                        'ü', 'Ü' -> append('u')
                        else -> append(ch.lowercaseChar())
                    }
                }
            }
            val cleaned = mapped
                .replace(Regex("[^a-z0-9]+"), "_")
                .trim('_')
                .take(40)
            return if (cleaned.isNotEmpty()) cleaned else "cihaz"
        }
    }
}
