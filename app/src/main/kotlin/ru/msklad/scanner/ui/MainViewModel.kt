package ru.msklad.scanner.ui

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.msklad.scanner.R
import ru.msklad.scanner.api.ApiException
import ru.msklad.scanner.api.ApiFactory
import ru.msklad.scanner.data.CodeInput
import ru.msklad.scanner.data.DocInfo
import ru.msklad.scanner.data.DocumentRepository
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.JournalEditor
import ru.msklad.scanner.data.JournalEntry
import ru.msklad.scanner.data.ScanDedup
import ru.msklad.scanner.data.OfflineExport
import ru.msklad.scanner.data.OfflineItem
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.OperationEvent
import ru.msklad.scanner.data.OperationLog
import ru.msklad.scanner.data.OperationRecord
import ru.msklad.scanner.data.operationLog
import ru.msklad.scanner.data.offlineStore
import ru.msklad.scanner.data.stockStore
import ru.msklad.scanner.data.Settings
import ru.msklad.scanner.data.SettingsStore
import ru.msklad.scanner.data.StockDirectory
import ru.msklad.scanner.data.StockItem
import ru.msklad.scanner.data.StockGuard
import ru.msklad.scanner.data.StorePicker
import ru.msklad.scanner.data.withUom

enum class Highlight { NONE, SUCCESS, WARNING, ERROR }

/** Строка результата на главном экране: что произошло и как это подсветить. */
data class ResultView(
    val title: String = "",
    val detail: String = "",
    val extra: String = "",
    val highlight: Highlight = Highlight.NONE,
)

enum class Sound { SCAN, SUCCESS, ERROR }

/**
 * Модель главного экрана в режиме «только офлайн».
 *
 * Приложение не переключается между онлайн и офлайном: сначала загружаем базу остатков,
 * потом работаем с локальной копией, правим её сканами и в конце отправляем пакетами.
 */
class MainViewModel(app: Application) : AndroidViewModel(app), SyncHost {

    private val settingsStore = SettingsStore(app)
    private val store = offlineStore(app)
    private val stockDirectoryStore = stockStore(app)
    private val opLog: OperationLog = operationLog(app)
    private var settings: Settings = settingsStore.load()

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
    private val _stockSearchEnabled = MutableStateFlow(settings.stockSearchEnabled)
    val stockSearchEnabled: StateFlow<Boolean> = _stockSearchEnabled

    private val _lastSyncAt = MutableStateFlow(store.lastSyncAt())
    val lastSyncAt: StateFlow<Long> = _lastSyncAt

    private val _sounds = Channel<Sound>(Channel.CONFLATED)
    val sounds = _sounds.receiveAsFlow()

    private val _clearInput = Channel<Unit>(Channel.CONFLATED)
    val clearInput = _clearInput.receiveAsFlow()

    private val dedup = ScanDedup()

    private val networkFeed = NetworkFeed()

    private val text = object : UiText {
        override fun get(resId: Int, vararg args: Any): String =
            getApplication<Application>().getString(resId, *args)
    }
    private val renderer = ResultRenderer(text)
    private val syncFlow = SyncFlow(this, text, renderer)

    private fun startNetworkTask(title: String) {
        networkFeed.start(title)
        renderNetworkProgress()
    }

    private fun stopNetworkTask() {
        networkFeed.stop()
    }

    private fun onNetworkLine(line: String) {
        networkFeed.add(line)
        viewModelScope.launch(Dispatchers.Main.immediate) { renderNetworkProgress() }
    }

    private fun renderNetworkProgress() {
        val progress = networkFeed.progress() ?: return
        _result.value = ResultView(title = progress.first, detail = progress.second, highlight = Highlight.NONE)
    }

