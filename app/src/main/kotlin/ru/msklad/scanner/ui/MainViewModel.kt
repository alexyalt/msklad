package ru.msklad.scanner.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.msklad.scanner.R
import ru.msklad.scanner.data.CodeInput
import ru.msklad.scanner.data.DocInfo
import ru.msklad.scanner.data.DocumentRepository
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.JournalEntry
import ru.msklad.scanner.data.OfflineExport
import ru.msklad.scanner.data.OfflineItem
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.OperationEvent
import ru.msklad.scanner.data.OperationRecorder
import ru.msklad.scanner.data.OperationLog
import ru.msklad.scanner.data.operationLog
import ru.msklad.scanner.data.offlineStore
import ru.msklad.scanner.data.stockStore
import ru.msklad.scanner.data.Settings
import ru.msklad.scanner.data.RepositoryFactory
import ru.msklad.scanner.data.settingsStore
import ru.msklad.scanner.data.StockDirectory
import ru.msklad.scanner.data.StockItem
import ru.msklad.scanner.data.StorePicker
import ru.msklad.scanner.data.formatQuantity
import ru.msklad.scanner.data.WorkMode

/**
 * Модель главного экрана в режиме «только офлайн».
 *
 * Приложение не переключается между онлайн и офлайном: сначала загружаем базу остатков,
 * потом работаем с локальной копией, правим её сканами и в конце отправляем пакетами.
 */
class MainViewModel(app: Application) : AndroidViewModel(app), JournalHost, NetworkHost, SettingsHost {

    private val store = offlineStore(app)
    private val stockDirectoryStore = stockStore(app)
    private val opLog: OperationLog = operationLog(app)
    private val operations = OperationRecorder(opLog) { _snapshot.value }
    private val screenSettings = ScreenSettings(settingsStore(app), store, stockDirectoryStore, viewModelScope, this)

    private val _snapshot = MutableStateFlow(store.load())
    val snapshot: StateFlow<OfflineSnapshot> = _snapshot

    private val _docs = MutableStateFlow(store.loadDocs())
    val docs: StateFlow<Map<DocumentType, DocInfo>> = _docs

    private val _docType = MutableStateFlow(DocumentType.MOVE)
    val docType: StateFlow<DocumentType> = _docType

    private val _result = MutableStateFlow(ResultView())
    val result: StateFlow<ResultView> = _result

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy

    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status

    /** Сканер (камера) по умолчанию выключен: на экране только кнопка «Вкл.», журнал занимает весь остаток. */
    private val _scannerOn = MutableStateFlow(false)
    val scannerOn: StateFlow<Boolean> = _scannerOn

    /**
     * Тяжёлый справочник «остатки по складам» (1.11.0): грузится только по кнопке в
     * настройках. С диска читается один раз на старте в фоне, дальше — только из памяти.
     */
    private val _stockDirectory = MutableStateFlow(StockDirectory())
    val stockDirectory: StateFlow<StockDirectory> = _stockDirectory

    /** Переключатель «Универсальный поиск по складам» из настроек. */
    private val _stockSearchEnabled = MutableStateFlow(screenSettings.current.stockSearchEnabled)
    val stockSearchEnabled: StateFlow<Boolean> = _stockSearchEnabled

    /** Режим работы приложения (1.17.0): «Инвентаризация» или «Перемещения». */
    private val _workMode = MutableStateFlow(screenSettings.current.workMode)
    val workMode: StateFlow<WorkMode> = _workMode

    private val _lastSyncAt = MutableStateFlow(store.lastSyncAt())
    val lastSyncAt: StateFlow<Long> = _lastSyncAt

    private val _sounds = Channel<Sound>(Channel.CONFLATED)
    val sounds = _sounds.receiveAsFlow()

    private val _clearInput = Channel<Unit>(Channel.CONFLATED)
    val clearInput = _clearInput.receiveAsFlow()

    private val text: UiText = AndroidUiText(app)
    private val renderer = ResultRenderer(text)
    private val syncFlow = SyncFlow(this, text, renderer)
    private val journal = JournalActions(this, text, renderer)
    private val network = NetworkRunner(viewModelScope, this, text)

    init {
        journal.refreshIdle()
        // Справочник тяжёлый: БД не должна ждать его при старте. Читаем с диска в фоне и держим в памяти.
        viewModelScope.launch(Dispatchers.IO) {
            val directory = runCatching { stockDirectoryStore.load() }.getOrNull()
            if (directory != null && directory.hasData) {
                _stockDirectory.value = directory
            } else if (_stockSearchEnabled.value) {
                // Переключатель включён, а справочника нет (например, обновился формат) — качаем заново.
                withContext(Dispatchers.Main) { loadStockDirectory() }
            }
        }
    }

    fun settings(): Settings = screenSettings.current

