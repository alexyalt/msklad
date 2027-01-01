package ru.msklad.scanner.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ru.msklad.scanner.data.DocInfo
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.OfflineItem
import ru.msklad.scanner.data.OfflineStore
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.Settings
import ru.msklad.scanner.data.SettingsStore
import ru.msklad.scanner.data.StockDirectory
import ru.msklad.scanner.data.StockItem
import ru.msklad.scanner.data.StockStore
import ru.msklad.scanner.data.StorePicker
import ru.msklad.scanner.data.WorkMode

/**
 * Состояние экрана, которое нужно настройкам и выборкам главного экрана (вынесено из
 * MainViewModel в 1.13.0). В приложении это [MainViewModel], в тестах — подстановка.
 */
interface SettingsHost {
    val currentDocs: Map<DocumentType, DocInfo>
    val currentSnapshot: OfflineSnapshot
    val currentStockDirectory: StockDirectory

    fun setStockSearchEnabledValue(enabled: Boolean)
    fun setWorkModeValue(mode: WorkMode)
    fun setDocsValue(docs: Map<DocumentType, DocInfo>)
    fun setSnapshotValue(snapshot: OfflineSnapshot)
    fun setDocTypeValue(type: DocumentType)
    fun setScannerOnValue(on: Boolean)
    fun setStockDirectoryValue(directory: StockDirectory)
}

/**
 * Настройки главного экрана и простые выборки по состоянию: перечитывание настроек при
 * возврате с экрана настроек, переключатель «Универсальный поиск по складам», выбор типа
 * документа, позиции складов, имена документов. Вынесено из MainViewModel (1.13.0);
 * порядок действий, ключи и тексты не менялись.
 */
class ScreenSettings(
    private val settingsStore: SettingsStore,
    private val store: OfflineStore,
    private val stockDirectoryStore: StockStore,
    private val scope: CoroutineScope,
    private val host: SettingsHost,
) {

    var current: Settings = settingsStore.load()
        private set

    /** Настройки могли поменяться на другом экране — перечитываем при возврате. */
    fun reload() {
        current = settingsStore.load()
        host.setStockSearchEnabledValue(current.stockSearchEnabled)
        host.setWorkModeValue(current.workMode)
        host.setDocsValue(store.loadDocs())
        host.setSnapshotValue(store.load())
    }

    fun setDocType(type: DocumentType) = host.setDocTypeValue(type)

    /**
     * Переключатель «Универсальный поиск по складам» в настройках: сохраняем сразу его, а не только
     * по «Начать» — иначе уход с экрана настроек без «Начать» тихо терял бы переключатель.
     */
    fun setStockSearchEnabled(enabled: Boolean) {
        if (current.stockSearchEnabled == enabled) return
        current = current.copy(stockSearchEnabled = enabled)
        settingsStore.save(current)
        host.setStockSearchEnabledValue(enabled)
        if (!enabled) {
            // Выключили — скачанная база остатков и номенклатуры удаляется.
            host.setStockDirectoryValue(StockDirectory())
            scope.launch(Dispatchers.IO) { stockDirectoryStore.clear() }
        }
    }

    /** Позиция тяжёлого справочника по тому, что введено в поле кода (штрихкод, код, артикул, название). */
    fun findStockItem(query: String): StockItem? = host.currentStockDirectory.find(query)

    fun setScannerOn(on: Boolean) = host.setScannerOnValue(on)

    /**
     * Режим работы (1.17.0): выбор на экране настроек сохраняется сразу, как и переключатель
     * универсального поиска, — возврат в сканер не требует «Начать».
     */
    fun setWorkMode(mode: WorkMode) {
        if (current.workMode == mode) return
        current = current.copy(workMode = mode)
        settingsStore.save(current)
        host.setWorkModeValue(mode)
    }

    fun documentName(type: DocumentType): String =
        host.currentDocs[type]?.name?.takeIf { it.isNotBlank() } ?: current.documentNumber(type)

    /**
     * Какие документы вообще можно выбирать на главном экране.
     *
     * Перемещение есть всегда, а оприходование и списание — только если имя документа
     * загрузилось: сканировать в документ, которого приложение не нашло, бессмысленно,
     * строка уйдёт в отказ при первой же отправке. Кнопки ненайденных документов экран скрывает.
     */
    fun selectableTypes(): Set<DocumentType> {
        val result = mutableSetOf(DocumentType.MOVE)
        for (type in listOf(DocumentType.SUPPLY, DocumentType.LOSS)) {
            if (!host.currentDocs[type]?.name.isNullOrBlank()) result.add(type)
        }
        return result
    }

    /** Позиции склада для окна выбора товара: источник или получатель. */
    fun storeItems(onTarget: Boolean): List<OfflineItem> = StorePicker.items(host.currentSnapshot, onTarget)
}
