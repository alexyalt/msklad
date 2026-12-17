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
import ru.msklad.scanner.data.JournalEntry
import ru.msklad.scanner.data.LineState
import ru.msklad.scanner.data.LossFill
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
import ru.msklad.scanner.data.StockDirectoryQuery
import ru.msklad.scanner.data.StockItem
import ru.msklad.scanner.data.StockGuard
import ru.msklad.scanner.data.StorePicker
import ru.msklad.scanner.data.StoreStock
import ru.msklad.scanner.data.SyncEngine
import ru.msklad.scanner.data.withUom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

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
class MainViewModel(app: Application) : AndroidViewModel(app) {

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

    private var lastScanCode: String? = null
    private var lastScanAt = 0L

    // Живая лента запросов и ответов сервера для блока результата. Перехватчик зовёт
    // onNetworkLine из потока OkHttp, поэтому список под замком, а отрисовка — в главном потоке.
    private val networkLog = ArrayList<String>()
    private val networkLogLock = Any()
    private var networkTask: String? = null

    private fun startNetworkTask(title: String) {
        synchronized(networkLogLock) { networkLog.clear() }
        networkTask = title
        renderNetworkProgress()
    }

    private fun stopNetworkTask() {
        networkTask = null
    }

    private fun onNetworkLine(line: String) {
        val trimmed = if (line.length <= MAX_NETWORK_LINE) line else line.take(MAX_NETWORK_LINE - 1) + "…"
        synchronized(networkLogLock) {
            networkLog.add(trimmed)
            while (networkLog.size > MAX_NETWORK_LINES) networkLog.removeAt(0)
        }
        viewModelScope.launch(Dispatchers.Main.immediate) { renderNetworkProgress() }
    }

    private fun renderNetworkProgress() {
        val title = networkTask ?: return
        val tail = synchronized(networkLogLock) {
            networkLog.takeLast(NETWORK_LOG_VISIBLE).joinToString("\n")
        }
        _result.value = ResultView(title = title, detail = tail, highlight = Highlight.NONE)
    }

    init {
        refreshResult()
        // Справочник тяжёлый: БД не должна ждать его при старте. Читаем с диска в фоне и держим в памяти.
        viewModelScope.launch(Dispatchers.IO) {
            val directory = runCatching { stockDirectoryStore.load() }.getOrNull() ?: return@launch
            if (directory.hasData) _stockDirectory.value = directory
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
    }

    /** Позиция тяжёлого справочника по тому, что введено в поле кода (штрихкод, код, артикул, название). */
    fun findStockItem(query: String): StockItem? = _stockDirectory.value.find(query)

    /**
     * Все склады, где хранится позиция. Исходный и целевой склады перемещения подставляются из документа
     * (по ссылке, а без неё — по имени из снимка), чтобы их живой остаток посчитался с учётом журнала.
     */
    fun stockStores(item: StockItem): List<StoreStock> {
        val directory = _stockDirectory.value
        val snapshot = _snapshot.value
        val move = _docs.value[DocumentType.MOVE]
        val sourceHref = StockDirectoryQuery.resolveStore(
            directory, move?.store?.href, snapshot.sourceName,
        )
        val targetHref = StockDirectoryQuery.resolveStore(
            directory, move?.target?.href, snapshot.targetName,
        )
        return StockDirectoryQuery.storesFor(
            item = item,
            directory = directory,
            snapshot = snapshot,
            sourceHref = sourceHref,
            targetHref = targetHref,
        )
    }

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
        val now = SystemClock.elapsedRealtime()
        if (code == lastScanCode && now - lastScanAt < DEDUP_MS) return false
        lastScanCode = code
        lastScanAt = now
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
        val entry = JournalEntry(
            seq = snapshot.nextSeq,
            code = if (manual && code.isNotBlank()) code else product.code.ifBlank { code },
            name = product.name,
            productHref = product.href,
            quantity = quantity,
            docType = type,
            uom = product.uom,
            state = LineState.QUEUED,
            createdAt = System.currentTimeMillis(),
        )
        val updated = snapshot.addEntry(entry)
        save(updated)
        logOperation(entry, OperationEvent.SCAN)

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
        val snapshot = _snapshot.value
        val entry = snapshot.entry(seq) ?: return
        if (entry.state == LineState.SENT) {
            fail(getApplication<Application>().getString(R.string.error_line_sent))
            return
        }
        val quantity = entry.quantity + delta
        if (quantity <= 0.0 + EPSILON) {
            remove(seq)
            return
        }
        if (delta > 0 && entry.docType != DocumentType.SUPPLY) {
            // Плюс в журнале упирается в тот же остаток источника, что и ввод: строке возвращается
            // только её собственное количество, остальное уже занято другими строками журнала.
            val limit = StockGuard.limit(snapshot, entry.productHref, entry.quantity)
            if (quantity > limit + EPSILON) {
                fail(
                    getApplication<Application>().getString(
                        R.string.error_oversell,
                        withUom(limit, entry.uom),
                        withUom(quantity, entry.uom),
                    )
                )
                return
            }
        }
        save(snapshot.replaceEntry(entry.copy(quantity = quantity, state = LineState.QUEUED, error = "")))
        logOperation(entry, OperationEvent.ADJUST, delta)
        refreshResult()
    }

