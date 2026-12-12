package com.victorpiaskowski.taalhulp.app

import android.content.Context
import android.content.SharedPreferences
import com.victorpiaskowski.taalhulp.core.TaalhulpSettings

/**
 * Keeps [TaalhulpSettings] in the app's preferences. The keyboard and the settings app run in the
 * same app, so they share them directly. They survive app updates, and Android's backup brings
 * them back after a reinstall when backup is on (Settings → System → Backup).
 */
class SettingsStore(context: Context) {
    private val prefs: SharedPreferences = context.getSharedPreferences("taalhulp", Context.MODE_PRIVATE)

    fun load(): TaalhulpSettings = TaalhulpSettings.fromJson(prefs.getString(KEY, null))

    fun save(settings: TaalhulpSettings) {
        prefs.edit().putString(KEY, settings.toJson()).apply()
    }

    /** Calls [onChange] whenever the settings change (e.g. in the app while the keyboard is open). */
    fun observe(onChange: () -> Unit): SharedPreferences.OnSharedPreferenceChangeListener {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key -> if (key == KEY) onChange() }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return listener
    }

    fun stopObserving(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private companion object {
        const val KEY = "settings.v1"
    }
}