    init {
        refreshResult()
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

    fun settings(): Settings = settings

    /** Настройки могли поменяться на другом экране — перечитываем при возврате. */
    fun reload() {
        settings = settingsStore.load()
        _stockSearchEnabled.value = settings.stockSearchEnabled
        _docs.value = store.loadDocs()
        _snapshot.value = store.load()
    }

    fun setDocType(type: DocumentType) {
        _docType.value = type
    }

    /**
     * Переключатель «Универсальный поиск по складам» в настройках: сохраняем сразу его, а не только
     * по «Начать» — иначе уход с экрана настроек без «Начать» тихо терял бы переключатель.
     */
    fun setStockSearchEnabled(enabled: Boolean) {
        if (settings.stockSearchEnabled == enabled) return
        settings = settings.copy(stockSearchEnabled = enabled)
        settingsStore.save(settings)
        _stockSearchEnabled.value = enabled
        if (!enabled) {
            // Выключили — скачанная база остатков и номенклатуры удаляется.
            _stockDirectory.value = StockDirectory()
            viewModelScope.launch(Dispatchers.IO) { stockDirectoryStore.clear() }
        }
    }

    /** Позиция тяжёлого справочника по тому, что введено в поле кода (штрихкод, код, артикул, название). */
    fun findStockItem(query: String): StockItem? = _stockDirectory.value.find(query)

    fun setScannerOn(on: Boolean) {
        _scannerOn.value = on
    }

    fun documentName(type: DocumentType): String =
        _docs.value[type]?.name?.takeIf { it.isNotBlank() } ?: settings.documentNumber(type)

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
            if (!_docs.value[type]?.name.isNullOrBlank()) result.add(type)
        }
        return result
    }

    /** Позиции склада для окна выбора товара: источник или получатель. */
    fun storeItems(onTarget: Boolean): List<OfflineItem> = StorePicker.items(_snapshot.value, onTarget)

    // ------------------------------------------------------------ ввод кодов

    /**
     * Код со сканера. Возвращает true, если код принят и его стоит показать в поле ввода.
     *
     * Дубли одного и того же штрихкода в пределах [DEDUP_MS] гасятся: камера видит один
     * и тот же товар десятки раз в секунду и без этого добавляла бы десятки лишних сканов.
     */
    fun onScanned(raw: String): Boolean {
        val code = CodeInput.clean(raw)
        if (code.isEmpty()) return false
        if (!CodeInput.allowedForScanner(code, settings.internalBarcodesOnly)) return false
        if (!dedup.accept(code, SystemClock.elapsedRealtime())) return false
        return add(product = find(code, allowName = false), code = code, quantity = 1.0, manual = false)
    }

    /** Ручной ввод: код, название или артикул плюс количество. */
    fun submit(raw: String, quantityRaw: String) {
        val code = CodeInput.clean(raw)
        if (code.isEmpty()) {
            fail(getApplication<Application>().getString(R.string.error_code_empty))
            return
        }
        val quantity = CodeInput.parseQuantity(quantityRaw)
        if (quantity == null) {
            fail(getApplication<Application>().getString(R.string.error_quantity))
            return
        }
        add(product = find(code, allowName = true), code = code, quantity = quantity, manual = true)
    }

    private fun find(code: String, allowName: Boolean): OfflineItem? =
        _snapshot.value.find(code, allowName)

    private fun add(product: OfflineItem?, code: String, quantity: Double, manual: Boolean): Boolean {
        val app = getApplication<Application>()
        if (product == null) {
            fail(app.getString(R.string.error_not_found, code))
            return false
        }
        val type = _docType.value
        val snapshot = _snapshot.value
        // Со склада-источника нельзя увести больше, чем там есть. Проверка локальная и до журнала:
        // иначе десяток сканов по штуке при остатке пять уезжает в МойСклад и падает отказом по строке.
        if (type != DocumentType.SUPPLY && StockGuard.exceeds(snapshot, product.href, quantity)) {
            fail(
                app.getString(
                    R.string.error_oversell,
                    withUom(StockGuard.available(snapshot, product.href), product.uom),
                    withUom(quantity, product.uom),
                )
            )
            return false
        }
        val added = JournalEditor.add(snapshot, product, code, quantity, manual, type, System.currentTimeMillis())
        val updated = added.snapshot
        save(updated)
        logOperation(added.entry, OperationEvent.SCAN)

        val shownCode = product.code.ifBlank { code }
        val detail = when (type) {
            DocumentType.MOVE -> app.getString(
                R.string.added_detail_move,
                shownCode,
                withUom(updated.liveSourceQty(product.href), product.uom),
                withUom(quantity, product.uom),
                withUom(updated.liveTargetQty(product.href), product.uom),
            )
            DocumentType.SUPPLY -> app.getString(
                R.string.added_detail_supply,
                shownCode,
                withUom(quantity, product.uom),
                withUom(updated.liveSourceQty(product.href), product.uom),
            )
            DocumentType.LOSS -> app.getString(
                R.string.added_detail_loss,
                shownCode,
                withUom(quantity, product.uom),
                withUom(updated.liveSourceQty(product.href), product.uom),
            )
        }
        _result.value = ResultView(
            title = app.getString(R.string.added_title, product.name, withUom(quantity, product.uom)),
            detail = detail,
            highlight = Highlight.SUCCESS,
        )
        _sounds.trySend(Sound.SUCCESS)
        _clearInput.trySend(Unit)
        return true
    }

    fun adjust(seq: Long, delta: Double) {
        val app = getApplication<Application>()
        when (val result = JournalEditor.adjust(_snapshot.value, seq, delta)) {
            JournalEditor.Adjust.Unchanged -> return
            JournalEditor.Adjust.Sent -> fail(app.getString(R.string.error_line_sent))
            is JournalEditor.Adjust.Exceeds -> fail(
                app.getString(
                    R.string.error_oversell,
                    withUom(result.limit, result.uom),
                    withUom(result.quantity, result.uom),
                )
            )
            is JournalEditor.Adjust.Removed -> remove(seq)
            is JournalEditor.Adjust.Updated -> {
                save(result.snapshot)
                logOperation(result.entry, OperationEvent.ADJUST, result.delta)
                refreshResult()
            }
        }
    }

    /** Удаление строки из журнала: локальный остаток сразу возвращается к базовому. */
    fun remove(seq: Long) {
        val snapshot = _snapshot.value
        val entry = snapshot.entry(seq) ?: return
        save(JournalEditor.remove(snapshot, seq))
        logOperation(entry, OperationEvent.REMOVE, -entry.quantity)
        val app = getApplication<Application>()
        _result.value = ResultView(
            title = app.getString(R.string.removed_title, entry.name),
            detail = app.getString(R.string.removed_detail, withUom(entry.quantity, entry.uom)),
            highlight = Highlight.NONE,
        )
        _sounds.trySend(Sound.SCAN)
    }

    fun clearJournal() {
        val snapshot = _snapshot.value
        if (snapshot.entries.isEmpty()) return
        save(JournalEditor.clear(snapshot))
        for (entry in snapshot.entries) {
            logOperation(entry, OperationEvent.REMOVE, -entry.quantity)
        }
        val app = getApplication<Application>()
        _result.value = ResultView(
            title = app.getString(R.string.journal_cleared),
            detail = app.getString(R.string.journal_cleared_detail),
            highlight = Highlight.NONE,
        )
    }

    /**
     * «Загр. расх.» на листе списания: все оставшиеся остатки исходного склада становятся
     * строками списания. Остальная логика не меняется — строки можно править, удалять и слать.
     */
    fun fillLoss() {
        if (_docType.value != DocumentType.LOSS) return
        val snapshot = _snapshot.value
        val app = getApplication<Application>()
        if (!snapshot.hasBase) {
            fail(app.getString(R.string.result_no_base))
            return
        }
        val entries = JournalEditor.fillLoss(snapshot, System.currentTimeMillis())
        if (entries.isEmpty()) {
            info(app.getString(R.string.fill_loss_empty))
            return
        }
        save(JournalEditor.applyFillLoss(snapshot, entries))
        for (entry in entries) logOperation(entry, OperationEvent.SCAN)
        _result.value = ResultView(
            title = app.getString(R.string.fill_loss_done_title, entries.size),
            detail = app.getString(R.string.fill_loss_done_detail),
            highlight = Highlight.SUCCESS,
        )
        _sounds.trySend(Sound.SUCCESS)
    }

    // ------------------------------------------------------------ сеть

    /** Загрузка локальной базы: остатки двух складов перемещения. */
    fun loadBase() {
        if (_busy.value) return
        val repo = repository() ?: return
        viewModelScope.launch {
            _busy.value = true
            startNetworkTask(getApplication<Application>().getString(R.string.network_loading_base))
            try {
                syncFlow.loadBase(repo)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failTask(e)
            } finally {
                stopNetworkTask()
                _status.value = ""
                _busy.value = false
            }
        }
    }

    /**
     * Тяжёлая загрузка по запросу из настроек: отчёт «Остатки по складам» и вся номенклатура.
     *
     * Отдельно от [loadBase]: снимок двух складов перемещения лёгкий и грузится часто, а этот справочник —
     * редко и по кнопке. После загрузки лежит в памяти и в [StockStore] и с диска больше не перечитывается
     * до следующего запуска приложения.
     */
    fun loadStockDirectory() {
        if (_busy.value) return
        val repo = repository() ?: return
        viewModelScope.launch {
            _busy.value = true
            val app = getApplication<Application>()
            startNetworkTask(app.getString(R.string.network_loading_stock))
            try {
                _status.value = app.getString(R.string.status_stock_loading)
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
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failTask(e)
            } finally {
                stopNetworkTask()
                _status.value = ""
                _busy.value = false
            }
        }
    }

    /** Пакетная отправка всей открытой очереди и проверка доставки. */
    fun sync() {
        if (_busy.value) return
        val open = _snapshot.value.openEntries
        if (open.isEmpty()) {
            info(getApplication<Application>().getString(R.string.sync_empty))
            return
        }
        val repo = repository() ?: return
        viewModelScope.launch {
            _busy.value = true
            startNetworkTask(getApplication<Application>().getString(R.string.network_sending))
            try {
                syncFlow.sync(repo, open)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failTask(e)
            } finally {
                stopNetworkTask()
                _status.value = ""
                _busy.value = false
            }
        }
    }

    /** Проверка доставки без записи: какие строки реально лежат в документах. */
    fun checkDelivery() {
        if (_busy.value) return
        val open = _snapshot.value.openEntries
        if (open.isEmpty()) {
            info(getApplication<Application>().getString(R.string.sync_empty))
            return
        }
        val repo = repository() ?: return
        viewModelScope.launch {
            _busy.value = true
            startNetworkTask(getApplication<Application>().getString(R.string.network_checking))
            try {
                val message = syncFlow.checkDelivery(repo)
                info(message)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failTask(e)
            } finally {
                stopNetworkTask()
                _status.value = ""
                _busy.value = false
            }
        }
    }

    override fun markSent(sent: List<JournalEntry>) {
        val marked = JournalEditor.markSent(_snapshot.value, sent, System.currentTimeMillis()) ?: return
        save(marked.snapshot)
        for (entry in marked.newlySent) logOperation(entry, OperationEvent.SENT)
    }

    // ------------------------------------------------------------ служебное

    fun exportText(): String = OfflineExport.text(_snapshot.value.entries)

    fun exportOperationLog(): String = operationLog(getApplication<Application>()).exportText()

    fun summaryLines(): List<String> =
        renderer.summary(_snapshot.value, _lastSyncAt.value, store.lastSyncLines())

    /**
     * Пишет операцию в файловый журнал за 3 суток: время, тип П/О/С, склады, код и количество.
     * Для перемещения склады берутся из маршрута снимка, для прихода/списания — склад-источник
     * (так же, как приложение считает офлайн-остатки).
     */
    override fun logOperation(entry: JournalEntry, event: OperationEvent, quantity: Double) {
        val snapshot = _snapshot.value
        val from = when (entry.docType) {
            DocumentType.MOVE, DocumentType.LOSS -> snapshot.sourceName
            DocumentType.SUPPLY -> ""
        }
        val to = when (entry.docType) {
            DocumentType.MOVE -> snapshot.targetName
            DocumentType.SUPPLY -> snapshot.sourceName
            DocumentType.LOSS -> ""
        }
        opLog.append(
            OperationRecord(
                at = System.currentTimeMillis(),
                type = entry.docType,
                from = from,
                to = to,
                code = entry.code,
                quantity = quantity,
                event = event,
            )
        )
    }

    // ------------------------------------------------------------ SyncHost

    override val currentSettings: Settings get() = settings
    override val currentSnapshot: OfflineSnapshot get() = _snapshot.value
    override val currentDocs: Map<DocumentType, DocInfo> get() = _docs.value
    override val currentLastSyncAt: Long get() = _lastSyncAt.value

    override fun saveDocs(docs: Map<DocumentType, DocInfo>) {
        _docs.value = docs
        store.saveDocs(docs.values)
    }

    override fun setStatus(text: String) {
        _status.value = text
    }

    override fun setResult(view: ResultView) {
        _result.value = view
    }

    override fun sound(sound: Sound) {
        _sounds.trySend(sound)
    }

    override fun saveLastSync(at: Long, lines: List<String>) {
        store.saveLastSync(at, lines)
    }

    private fun repository(): DocumentRepository? {
        val current = settings
        if (!current.hasCredentials) {
            fail(getApplication<Application>().getString(R.string.error_no_credentials))
            return null
        }
        return DocumentRepository(ApiFactory.create(current.login, current.password, ::onNetworkLine))
    }

    override fun save(snapshot: OfflineSnapshot) {
        _snapshot.value = snapshot
        store.save(snapshot)
    }

    override fun stampSync() {
        _lastSyncAt.value = System.currentTimeMillis()
    }

    private fun refreshResult() {
        _result.value = renderer.idle(_snapshot.value)
    }

    override fun info(message: String) {
        _result.value = ResultView(title = message, highlight = Highlight.NONE)
    }

    override fun fail(message: String) {
        _result.value = ResultView(title = message, highlight = Highlight.ERROR)
        _sounds.trySend(Sound.ERROR)
    }

    private fun failTask(e: Exception) {
        val message = (e as? ApiException)?.message
            ?: e.message
            ?: e::class.java.simpleName
        fail(message)
    }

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