    /** Настройки могли поменяться на другом экране — перечитываем при возврате. */
    fun reload() = screenSettings.reload()

    /** Смена документа сбрасывает ячейку, выбранную в фильтре склада: она от прошлого документа. */
    fun setDocType(type: DocumentType) {
        _preferredSlotId = ""
        screenSettings.setDocType(type)
    }

    fun setStockSearchEnabled(enabled: Boolean) = screenSettings.setStockSearchEnabled(enabled)

    /** Режим работы из настроек: сохраняется сразу, главный экран перечитывает его в onResume. */
    fun setWorkMode(mode: WorkMode) = screenSettings.setWorkMode(mode)

    /** Позиция тяжёлого справочника по тому, что введено в поле кода (штрихкод, код, артикул, название). */
    fun findStockItem(query: String): StockItem? = screenSettings.findStockItem(query)

    fun setScannerOn(on: Boolean) = screenSettings.setScannerOn(on)

    fun documentName(type: DocumentType): String = screenSettings.documentName(type)

    /**
     * Какие документы вообще можно выбирать на главном экране: перемещение есть всегда,
     * оприходование и списание — только если имя документа загрузилось.
     */
    fun selectableTypes(): Set<DocumentType> = screenSettings.selectableTypes()

    /** Позиции склада для окна выбора товара: источник или получатель. */
    fun storeItems(onTarget: Boolean): List<OfflineItem> = screenSettings.storeItems(onTarget)

    // ------------------------------------------------------------ ввод кодов

    /**
     * Код со сканера. Возвращает true, если код принят и его стоит показать в поле ввода.
     *
     * Дубли одного и того же штрихкода в пределах окна подавления (1200 мс) гасятся: камера видит
     * один и тот же товар десятки раз в секунду и без этого добавляла бы десятки лишних сканов.
     */
    fun onScanned(raw: String): Boolean = journal.onScanned(raw)

    /** Ручной ввод: код, название или артикул плюс количество. */
    fun submit(raw: String, quantityRaw: String) = journal.submit(raw, quantityRaw)

    fun adjust(seq: Long, delta: Double) = journal.adjust(seq, delta)

    /** Удаление строки из журнала: локальный остаток сразу возвращается к базовому. */
    fun remove(seq: Long) = journal.remove(seq)

    fun clearJournal() = journal.clearJournal()

    /** «Загр. расх.» на листе списания: все оставшиеся остатки исходного склада становятся строками списания. */
    fun fillLoss() = journal.fillLoss()

    // ------------------------------------------------------------ сеть

    /** Загрузка локальной базы: остатки двух складов перемещения. */
    fun loadBase() {
        if (_busy.value) return
        val repo = repository() ?: return
        network.run(R.string.network_loading_base) { syncFlow.loadBase(repo) }
    }

    /**
     * Тяжёлая загрузка по запросу из настроек: отчёт «Остатки по складам» и вся номенклатура.
     *
     * Отдельно от [loadBase]: снимок двух складов перемещения лёгкий и грузится часто, а этот
     * справочник — редко и по кнопке. После загрузки лежит в памяти и в [StockStore] и с диска
     * больше не перечитывается до следующего запуска приложения.
     */
    fun loadStockDirectory() {
        if (_busy.value) return
        val repo = repository() ?: return
        network.run(R.string.network_loading_stock) {
            _status.value = text.get(R.string.status_stock_loading)
            when (val loaded = syncFlow.loadStockDirectory(repo)) {
                DirectoryLoad.Discarded -> {
                    // Переключатель успели выключить во время загрузки — базу не сохраняем.
                    withContext(Dispatchers.IO) { stockDirectoryStore.clear() }
                    _stockDirectory.value = StockDirectory()
                }
                is DirectoryLoad.Loaded -> {
                    _stockDirectory.value = loaded.directory
                    withContext(Dispatchers.IO) { stockDirectoryStore.save(loaded.directory) }
                }
            }
        }
    }

    /** Пакетная отправка всей открытой очереди и проверка доставки. */
    fun sync() {
        if (_busy.value) return
        val open = _snapshot.value.openEntries
        if (open.isEmpty()) {
            info(text.get(R.string.sync_empty))
            return
        }
        val repo = repository() ?: return
        network.run(R.string.network_sending) { syncFlow.sync(repo, open) }
    }

    /** Проверка доставки без записи: какие строки реально лежат в документах. */
    fun checkDelivery() {
        if (_busy.value) return
        val open = _snapshot.value.openEntries
        if (open.isEmpty()) {
            info(text.get(R.string.sync_empty))
            return
        }
        val repo = repository() ?: return
        network.run(R.string.network_checking) { info(syncFlow.checkDelivery(repo)) }
    }

    override fun markSent(sent: List<JournalEntry>) = journal.markSent(sent)

