package ru.msklad.scanner.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import ru.msklad.scanner.R
import ru.msklad.scanner.api.ApiFactory
import ru.msklad.scanner.ui.HybridService

/**
 * Рантайм гибридного режима (1.8.0).
 *
 * Гибрид = офлайн + фоновый цикл: сканирование идёт мгновенно по локальному снапшоту, а выгрузка очереди
 * и сверка остатков — в фоне, порциями. Живёт в процессе приложения и переживает пересоздание активити;
 * режим при этом хранится в настройках и восстанавливается при старте.
 *
 * Три правила, ради которых всё это устроено именно так:
 * 1. **Один владелец очереди.** Любое изменение [OfflineSnapshot] идёт через [lock]: чтение из
 *    [OfflineStore], правка, синхронная запись — всё под одним мьютексом. Иначе скан из UI и фоновый
 *    цикл затрут друг друга.
 * 2. **Сверка только на текущий момент.** Отчёт `report/stock/all`/`bystore` запрашивается без `moment`.
 *    Дата документа в сверке не участвует: наша выгрузка всегда позже неё, и любая отсканированная
 *    позиция выглядела бы расхождением — именно на этом спотыкалась Windows-версия 1.4.0.
 * 3. **Свои движения вычитаются.** Отчёт может ещё не видеть нашу строку; [ownMovements] и метки
 *    [Delivery] в очереди дают [slackOf] допустимые значения, поэтому «своя» операция не поднимает
 *    предупреждение (см. [diffStock]).
 *
 * Состояние и предупреждения — только в памяти. После перезапуска процесса остаётся сводка последней
 * синхронизации в [OfflineStore], как и до 1.8.0.
 */
object HybridRuntime {

    private val _state = MutableStateFlow(HybridState())
    val state: StateFlow<HybridState> = _state.asStateFlow()

    private val _alerts = MutableStateFlow<List<HybridAlert>>(emptyList())

    /** Предупреждения, новые сверху не переставляем: порядок — порядок появления. */
    val alerts: StateFlow<List<HybridAlert>> = _alerts.asStateFlow()

    /**
     * Мьютекс снапшота. Публичный: офлайн-путь [ui.MainViewModel] берёт его же, когда включён гибрид,
     * чтобы очередь оставалась с одним владельцем.
     */
    val lock = Mutex()

    /** Цикл не накладывается сам на себя, даже если его дёрнули из службы и из догоняющего воркера. */
    private val cycleLock = Mutex()

    private val tick = Channel<Unit>(Channel.CONFLATED)

    private var appContext: Context? = null
    private var scope: CoroutineScope? = null
    private var loop: Job? = null
    private var repository: DocumentRepository? = null
    private var repositoryKey = ""

    private var scheduler = HybridScheduler()

    /** Наши движения по товару: `confirmed` — сервер принял строку, `at` — когда это случилось. */
    private val ownMovements = LinkedHashMap<String, MutableList<OwnMove>>()

    /** Когда последний раз предупреждали по товару: одно и то же расхождение не повторяем 10 минут. */
    private val lastDriftAt = HashMap<String, Long>()

    private var calibrating = true
    private var alertSeq = 1L

    // ------------------------------------------------------------------------------------ жизненный цикл

    fun init(context: Context) {
        if (appContext == null) appContext = context.applicationContext
    }

    private fun requireContext(): Context = appContext
        ?: error("HybridRuntime.init(context) не вызван")

    private fun store(): OfflineStore = OfflineStore(requireContext())

    /** Действующий режим из настроек: нужен службе и экрану при старте приложения. */
    fun savedMode(context: Context): Mode = SettingsStore(context).load().mode

