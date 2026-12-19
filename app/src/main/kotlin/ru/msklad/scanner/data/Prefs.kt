package ru.msklad.scanner.data

/**
 * Операции над хранилищем, которые нужны [OfflineStore].
 *
 * Своя прослойка вместо `SharedPreferences` напрямую: без неё хранилище не проверить на
 * обычной JVM, и формат снимка оставался бы непокрытым тестами. Реализация для Android —
 * `AndroidPrefs`, для тестов — `MapPrefs`.
 */
interface Prefs {
    fun getString(key: String, fallback: String? = null): String?
    fun putString(key: String, value: String)
    fun getBoolean(key: String, fallback: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)
    fun getLong(key: String, fallback: Long): Long
    fun putLong(key: String, value: Long)
    fun getInt(key: String, fallback: Int): Int
    fun putInt(key: String, value: Int)
    fun remove(vararg keys: String)
}