    /** Поля ввода главного экрана (было в MainActivity, 1.13.0): что положить при выборе позиции и шаг «−/+». */
    fun pickCode(item: OfflineItem): String = item.code.ifBlank { item.name }
    fun pickQuantity(item: OfflineItem, onTarget: Boolean): String = formatQuantity(StorePicker.quantity(item, onTarget))
    fun pickStockCode(item: StockItem): String = item.code.ifBlank { item.name }
    fun copyCode(entry: JournalEntry): String = entry.code
    fun quantityAfterStep(current: String, delta: Double): String =
        formatQuantity(((CodeInput.parseQuantity(current, fallback = 0.0) ?: 0.0) + delta).coerceAtLeast(0.0))

    // ------------------------------------------------------------ служебное

    fun exportText(): String = OfflineExport.text(_snapshot.value.entries)

    fun exportOperationLog(): String = operationLog(getApplication<Application>()).exportText()

    fun summaryLines(): List<String> = renderer.summary(_snapshot.value, _lastSyncAt.value, store.lastSyncLines())

    override fun logOperation(entry: JournalEntry, event: OperationEvent, quantity: Double) = operations.append(entry, event, quantity)

    // ------------------------------------------------------------ SyncHost

    override val currentSettings: Settings get() = screenSettings.current
    override val currentSnapshot: OfflineSnapshot get() = _snapshot.value
    override val currentDocs: Map<DocumentType, DocInfo> get() = _docs.value
    override val currentLastSyncAt: Long get() = _lastSyncAt.value
    override val currentDocType: DocumentType get() = _docType.value
    override val preferredSlotId: String get() = _preferredSlotId
    override fun clearPreferredSlot() { _preferredSlotId = "" }

    /** Ячейка из фильтра списка склада, из которой выбрана позиция: пойдёт в документ списания/оприходования. */
    private var _preferredSlotId: String = ""

    /**
     * Запоминает ячейку, по которой отфильтрован список склада, когда из него выбрана позиция.
     * Для склада-получателя ячейка к списанию/оприходованию не относится — сбрасываем.
     */
    fun rememberPickCell(slotId: String, onTarget: Boolean) {
        _preferredSlotId = if (onTarget || _docType.value == DocumentType.MOVE) "" else slotId
    }

    override val isBusy: Boolean get() = _busy.value
    override fun setBusy(busy: Boolean) { _busy.value = busy }
    override fun clearInput() { _clearInput.trySend(Unit) }
    override val currentStockDirectory: StockDirectory get() = _stockDirectory.value
    override fun setStockSearchEnabledValue(enabled: Boolean) { _stockSearchEnabled.value = enabled }
    override fun setWorkModeValue(mode: WorkMode) { _workMode.value = mode }
    override fun setDocsValue(docs: Map<DocumentType, DocInfo>) { _docs.value = docs }
    override fun setSnapshotValue(snapshot: OfflineSnapshot) { _snapshot.value = snapshot }
    override fun setDocTypeValue(type: DocumentType) { _docType.value = type }
    override fun setScannerOnValue(on: Boolean) { _scannerOn.value = on }
    override fun setStockDirectoryValue(directory: StockDirectory) { _stockDirectory.value = directory }

    override fun saveDocs(docs: Map<DocumentType, DocInfo>) { setDocsValue(docs); store.saveDocs(docs.values) }

    override fun setStatus(text: String) { _status.value = text }

    override fun setResult(view: ResultView) { _result.value = view }

    override fun sound(sound: Sound) { _sounds.trySend(sound) }

    override fun saveLastSync(at: Long, lines: List<String>) { store.saveLastSync(at, lines) }

    private fun repository(): DocumentRepository? {
        val current = screenSettings.current
        if (!current.hasCredentials) { fail(text.get(R.string.error_no_credentials)); return null }
        return RepositoryFactory.create(current, network::onLine)
    }

    override fun save(snapshot: OfflineSnapshot) { _snapshot.value = snapshot; store.save(snapshot) }

    override fun stampSync() { _lastSyncAt.value = System.currentTimeMillis() }

    override fun info(message: String) { _result.value = ResultView(title = message, highlight = Highlight.NONE) }

    override fun fail(message: String) { _result.value = ResultView(title = message, highlight = Highlight.ERROR); _sounds.trySend(Sound.ERROR) }

    companion object {
        @Volatile
        private var sharedInstance: MainViewModel? = null

        /**
         * Один экземпляр модели на приложение: главный экран и настройки работают с одним
         * состоянием (журнал, база, результат). Поэтому отправка и загрузка базы из настроек
         * видны на экране сканирования сразу, а уход с экрана настроек не обрывает запрос.
         */
        fun shared(app: Application): MainViewModel =
            sharedInstance ?: synchronized(this) {
                sharedInstance ?: MainViewModel(app.applicationContext as Application)
                    .also { sharedInstance = it }
            }

    }
}