    /**
     * Включение гибрида. Вызывать только после успешной загрузки остатков: без снапшота гибрид
     * бессмысленен, поэтому режим меняет вызывающий код и только по успеху.
     */
    fun enable(context: Context) {
        init(context)
        val settings = SettingsStore(context)
        settings.setMode(Mode.HYBRID)
        calibrationReset()
        startLoop()
        refreshState()
        // Служба и догоняющий тик поднимаются здесь, а не в экране: цикл должен жить и без активити.
        HybridService.start(requireContext())
        HybridCatchUp.schedule(requireContext())
    }

    /** Общий сброс состояния при входе в гибрид: калибровка, предупреждения, курсор сверки. */
    private fun calibrationReset() {
        calibrating = true
        lastDriftAt.clear()
        ownMovements.clear()
        scheduler = HybridScheduler()
    }

    /**
     * Восстановление сохранённого режима при старте приложения: снапшот уже лежит в [OfflineStore],
     * сеть не нужна. Первый цикл после этого — калибровка.
     */
    fun restore(context: Context) {
        init(context)
        if (SettingsStore(context).load().mode != Mode.HYBRID) return
        if (loop?.isActive == true) {
            refreshState(mode = Mode.HYBRID)
            return
        }
        calibrationReset()
        startLoop()
        refreshState()
        HybridService.start(context)
        HybridCatchUp.schedule(context)
    }

    /** Выход из гибрида: цикл останавливается, служба гасится, очередь остаётся в снапшоте. */
    fun stop(context: Context) {
        suspendLoop()
        _alerts.value = emptyList()
        lastDriftAt.clear()
        ownMovements.clear()
        repository = null
        repositoryKey = ""
        HybridService.stop(context)
        HybridCatchUp.cancel(context)
        refreshState()
    }

    /** Режим выставлен снаружи (селектор или настройки): гибрид стартует/гасится соответственно. */
    fun applyMode(context: Context, mode: Mode) {
        init(context)
        SettingsStore(context).setMode(mode)
        if (mode == Mode.HYBRID) {
            if (loop?.isActive != true) {
                calibrationReset()
                startLoop()
            }
            HybridService.start(context)
            HybridCatchUp.schedule(context)
        } else {
            stop(context)
        }
        refreshState(mode = mode)
    }

