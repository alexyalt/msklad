package ru.msklad.scanner.testing

import ru.msklad.scanner.data.Prefs

/**
 * Хранилище в памяти вместо `SharedPreferences`.
 *
 * Нужно, чтобы офлайн-база проверялась обычными тестами: `SharedPreferences` есть только
 * на устройстве, и без этой подмены весь формат снимка и перенос данных оставались бы
 * непокрытыми.
 */
class MapPrefs : Prefs {

    private val values = LinkedHashMap<String, Any?>()

    override fun getString(key: String, fallback: String?): String? =
        values[key] as String? ?: fallback

    override fun putString(key: String, value: String) {
        values[key] = value
    }

    override fun getBoolean(key: String, fallback: Boolean): Boolean =
        values[key] as Boolean? ?: fallback

    override fun putBoolean(key: String, value: Boolean) {
        values[key] = value
    }

    override fun getLong(key: String, fallback: Long): Long = values[key] as Long? ?: fallback

    override fun putLong(key: String, value: Long) {
        values[key] = value
    }

    override fun getInt(key: String, fallback: Int): Int = values[key] as Int? ?: fallback

    override fun putInt(key: String, value: Int) {
        values[key] = value
    }

    override fun remove(vararg keys: String) {
        for (key in keys) values.remove(key)
    }

    // ------------------------------------------------------------ для тестов

    /** Сырое значение в обход обычной записи: так проверяются старые и битые файлы. */
    fun putRaw(key: String, value: String) {
        values[key] = value
    }

    fun has(key: String): Boolean = values.containsKey(key)
}
