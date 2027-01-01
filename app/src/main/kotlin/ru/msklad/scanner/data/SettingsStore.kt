package ru.msklad.scanner.data

import android.content.Context

/**
 * Настройки подключения и работы.
 *
 * В 1.8.0-lite режимов больше нет: приложение всегда работает с локальной базой, поэтому
 * нет ни сервера печати этикеток, ни переключателей «офлайн/онлайн» и «сканер/клавиатура».
 */
data class Settings(
    val login: String = "",
    val password: String = "",
    val moveInput: String = "",
    /** Адрес локального сервера печати этикеток (labelserver); пусто — кнопка ЭТИК скрыта. */
    val printServer: String = "",
    val supplyInput: String = "",
    val lossInput: String = "",
    /** Пропускать в режиме сканирования только внутренние штрихкоды (начинаются с 2). */
    val internalBarcodesOnly: Boolean = false,
    /** Сколько позиций отправлять в одном запросе при пакетной выгрузке. */
    val batchSize: Int = DEFAULT_BATCH,
    /**
     * Универсальный поиск по складам (1.11.0): лупа в строке П · О · С и лупа у поля кода.
     * Сами данные живут в [StockStore] и грузятся только по кнопке в настройках.
     */
    val stockSearchEnabled: Boolean = false,
    /** Режим работы приложения (1.17.0): «Инвентаризация» (по умолчанию) или «Перемещения». */
    val workMode: WorkMode = WorkMode.INVENTORY,
) {
    val hasCredentials: Boolean get() = login.isNotBlank() && password.isNotBlank()

    fun documentNumber(type: DocumentType): String = when (type) {
        DocumentType.MOVE -> moveInput
        DocumentType.SUPPLY -> supplyInput
        DocumentType.LOSS -> lossInput
    }

    companion object {
        const val DEFAULT_BATCH = 50
        const val MIN_BATCH = 1
        const val MAX_BATCH = 500
    }
}

/**
 * Настройки поверх [Prefs], чтобы хранилище проверялось обычными JVM-тестами на `MapPrefs`.
 * Ключи и формат значений — прежние (1.13.0); Android-обвязка — [settingsStore].
 */
class SettingsStore(private val prefs: Prefs) {

    fun load() = Settings(
        login = prefs.getString(KEY_LOGIN, "").orEmpty(),
        password = prefs.getString(KEY_PASSWORD, "").orEmpty(),
        moveInput = prefs.getString(KEY_MOVE, "").orEmpty(),
        printServer = prefs.getString(KEY_PRINT_SERVER, "").orEmpty(),
        supplyInput = prefs.getString(KEY_SUPPLY, "").orEmpty(),
        lossInput = prefs.getString(KEY_LOSS, "").orEmpty(),
        internalBarcodesOnly = prefs.getBoolean(KEY_INTERNAL_BARCODES, false),
        batchSize = prefs.getInt(KEY_BATCH, Settings.DEFAULT_BATCH)
            .coerceIn(Settings.MIN_BATCH, Settings.MAX_BATCH),
        stockSearchEnabled = prefs.getBoolean(KEY_STOCK_SEARCH, false),
        workMode = WorkMode.fromKey(prefs.getString(KEY_WORK_MODE, null)),
    )

    fun save(settings: Settings) {
        prefs.putString(KEY_LOGIN, settings.login)
        prefs.putString(KEY_PASSWORD, settings.password)
        prefs.putString(KEY_MOVE, settings.moveInput)
        prefs.putString(KEY_PRINT_SERVER, settings.printServer)
        prefs.putString(KEY_SUPPLY, settings.supplyInput)
        prefs.putString(KEY_LOSS, settings.lossInput)
        prefs.putBoolean(KEY_INTERNAL_BARCODES, settings.internalBarcodesOnly)
        prefs.putInt(KEY_BATCH, settings.batchSize.coerceIn(Settings.MIN_BATCH, Settings.MAX_BATCH))
        prefs.putBoolean(KEY_STOCK_SEARCH, settings.stockSearchEnabled)
        prefs.putString(KEY_WORK_MODE, settings.workMode.key)
    }

    private companion object {
        const val KEY_LOGIN = "login"
        const val KEY_PASSWORD = "password"
        const val KEY_MOVE = "move"
        const val KEY_PRINT_SERVER = "print_server"
        const val KEY_SUPPLY = "supply"
        const val KEY_LOSS = "loss"
        const val KEY_INTERNAL_BARCODES = "internal_barcodes_only"
        const val KEY_BATCH = "batch_size"
        const val KEY_STOCK_SEARCH = "stock_search_enabled"
        const val KEY_WORK_MODE = "work_mode"
    }
}

/** Хранилище настроек приложения: SharedPreferences «settings», как и до 1.13.0. */
fun settingsStore(context: Context): SettingsStore = SettingsStore(AndroidPrefs(context, "settings"))