    private fun startLoop() {
        if (loop?.isActive == true) {
            refreshState(mode = Mode.HYBRID)
            return
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        this.scope = scope
        loop = scope.launch {
            while (true) {
                val pause = pauseMs()
                if (pause > 0) {
                    withTimeoutOrNull(pause) { tick.receive() }
                    continue
                }
                cycle()
                // Ждём либо сигнал о новом скане, либо очередной интервал.
                withTimeoutOrNull(HybridTuning.INTERVAL_MS) { tick.receive() }
            }
        }
        refreshState(mode = Mode.HYBRID)
    }

    private fun suspendLoop() {
        loop?.cancel()
        loop = null
        scope?.cancel()
        scope = null
    }

    /** Сколько ждать до следующего цикла: backoff сервера или пауза после серии сканов. */
    private fun pauseMs(): Long {
        val now = System.currentTimeMillis()
        if (scheduler.backoffActive(now)) return HybridTuning.INTERVAL_MS
        if (!scheduler.quiet(now)) return HybridTuning.DEBOUNCE_MS
        return 0L
    }

    /**
     * Скан добавлен в очередь. Дёргается после успешного добавления строки при включённом гибриде;
     * серия сканов склеивается в одну порцию выгрузки ([HybridTuning.DEBOUNCE_MS]).
     */
    suspend fun notifyScan() {
        if (_state.value.mode != Mode.HYBRID) return
        scheduler.onScan(System.currentTimeMillis())
        tick.trySend(Unit)
        refreshState()
    }

    /** Внеочередной цикл: приложение вернулось на экран, а с последнего цикла прошло больше интервала. */
    suspend fun kick(now: Long = System.currentTimeMillis()) {
        if (_state.value.mode != Mode.HYBRID) return
        if (now - _state.value.at < HybridTuning.INTERVAL_MS) return
        if (!scheduler.quiet(now)) return
        cycle()
    }

    /** Скрыть все предупреждения (крестик в карточке и в шторке). */
    fun clearAlerts() {
        _alerts.value = emptyList()
    }

    // ------------------------------------------------------------------------------------ снапшот

    /**
     * Единственная точка правки очереди в гибриде: чтение, правка и синхронная запись под [lock].
     * Вызывающий код отдаёт чистую функцию, рантайм сам сохраняет результат и обновляет счётчики.
     */
    suspend fun updateSnapshot(block: (OfflineSnapshot) -> OfflineSnapshot): OfflineSnapshot =
        lock.withLock {
            val store = store()
            val updated = block(store.load())
            store.save(updated)
            _state.update { it.copy(pending = updated.pending.size) }
            updated
        }

    /** Текущий снапшот без правки (для экрана и проверок). */
    suspend fun snapshot(): OfflineSnapshot = lock.withLock { store().load() }

    private fun refreshState(mode: Mode? = null) {
        val snapshot = runCatching { store().load() }.getOrNull()
        _state.update {
            it.copy(
                mode = mode ?: it.mode,
                pending = snapshot?.pending?.size ?: it.pending,
            )
        }
    }

    // ------------------------------------------------------------------------------------ цикл

    /**
     * Один цикл = одна порция выгрузки (≤ [HybridTuning.CHUNK] строк) + одна порция сверки
     * (≤ [HybridTuning.REFRESH_LIMIT] товаров). Пока цикл идёт, второй не начинается.
     */
    private suspend fun cycle() {
        if (!cycleLock.tryLock()) return
        val now = System.currentTimeMillis()
        if (scheduler.backoffActive(now)) {
            cycleLock.unlock()
            return
        }
        _state.update { it.copy(busy = true, error = "") }
        var problem: String? = null
        try {
            pushChunk()
            refreshChunk()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            problem = e.message ?: e::class.java.simpleName
        } finally {
            _state.update {
                it.copy(
                    busy = false,
                    at = System.currentTimeMillis(),
                    error = problem.orEmpty(),
                )
            }
            cycleLock.unlock()
        }
    }

    // ------------------------------------------------------------------------------------ выгрузка

    /**
     * Одна порция выгрузки. Метка [Delivery] ставится **до** отправки и сразу сохраняется: если процесс
     * умрёт посреди запроса, после перезапуска строка останется с неизвестным исходом, и сверка не
     * примет её последствия за чужую правку.
     */
    private suspend fun pushChunk() {
        val picked = lock.withLock {
            val store = store()
            val snapshot = store.load()
            val lines = snapshot.sendable
            if (lines.isEmpty()) return@withLock emptyList()
            val portion = lines.take(scheduler.chunkOf(lines.size))
            var marked = snapshot
            for (line in portion) {
                marked = marked.withDelivery(line, deliveryFor(snapshot, line))
            }
            store.save(marked)
            _state.update { it.copy(pending = marked.pending.size) }
            portion
        }
        if (picked.isEmpty()) return

        val docs = store().docs()
        val sent = mutableListOf<PendingLine>()
        val refused = mutableListOf<FailedLine>()
        val unknown = mutableListOf<PendingLine>()
        var aborted: Exception? = null
        try {
            val outcome = repository().pushPending(
                docs = docs,
                pending = picked,
                stockOf = { line -> stockFor(line) },
                onSent = { line -> sent.add(line) },
                onRetained = { line, reason -> refused.add(FailedLine(line, reason)) },
                onUnconfirmed = { line, _ -> unknown.add(line) },
            )
            refused.addAll(outcome.failed)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            aborted = e
        }

        // Итог фиксируем всегда, даже при отмене корутины: очередь не должна разъехаться с реальностью.
        withContext(NonCancellable) {
            lock.withLock {
                val store = store()
                var snapshot = store.load()
                sent.forEach { line ->
                    snapshot = snapshot.baked(line)
                    recordOwn(line, confirmed = true)
                }
                refused.forEach { failed ->
                    // Сервер строку точно не принял — метка снимается, повтор безопасен.
                    snapshot = snapshot.withDelivery(failed.line, null)
                }
                store.save(snapshot)
                _state.update {
                    it.copy(
                        pending = snapshot.pending.size,
                        pushed = it.pushed + sent.size,
                        at = System.currentTimeMillis(),
                    )
                }
            }
            if (sent.isNotEmpty()) scheduler.onSuccess()
            if (aborted != null) {
                scheduler.onServerRejects(System.currentTimeMillis())
                raiseAborted(aborted, unknown)
            } else if (refused.isNotEmpty()) {
                scheduler.onServerRejects(System.currentTimeMillis())
                raiseRefused(refused)
            }
        }
    }

    /** Метка исхода доставки строки: остаток стороны документа и каким он должен был стать. */
    private fun deliveryFor(snapshot: OfflineSnapshot, line: PendingLine): Delivery {
        val before = snapshot.availableExcluding(line)
        val expect = when (line.type) {
            DocumentType.SUPPLY -> before + line.quantity
            DocumentType.MOVE, DocumentType.LOSS -> before - line.quantity
        }
        return Delivery(before = before, expect = expect)
    }

    /**
     * Остаток для предварительной проверки перед отправкой: из локальной базы, если снапшоту меньше
     * [HybridTuning.STOCK_TRUST_MS], иначе — с сервера.
     */
    private suspend fun stockFor(line: PendingLine): Double? {
        val snapshot = lock.withLock { store().load() }
        val item = snapshot.items.firstOrNull { it.href == line.productHref } ?: return null
        if (line.type == DocumentType.SUPPLY) return null
        val fresh = System.currentTimeMillis() - snapshot.savedAt <= HybridTuning.STOCK_TRUST_MS
        if (fresh) return snapshot.availableExcluding(line)
        val sourceHref = snapshot.sourceHref
        val targetHref = snapshot.targetHref
        if (sourceHref.isNullOrBlank() || targetHref.isNullOrBlank()) return snapshot.availableExcluding(line)
        val remote = runCatching { repository().stockPair(item.href, sourceHref, targetHref) }.getOrNull()
            ?: return snapshot.availableExcluding(line)
        return remote.source
    }

    // ------------------------------------------------------------------------------------ сверка

    /**
     * Одна порция сверки остатков. Товары под наблюдением — очередь и последние
     * [HybridTuning.WATCH_JOURNAL] записей журнала; за цикл берём не больше
     * [HybridTuning.REFRESH_LIMIT], курсором по кругу.
     */
    private suspend fun refreshChunk() {
        val snapshot = lock.withLock { store().load() }
        val sourceHref = snapshot.sourceHref
        val targetHref = snapshot.targetHref
        if (!snapshot.hasData || sourceHref.isNullOrBlank() || targetHref.isNullOrBlank()) return

        val candidates = watchList(snapshot)
        val picked = scheduler.pickForRefresh(candidates)
        if (picked.isEmpty()) {
            calibrating = false
            return
        }
        var refreshed = 0
        var changes = 0
        var failed = 0
        var lastError = ""
        for (href in picked) {
            val item = snapshot.items.firstOrNull { it.href == href } ?: continue
            val fresh = try {
                repository().stockPair(href, sourceHref, targetHref)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Один недоступный товар не должен срывать всю порцию сверки.
                failed++
                lastError = e.message ?: e::class.java.simpleName
                continue
            }
            val base = StockPair(item.sourceQty, item.targetQty)
            val moves = movesOf(href)
            val lines = diffStock(
                href = href,
                name = item.name,
                code = item.code,
                base = base,
                fresh = fresh,
                moves = moves,
                now = System.currentTimeMillis(),
                sourceStoreName = snapshot.sourceName,
                targetStoreName = snapshot.targetName,
                calibrating = calibrating,
            )
            // База подтягивается к серверу всегда: пользователь должен видеть правду.
            updateSnapshot { it.withStock(href, fresh) }
            refreshed++
            if (lines.isNotEmpty()) {
                changes += lines.size
                raiseDrift(lines)
            }
        }
        if (refreshed == 0 && failed > 0) {
            raiseRefreshFailed(lastError)
            throw IllegalStateException(lastError)
        }
        // Калибровка — только первый цикл: снапшот мог быть снят раньше, и разница была бы не чужой правкой.
        calibrating = false
        _state.update {
            it.copy(
                refreshed = it.refreshed + refreshed,
                changes = it.changes + changes,
                at = System.currentTimeMillis(),
            )
        }
    }

    /** Товары под наблюдением: очередь + последние записи журнала сканов. */
    private fun watchList(snapshot: OfflineSnapshot): List<String> {
        val hrefs = LinkedHashSet<String>()
        snapshot.sendable.forEach { hrefs.add(it.productHref) }
        val journal = runCatching { ScanJournal(requireContext()).load() }.getOrDefault(emptyList())
        journal.asSequence()
            .map { it.productHref }
            .filter { it.isNotBlank() }
            .take(HybridTuning.WATCH_JOURNAL)
            .forEach { hrefs.add(it) }
        // Сверяем только то, для чего есть база: остальное не с чем сравнивать.
        return hrefs.filter { href -> snapshot.items.any { it.href == href } }
    }

    /**
     * Наши движения по товару для сверки: подтверждённые — из памяти (в пределах окна
     * [HybridTuning.OWN_GRACE_MS]), строки с неизвестным исходом — из очереди по метке [Delivery].
     */
    private fun movesOf(href: String): List<OwnMove> {
        val result = mutableListOf<OwnMove>()
        ownMovements[href]?.let { result.addAll(it) }
        val snapshot = runCatching { store().load() }.getOrNull() ?: return result
        snapshot.pending
            .filter { it.productHref == href && it.delivery != null }
            .forEach { line ->
                result.add(
                    OwnMove(
                        productHref = line.productHref,
                        type = line.type,
                        quantity = line.quantity,
                        at = 0L,
                        confirmed = false,
                    )
                )
            }
        return result
    }

    private fun recordOwn(line: PendingLine, confirmed: Boolean) {
        val now = System.currentTimeMillis()
        val moves = ownMovements.getOrPut(line.productHref) { mutableListOf() }
        moves.add(
            OwnMove(
                productHref = line.productHref,
                type = line.type,
                quantity = line.quantity,
                at = now,
                confirmed = confirmed,
            )
        )
        // Окно допуска — 3 минуты; храним с запасом, остальное чистим, чтобы не росло бесконечно.
        moves.removeAll { now - it.at > HybridTuning.OWN_GRACE_MS * 4 }
        if (ownMovements.size > OWN_MAX_PRODUCTS) {
            ownMovements.keys.firstOrNull()?.let { ownMovements.remove(it) }
        }
    }

    // ------------------------------------------------------------------------------------ предупреждения

    /**
     * Классификация расхождений (§4.5): «минус» — предупреждение со звуком, «плюс» — информация
     * без звука. Одинаковое расхождение по товару повторно не поднимаем 10 минут.
     */
    private fun raiseDrift(changes: List<DiffLine>) {
        val now = System.currentTimeMillis()
        for (group in groupDrift(changes)) {
            val fresh = group.lines.filter { line ->
                lastDriftAt[line.productHref]?.let { now - it < DRIFT_REPEAT_MS } != true
            }
            if (fresh.isEmpty()) continue
            fresh.forEach { lastDriftAt[it.productHref] = now }
            val limit = if (group.level == AlertLevel.WARN) DRIFT_LINES_WARN else DRIFT_LINES_INFO
            val context = requireContext()
            val title = context.getString(
                if (group.level == AlertLevel.WARN) R.string.hybrid_drift_title
                else R.string.hybrid_grown_title,
                fresh.size,
            )
            val rows = fresh.take(limit).map { line ->
                context.getString(
                    R.string.hybrid_drift_line,
                    line.name,
                    line.code,
                    line.storeName,
                    formatQuantity(line.before),
                    formatQuantity(line.fresh),
                    signText(line.delta),
                )
            }
            val lines = if (fresh.size > limit) rows + context.getString(R.string.hybrid_more, fresh.size - limit) else rows
            pushAlert(HybridAlert(0L, now, group.level, AlertKind.DRIFT, title, lines, group.sound))
        }
        // Чистим отметки, чтобы карта не росла вместе с номенклатурой.
        lastDriftAt.entries.removeAll { now - it.value > DRIFT_REPEAT_MS }
    }

    private fun raiseRefused(failed: List<FailedLine>) {
        val context = requireContext()
        val reason = failed.firstOrNull()?.reason.orEmpty()
        val title = context.getString(R.string.hybrid_push_failed, failed.size, reason)
        val lines = failed.take(PUSH_REASON_LINES).map { "${it.line.type.journalLetter} ${it.line.code}: ${it.reason}" }
        val pending = _state.value.pending
        pushAlert(
            HybridAlert(
                id = 0L,
                at = System.currentTimeMillis(),
                level = AlertLevel.ERROR,
                kind = AlertKind.PUSH,
                title = title,
                lines = lines + context.getString(R.string.pending_count, pending),
                sound = true,
            )
        )
    }

    private fun raiseAborted(cause: Throwable, unknown: List<PendingLine>) {
        val context = requireContext()
        val reason = cause.message ?: cause::class.java.simpleName
        val lines = mutableListOf<String>()
        if (unknown.isNotEmpty()) {
            lines.add(context.getString(R.string.pending_count, _state.value.pending))
        }
        lines.add(context.getString(R.string.hybrid_aborted_line))
        pushAlert(
            HybridAlert(
                id = 0L,
                at = System.currentTimeMillis(),
                level = AlertLevel.ERROR,
                kind = AlertKind.SYNC,
                title = context.getString(R.string.hybrid_aborted_title, reason),
                lines = lines,
                sound = true,
            )
        )
    }

    private fun raiseRefreshFailed(reason: String) {
        val context = requireContext()
        pushAlert(
            HybridAlert(
                id = 0L,
                at = System.currentTimeMillis(),
                level = AlertLevel.WARN,
                kind = AlertKind.SYNC,
                title = context.getString(R.string.hybrid_refresh_failed, reason),
                lines = emptyList(),
                sound = true,
            )
        )
    }

    private fun pushAlert(alert: HybridAlert) {
        val withId = alert.copy(id = alertSeq++)
        _alerts.update { (it + withId).takeLast(HybridTuning.MAX_ALERTS) }
    }

    // ------------------------------------------------------------------------------------ сеть

    /** Репозиторий строится из настроек: служба работает без активити и своего репозитория не имеет. */
    private fun repository(): DocumentRepository {
        val settings = SettingsStore(requireContext()).load()
        val key = "${settings.login}\u0000${settings.password}"
        val cached = repository
        if (cached != null && repositoryKey == key) return cached
        val created = DocumentRepository(ApiFactory.create(settings.login, settings.password))
        repository = created
        repositoryKey = key
        return created
    }

    private const val OWN_MAX_PRODUCTS = 200

    /** Сколько строк показываем в предупреждении о расхождении: больше не влезает в карточку. */
    private const val DRIFT_LINES_WARN = 5
    private const val DRIFT_LINES_INFO = 3

    /** Сколько причин отказа показываем в ERROR-предупреждении. */
    private const val PUSH_REASON_LINES = 3

    /** Одинаковое расхождение по одному товару не поднимаем чаще, чем раз в 10 минут. */
    private const val DRIFT_REPEAT_MS = 600_000L
}
