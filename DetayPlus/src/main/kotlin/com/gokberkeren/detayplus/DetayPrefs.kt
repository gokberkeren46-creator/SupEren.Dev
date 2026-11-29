package com.gokberkeren.detayplus

import android.content.Context
import android.content.SharedPreferences

class DetayPrefs(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    /** false = normal size (default), true = compact size */
    var compactMode: Boolean
        get() = prefs.getBoolean(KEY_COMPACT, false)
        set(value) = prefs.edit().putBoolean(KEY_COMPACT, value).apply()

    companion object {
        private const val PREFS_NAME = "detay_plus_prefs"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_COMPACT = "compact_mode"
    }
}