    /** Удаление строки из журнала: локальный остаток сразу возвращается к базовому. */
    fun remove(seq: Long) {
        val snapshot = _snapshot.value
        val entry = snapshot.entry(seq) ?: return
        save(snapshot.withoutEntry(seq))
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
        save(snapshot.withEntries(emptyList()))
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
        val entries = LossFill.entries(snapshot, System.currentTimeMillis())
        if (entries.isEmpty()) {
            info(app.getString(R.string.fill_loss_empty))
            return
        }
        save(LossFill.apply(snapshot, entries))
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
                val move = resolveDoc(DocumentType.MOVE, repo, required = true) ?: return@launch
                _status.value = getApplication<Application>().getString(R.string.status_base_loading)
                // Неподтверждённые строки перед перезагрузкой базы проверяем: иначе серверные
                // остатки сложатся с тем, что уже доехало, и локальные цифры поедут.
                if (_snapshot.value.sentEntries.isNotEmpty()) {
                    _status.value = getApplication<Application>().getString(R.string.status_checking)
                    checkDeliveryInternal(repo, silent = true)
                }
                val base = repo.loadBase(move) { text -> _status.value = text }
                val snapshot = _snapshot.value
                val updated = snapshot.copy(
                    sourceName = base.sourceName,
                    targetName = base.targetName,
                    items = base.items,
                    savedAt = System.currentTimeMillis(),
                )
                save(updated)
                stampSync()
                val app = getApplication<Application>()
                val summary = listOf(
                    app.getString(R.string.sync_base_line, base.items.size),
                    app.getString(R.string.sync_route_line, base.sourceName, base.targetName),
                )
                store.saveLastSync(_lastSyncAt.value, summary)
                _result.value = ResultView(
                    title = app.getString(R.string.base_loaded_title),
                    detail = app.getString(R.string.base_loaded_detail, base.sourceName, base.targetName),
                    extra = app.getString(R.string.base_loaded_count, base.items.size),
                    highlight = Highlight.SUCCESS,
                )
                _sounds.trySend(Sound.SUCCESS)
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
                // Разбор тысяч строк — не для главного потока: и сеть, и склейка ответов идут в IO.
                val directory = withContext(Dispatchers.IO) {
                    repo.loadStockDirectory { text -> _status.value = text }
                }
                _stockDirectory.value = directory
                withContext(Dispatchers.IO) { stockDirectoryStore.save(directory) }
                val time = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(directory.savedAt))
                _result.value = ResultView(
                    title = app.getString(R.string.stock_loaded_title),
                    detail = app.getString(R.string.stock_loaded_detail, directory.items.size, directory.stores.size),
                    extra = time,
                    highlight = Highlight.SUCCESS,
                )
                _sounds.trySend(Sound.SUCCESS)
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
                val types = open.map { it.docType }.toSet()
                val docs = mutableMapOf<DocumentType, DocInfo>()
                for (type in types) {
                    val doc = resolveDoc(type, repo, required = false)
                    if (doc != null) docs[type] = doc
                }
                if (docs.isEmpty()) {
                    fail(getApplication<Application>().getString(R.string.error_no_documents))
                    return@launch
                }
                val engine = SyncEngine(repo)
                val metaTypes = _snapshot.value.items.associate { it.href to it.metaType }
                val outcome = engine.push(
                    entries = open,
                    docs = docs,
                    batchSize = settings.batchSize,
                    metaTypes = metaTypes,
                    onSent = { sent -> markSent(sent) },
                    // База сохраняется сразу: если процесс убьют посреди пачек, повторная
                    // отправка пойдёт от того же числа и не удвоит количество в документе.
                    onBaseline = { type, href, value -> save(_snapshot.value.withBaseline(type, href, value)) },
                    onStage = { text ->
                        _status.value = text
                    },
                )
                val message = apply(outcome, checking = false)
                if (outcome.abortedReason != null) fail(message) else info(message)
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
                val message = checkDeliveryInternal(repo, silent = false)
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

