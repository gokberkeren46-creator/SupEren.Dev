package com.gokberkeren.kendisunucum

import android.content.Context
import android.util.Base64
import java.util.Locale

enum class ServerMode(val code: String, val label: String) {
    AUTO("AUTO", "Otomatik Algıla"),
    DRIVE("DRIVE", "Google Drive"),
    WEBDAV_HTTP("WEBDAV_HTTP", "WebDAV / HTTP Dizin"),
    JSON("JSON", "JSON / Apps Script");

    companion object {
        fun fromCode(code: String?): ServerMode =
            entries.firstOrNull { it.code.equals(code, ignoreCase = true) } ?: AUTO
    }
}

class KendiSunucumPrefs(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var serverMode: ServerMode
        get() = ServerMode.fromCode(sp.getString(KEY_MODE, ServerMode.AUTO.code))
        set(value) = sp.edit().putString(KEY_MODE, value.code).apply()

    var serverUrl: String
        get() = sp.getString(KEY_URL, "")?.trim().orEmpty()
        set(value) = sp.edit().putString(KEY_URL, value.trim()).apply()

    var driveApiKey: String
        get() = sp.getString(KEY_DRIVE_API_KEY, "")?.trim().orEmpty()
        set(value) = sp.edit().putString(KEY_DRIVE_API_KEY, value.trim()).apply()

    var username: String
        get() = sp.getString(KEY_USERNAME, "")?.trim().orEmpty()
        set(value) = sp.edit().putString(KEY_USERNAME, value.trim()).apply()

    var password: String
        get() = sp.getString(KEY_PASSWORD, "").orEmpty()
        set(value) = sp.edit().putString(KEY_PASSWORD, value).apply()

    var tmdbEnrichEnabled: Boolean
        get() = sp.getBoolean(KEY_TMDB_ENRICH, true)
        set(value) = sp.edit().putBoolean(KEY_TMDB_ENRICH, value).apply()

    /** Comma/space-separated custom video extensions (default: "geo") */
    var customVideoExtensions: String
        get() = sp.getString(KEY_CUSTOM_EXTS, DEFAULT_CUSTOM_EXT)?.trim().takeUnless { it.isNullOrBlank() } ?: DEFAULT_CUSTOM_EXT
        set(value) {
            val cleaned = value.split(',', ';', ' ')
                .map { it.trim().trimStart('.').lowercase(Locale.ROOT) }
                .filter { it.isNotEmpty() && it.all(Char::isLetterOrDigit) }
                .distinct()
                .joinToString(", ")
                .ifBlank { DEFAULT_CUSTOM_EXT }
            sp.edit().putString(KEY_CUSTOM_EXTS, cleaned).apply()
        }

    var serverDisplayName: String
        get() {
            val saved = sp.getString(KEY_DISPLAY_NAME, DEFAULT_DISPLAY_NAME)?.trim().orEmpty()
            return if (saved.isBlank() || saved == "Kendi Sunucum") DEFAULT_DISPLAY_NAME else saved
        }
        set(value) = sp.edit().putString(KEY_DISPLAY_NAME, value.trim().ifBlank { DEFAULT_DISPLAY_NAME }).apply()

    /** Decrypts private short code in memory if matched; otherwise returns raw serverUrl. */
    fun resolvedServerUrl(): String {
        val raw = serverUrl
        return ShortCodeVault.tryResolve(raw) ?: raw
    }

    fun isShortCodeMatched(): Boolean = ShortCodeVault.tryResolve(serverUrl) != null

    fun resolvedRootFolderId(): String? = ShortCodeVault.tryResolveRootFolderId(serverUrl)

    fun allVideoExtensions(): Set<String> {
        val custom = customVideoExtensions
            .split(',', ';', ' ')
            .map { it.trim().trimStart('.').lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
        return STANDARD_VIDEO_EXTS + custom
    }

    fun isConfigured(): Boolean = resolvedServerUrl().isNotBlank()

    fun effectiveMode(): ServerMode {
        val u = resolvedServerUrl().lowercase(Locale.ROOT)
        // Always route Apps Script bridge URLs (including 1905 short code) to JSON bridge mode
        // even if the user manually tapped "Google Drive" in Settings!
        if (u.contains("script.google.com") || u.contains("script.googleusercontent.com")) {
            return ServerMode.JSON
        }
        if (serverMode != ServerMode.AUTO) return serverMode
        return when {
            u.endsWith(".json") -> ServerMode.JSON
            u.contains("drive.google.com") || (!u.startsWith("http") && u.length in 18..64 && u.all { it.isLetterOrDigit() || it == '-' || it == '_' }) -> ServerMode.DRIVE
            else -> ServerMode.WEBDAV_HTTP
        }
    }

    fun buildBasicAuthHeader(): String? {
        if (username.isBlank() && password.isBlank()) return null
        val raw = "$username:$password"
        val encoded = Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "Basic $encoded"
    }

    companion object {
        private const val PREFS_NAME = "kendi_sunucum_prefs_v1"
        private const val KEY_MODE = "server_mode"
        private const val KEY_URL = "server_url"
        private const val KEY_DRIVE_API_KEY = "drive_api_key"
        private const val KEY_USERNAME = "username"
        private const val KEY_PASSWORD = "password"
        private const val KEY_TMDB_ENRICH = "tmdb_enrich"
        private const val KEY_CUSTOM_EXTS = "custom_video_exts"
        private const val KEY_DISPLAY_NAME = "display_name"
        private const val DEFAULT_CUSTOM_EXT = "geo"
        private const val DEFAULT_DISPLAY_NAME = "Depo.Ren"
        val STANDARD_VIDEO_EXTS = setOf("mp4", "mkv", "webm", "m3u8", "avi", "mov", "m4v", "ts")
    }
}
