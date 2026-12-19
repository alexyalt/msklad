package ru.msklad.scanner.data

import android.content.Context
import android.content.SharedPreferences

/** [Prefs] поверх `SharedPreferences`. */
class AndroidPrefs(context: Context, name: String) : Prefs {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)

    override fun getString(key: String, fallback: String?): String? = prefs.getString(key, fallback)

    override fun putString(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    override fun getBoolean(key: String, fallback: Boolean): Boolean = prefs.getBoolean(key, fallback)

    override fun putBoolean(key: String, value: Boolean) {
        prefs.edit().putBoolean(key, value).apply()
    }

    override fun getLong(key: String, fallback: Long): Long = prefs.getLong(key, fallback)

    override fun putLong(key: String, value: Long) {
        prefs.edit().putLong(key, value).apply()
    }

    override fun getInt(key: String, fallback: Int): Int = prefs.getInt(key, fallback)

    override fun putInt(key: String, value: Int) {
        prefs.edit().putInt(key, value).apply()
    }

    override fun remove(vararg keys: String) {
        val editor = prefs.edit()
        for (key in keys) editor.remove(key)
        editor.apply()
    }
}

/**
 * Хранилище приложения. Единственное место, где [OfflineStore] знает про Android: сам стор
 * принимает [Prefs] и поэтому проверяется тестами без устройства.
 */
fun offlineStore(context: Context): OfflineStore = OfflineStore(
    prefs = AndroidPrefs(context, OfflineStore.PREFS),
    legacyPrefs = AndroidPrefs(context, OfflineStore.LEGACY_PREFS),
)