    private suspend fun checkDeliveryInternal(repo: DocumentRepository, silent: Boolean): String {
        val open = _snapshot.value.sentEntries
        if (open.isEmpty()) return getApplication<Application>().getString(R.string.check_nothing)
        val docs = mutableMapOf<DocumentType, DocInfo>()
        for (type in open.map { it.docType }.toSet()) {
            resolveDoc(type, repo, required = false)?.let { docs[type] = it }
        }
        val engine = SyncEngine(repo)
        val outcome = engine.checkDelivery(open, docs) { text -> _status.value = text }
        val message = apply(outcome, checking = true)
        if (silent) return message
        return message
    }

    private fun apply(outcome: SyncEngine.Outcome, checking: Boolean): String {
        val app = getApplication<Application>()
        var snapshot = _snapshot.value
        for (entry in outcome.confirmed) {
            snapshot = snapshot.baked(entry)
        }
        val failedSeq = outcome.failed.associateBy { it.entry.seq }
        val previous = _snapshot.value.entries.associateBy { it.seq }
        snapshot = snapshot.withEntries(
            snapshot.entries.map { entry ->
                val failure = failedSeq[entry.seq]
                when {
                    failure != null -> entry.copy(state = LineState.ERROR, error = failure.reason)
                    else -> entry
                }
            }
        )
        save(snapshot)
        stampSync()
        for (failure in outcome.failed) {
            val before = previous[failure.entry.seq]
            if (before?.state != LineState.ERROR || before.error != failure.reason) {
                logOperation(failure.entry, OperationEvent.FAIL)
            }
        }

        val lines = mutableListOf<String>()
        if (outcome.confirmed.isNotEmpty()) {
            lines.add(app.getString(R.string.sync_confirmed, outcome.confirmed.size))
        }
        if (outcome.sentBatches > 0) {
            lines.add(app.getString(R.string.sync_batches, outcome.sentBatches))
        }
        for ((type, count) in outcome.skipped) {
            lines.add(app.getString(R.string.sync_skipped_type, documentTitle(type), count))
        }
        if (outcome.failed.isNotEmpty()) {
            val first = outcome.failed.first()
            lines.add(app.getString(R.string.sync_failed, outcome.failed.size, first.reason))
        }
        outcome.abortedReason?.let { lines.add(app.getString(R.string.sync_aborted, it)) }
        if (lines.isEmpty()) lines.add(app.getString(R.string.sync_nothing_done))

        val already = snapshot.entries.count { it.state == LineState.SENT }
        if (already > 0) lines.add(app.getString(R.string.sync_unconfirmed_left, already))
        store.saveLastSync(_lastSyncAt.value, lines)
        _result.value = ResultView(
            title = lines.first(),
            detail = lines.drop(1).joinToString(" · "),
            highlight = if (outcome.failed.isEmpty() && outcome.abortedReason == null) Highlight.SUCCESS else Highlight.ERROR,
        )
        _sounds.trySend(if (outcome.failed.isEmpty() && outcome.abortedReason == null) Sound.SUCCESS else Sound.ERROR)
        if (outcome.confirmed.isNotEmpty()) _sounds.trySend(Sound.SUCCESS)
        return lines.joinToString("\n")
    }

