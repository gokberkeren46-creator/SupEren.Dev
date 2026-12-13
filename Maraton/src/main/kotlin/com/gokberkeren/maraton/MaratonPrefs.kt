package com.gokberkeren.maraton

import android.content.Context

class MaratonPrefs(context: Context) {

    private val sp = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = sp.getBoolean(KEY_ENABLED, true)
        set(value) = sp.edit().putBoolean(KEY_ENABLED, value).apply()

    /** false = Bu Sezon, true = Tüm Dizi */
    var defaultScopeAllSeries: Boolean
        get() = sp.getBoolean(KEY_SCOPE_ALL, false)
        set(value) = sp.edit().putBoolean(KEY_SCOPE_ALL, value).apply()

    var dailyEpisodes: Int
        get() = sp.getInt(KEY_DAILY_EPISODES, 2).coerceIn(1, 10)
        set(value) = sp.edit().putInt(KEY_DAILY_EPISODES, value.coerceIn(1, 10)).apply()

    var playbackSpeed: Float
        get() = sp.getFloat(KEY_SPEED, 1.1f).coerceIn(1.0f, 2.0f)
        set(value) = sp.edit().putFloat(KEY_SPEED, value.coerceIn(1.0f, 2.0f)).apply()

    var fallbackEpisodeMinutes: Int
        get() = sp.getInt(KEY_FALLBACK_MINUTES, 45).coerceIn(10, 120)
        set(value) = sp.edit().putInt(KEY_FALLBACK_MINUTES, value.coerceIn(10, 120)).apply()

    companion object {
        private const val PREFS_NAME = "maraton_prefs_v1"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_SCOPE_ALL = "scope_all"
        private const val KEY_DAILY_EPISODES = "daily_episodes"
        private const val KEY_SPEED = "playback_speed_v4"
        private const val KEY_FALLBACK_MINUTES = "fallback_minutes"
    }
}
