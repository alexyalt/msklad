package ru.msklad.scanner.data

import android.content.Context

data class Settings(
    val login: String,
    val password: String,
    val moveInput: String,
    val printServer: String = "",
    val supplyInput: String = "",
    val lossInput: String = "",
    val internalBarcodesOnly: Boolean = false,
    /**
     * Офлайн-режим. Флаг остаётся отдельным ключом (`offline_mode`) для совместимости со старыми
     * сборками; актуальный режим целиком определяет [Settings.mode], см. [resolveMode].
     */
    val offlineMode: Boolean = false,
    /** Гибрид (1.8.0): скан и остатки локально, выгрузка и сверка — в фоне. Приоритетнее [offlineMode]. */
    val hybridMode: Boolean = false,
    /** Сколько последних операций держать в журнале сканирований. */
    val journalLimit: Int = JOURNAL_LIMIT_DEFAULT,
) {
    /** Активный режим работы: собирается из двух флагов, а не хранится третьим ключом. */
    val mode: Mode get() = resolveMode(offlineMode, hybridMode)
}

class SettingsStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("settings", Context.MODE_PRIVATE)

    fun load() = Settings(
        login = prefs.getString(KEY_LOGIN, "").orEmpty(),
        password = prefs.getString(KEY_PASSWORD, "").orEmpty(),
        moveInput = prefs.getString(KEY_MOVE, "").orEmpty(),
        printServer = prefs.getString(KEY_PRINT_SERVER, "").orEmpty(),
        supplyInput = prefs.getString(KEY_SUPPLY, "").orEmpty(),
        lossInput = prefs.getString(KEY_LOSS, "").orEmpty(),
        internalBarcodesOnly = prefs.getBoolean(KEY_INTERNAL_BARCODES, false),
        offlineMode = prefs.getBoolean(KEY_OFFLINE_MODE, false),
        hybridMode = prefs.getBoolean(KEY_HYBRID_MODE, false),
        journalLimit = normalizeJournalLimit(
            // Ключ читается как Int, но старые сборки могли не писать его вовсе — тогда берём дефолт.
            if (prefs.contains(KEY_JOURNAL_LIMIT)) prefs.getInt(KEY_JOURNAL_LIMIT, JOURNAL_LIMIT_DEFAULT) else null
        ),
    )

    fun save(settings: Settings) {
        prefs.edit()
            .putString(KEY_LOGIN, settings.login)
            .putString(KEY_PASSWORD, settings.password)
            .putString(KEY_MOVE, settings.moveInput)
            .putString(KEY_PRINT_SERVER, settings.printServer)
            .putString(KEY_SUPPLY, settings.supplyInput)
            .putString(KEY_LOSS, settings.lossInput)
            .putBoolean(KEY_INTERNAL_BARCODES, settings.internalBarcodesOnly)
            .putBoolean(KEY_OFFLINE_MODE, settings.offlineMode)
            .putBoolean(KEY_HYBRID_MODE, settings.hybridMode)
            .putInt(KEY_JOURNAL_LIMIT, normalizeJournalLimit(settings.journalLimit))
            .apply()
    }

    /**
     * Переключатель режима меняется с трёх экранов — пишем оба флага одним редактированием, не трогая
     * остальные поля. Ключ `offline_mode` не удаляем: его читают сборки до 1.8.0.
     */
    fun setMode(mode: Mode) {
        val (offline, hybrid) = flagsOf(mode)
        prefs.edit()
            .putBoolean(KEY_OFFLINE_MODE, offline)
            .putBoolean(KEY_HYBRID_MODE, hybrid)
            .apply()
    }

    /** Старый переключатель «офлайн вкл/выкл» (MainViewModel): включение даёт OFFLINE, выключение — ONLINE, гибрид снимается. */
    fun setOfflineMode(enabled: Boolean) = setMode(if (enabled) Mode.OFFLINE else Mode.ONLINE)

    fun mode(): Mode = resolveMode(
        offline = prefs.getBoolean(KEY_OFFLINE_MODE, false),
        hybrid = prefs.getBoolean(KEY_HYBRID_MODE, false),
    )

    private companion object {
        const val KEY_LOGIN = "login"
        const val KEY_PASSWORD = "password"
        const val KEY_MOVE = "move"
        const val KEY_PRINT_SERVER = "print_server"
        const val KEY_SUPPLY = "supply"
        const val KEY_LOSS = "loss"
        const val KEY_INTERNAL_BARCODES = "internal_barcodes_only"

        /** Ключ 1.7.0: остаётся, чтобы старые сборки и миграция видели офлайн. */
        const val KEY_OFFLINE_MODE = "offline_mode"
        const val KEY_HYBRID_MODE = "hybrid_mode"
        const val KEY_JOURNAL_LIMIT = "journal_limit"
    }
}