    private fun markSent(sent: List<JournalEntry>) {
        if (sent.isEmpty()) return
        val seqs = sent.map { it.seq }.toSet()
        val snapshot = _snapshot.value
        val now = System.currentTimeMillis()
        val newlySent = snapshot.entries.filter { it.seq in seqs && it.state != LineState.SENT }
        save(
            snapshot.withEntries(
                snapshot.entries.map { entry ->
                    if (entry.seq in seqs) entry.copy(state = LineState.SENT, sentAt = now, error = "") else entry
                }
            )
        )
        for (entry in newlySent) logOperation(entry, OperationEvent.SENT)
    }

    // ------------------------------------------------------------ служебное

    fun exportText(): String = OfflineExport.text(_snapshot.value.entries)

    fun exportOperationLog(): String = operationLog(getApplication<Application>()).exportText()

    fun summaryLines(): List<String> {
        val app = getApplication<Application>()
        val snapshot = _snapshot.value
        val lines = mutableListOf<String>()
        if (snapshot.hasBase) {
            lines.add(app.getString(R.string.base_summary, snapshot.items.size, snapshot.sourceName, snapshot.targetName))
        } else {
            lines.add(app.getString(R.string.base_absent))
        }
        if (_lastSyncAt.value > 0) {
            val time = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(_lastSyncAt.value))
            lines.add(app.getString(R.string.last_sync_at, time))
        }
        lines.addAll(store.lastSyncLines())
        return lines
    }

    /**
     * Пишет операцию в файловый журнал за 3 суток: время, тип П/О/С, склады, код и количество.
     * Для перемещения склады берутся из маршрута снимка, для прихода/списания — склад-источник
     * (так же, как приложение считает офлайн-остатки).
     */
    private fun logOperation(entry: JournalEntry, event: OperationEvent, quantity: Double = entry.quantity) {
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

    private fun repository(): DocumentRepository? {
        val current = settings
        if (!current.hasCredentials) {
            fail(getApplication<Application>().getString(R.string.error_no_credentials))
            return null
        }
        return DocumentRepository(ApiFactory.create(current.login, current.password, ::onNetworkLine))
    }

    private suspend fun resolveDoc(type: DocumentType, repo: DocumentRepository, required: Boolean): DocInfo? {
        _docs.value[type]?.let { return it }
        val number = settings.documentNumber(type)
        if (number.isBlank()) {
            if (required) {
                fail(getApplication<Application>().getString(R.string.error_document_missing, documentTitle(type)))
            }
            return null
        }
        val doc = repo.findDocument(type, number)
        val docs = _docs.value + (type to doc)
        _docs.value = docs
        store.saveDocs(docs.values)
        return doc
    }

    private fun save(snapshot: OfflineSnapshot) {
        _snapshot.value = snapshot
        store.save(snapshot)
    }

    private fun stampSync() {
        _lastSyncAt.value = System.currentTimeMillis()
    }

    private fun refreshResult() {
        val snapshot = _snapshot.value
        val app = getApplication<Application>()
        _result.value = when {
            !snapshot.hasBase -> ResultView(
                title = app.getString(R.string.result_no_base),
                detail = app.getString(R.string.result_no_base_detail),
                highlight = Highlight.NONE,
            )
            else -> ResultView(
                title = app.getString(R.string.result_idle),
                detail = app.getString(R.string.result_idle_detail, snapshot.items.size),
                highlight = Highlight.NONE,
            )
        }
    }

    private fun documentTitle(type: DocumentType): String =
        getApplication<Application>().getString(
            when (type) {
                DocumentType.MOVE -> R.string.doc_move
                DocumentType.SUPPLY -> R.string.doc_supply
                DocumentType.LOSS -> R.string.doc_loss
            }
        )

    private fun info(message: String) {
        _result.value = ResultView(title = message, highlight = Highlight.NONE)
    }

    private fun fail(message: String) {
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

        private const val DEDUP_MS = 1200L
        private const val EPSILON = 1e-9
        private const val MAX_NETWORK_LINE = 80
        private const val MAX_NETWORK_LINES = 12
        private const val NETWORK_LOG_VISIBLE = 5
    }
}
