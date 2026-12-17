package ru.msklad.scanner.data

import android.content.Context

/**
 * Хранилище тяжёлого справочника «остатки по складам» (1.11.0).
 *
 * Отдельный файл настроек, а не [OfflineStore]: снимок двух складов перемещения читается на каждом шаге
 * сканирования и пухнуть не должен. Справочник грузится только по запросу из настроек, а дальше живёт в
 * памяти ([ru.msklad.scanner.ui.MainViewModel]) и с диска читается один раз на старте.
 */
class StockStore(
    private val prefs: Prefs,
    private val codec: OfflineCodec = OfflineCodec(),
) {
    fun load(): StockDirectory = codec.decodeDirectory(prefs.getString(KEY_DIRECTORY))

    fun save(directory: StockDirectory) {
        prefs.putString(KEY_DIRECTORY, codec.encodeDirectory(directory))
    }

    fun clear() {
        prefs.remove(KEY_DIRECTORY)
    }

    companion object {
        const val PREFS = "stock_directory"
        private const val KEY_DIRECTORY = "directory"
    }
}

/** Файл справочника «остатки по складам» — единственное место, где [StockStore] знает про Android. */
fun stockStore(context: Context): StockStore = StockStore(AndroidPrefs(context, StockStore.PREFS))
