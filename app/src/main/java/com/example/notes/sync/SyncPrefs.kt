package com.example.notes.sync

import android.content.Context
import android.content.SharedPreferences

/** Plain SharedPreferences("cloud_sync"); the file is excluded from Android backup. */
class SyncPrefs(context: Context) {
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    var url: String get() = prefs.getString("url", "").orEmpty()
        private set(v) { prefs.edit().putString("url", v).apply() }
    var token: String get() = prefs.getString("token", "").orEmpty()
        private set(v) { prefs.edit().putString("token", v).apply() }
    var hourly: Boolean get() = prefs.getBoolean("hourly", false)
        set(v) { prefs.edit().putBoolean("hourly", v).apply() }
    var cursor: Long get() = prefs.getLong("cursor", 0L)
        set(v) { prefs.edit().putLong("cursor", v).apply() }
    val lastSuccessMs: Long get() = prefs.getLong("last_success_ms", 0L)
    val lastError: String get() = prefs.getString("last_error", "").orEmpty()
    val configured: Boolean get() = url.isNotBlank() && token.isNotBlank()

    fun recordSuccess() { prefs.edit().putLong("last_success_ms", System.currentTimeMillis()).putString("last_error", "").apply() }
    fun recordError(message: String) { prefs.edit().putString("last_error", message).apply() }

    /** Returns true when the server identity changed: the cursor is reset and the caller must mark all rows dirty. */
    fun setServer(newUrl: String, newToken: String): Boolean {
        val u = newUrl.trim().trimEnd('/'); val t = newToken.trim()
        if (u == url && t == token) return false
        url = u; token = t
        prefs.edit().putLong("cursor", 0L).putString("last_error", "").apply()
        return true
    }

    fun listen(l: SharedPreferences.OnSharedPreferenceChangeListener) = prefs.registerOnSharedPreferenceChangeListener(l)
    fun unlisten(l: SharedPreferences.OnSharedPreferenceChangeListener) = prefs.unregisterOnSharedPreferenceChangeListener(l)

    companion object { const val NAME = "cloud_sync" }
}
