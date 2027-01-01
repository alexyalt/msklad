package ru.msklad.scanner.ui

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.msklad.scanner.R
import ru.msklad.scanner.data.DocInfo
import ru.msklad.scanner.data.DocumentRepository
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.JournalEntry
import ru.msklad.scanner.data.LineState
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.OperationEvent
import ru.msklad.scanner.data.Settings
import ru.msklad.scanner.data.StockDirectory
import ru.msklad.scanner.data.SyncEngine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Состояние главного экрана, которое нужно [SyncFlow] для сетевых сценариев.
 * В приложении это [MainViewModel]; в тестах можно подставить свою реализацию.
 */
interface SyncHost {
    val currentSettings: Settings
    val currentSnapshot: OfflineSnapshot
    val currentDocs: Map<DocumentType, DocInfo>
    val currentLastSyncAt: Long

    fun save(snapshot: OfflineSnapshot)
    fun saveDocs(docs: Map<DocumentType, DocInfo>)
    fun setStatus(text: String)
    fun setResult(view: ResultView)
    fun sound(sound: Sound)
    fun saveLastSync(at: Long, lines: List<String>)
    fun stampSync()
    fun logOperation(entry: JournalEntry, event: OperationEvent, quantity: Double = entry.quantity)
    fun markSent(sent: List<JournalEntry>)
    fun info(message: String)
    fun fail(message: String)
}

/** Итог загрузки справочника складов: [Discarded] — переключатель успели выключить во время загрузки. */
sealed class DirectoryLoad {
    object Discarded : DirectoryLoad()
    data class Loaded(val directory: StockDirectory) : DirectoryLoad()
}

/**
 * Сетевые сценарии главного экрана: загрузка базы, справочника складов, отправка и проверка
 * доставки. Вынесено из MainViewModel (1.13.0); запуск корутин, busy и остановка сетевой ленты
 * остались во ViewModel. Порядок шагов, тексты и результаты не менялись.
 */
class SyncFlow(
    private val host: SyncHost,
    private val text: UiText,
    private val renderer: ResultRenderer,
) {

    suspend fun loadBase(repo: DocumentRepository) {
        val move = resolveDoc(DocumentType.MOVE, repo, required = true) ?: return
        host.setStatus(text.get(R.string.status_base_loading))
        // Неподтверждённые строки перед перезагрузкой базы проверяем: иначе серверные
        // остатки сложатся с тем, что уже доехало, и локальные цифры поедут.
        if (host.currentSnapshot.sentEntries.isNotEmpty()) {
            host.setStatus(text.get(R.string.status_checking))
            checkDeliveryInternal(repo)
        }
        val base = repo.loadBase(move) { line -> host.setStatus(line) }
        val snapshot = host.currentSnapshot
        val updated = snapshot.copy(
            sourceName = base.sourceName,
            targetName = base.targetName,
            items = base.items,
            slots = base.slots,
            savedAt = System.currentTimeMillis(),
        )
        host.save(updated)
        host.stampSync()
        val summary = listOf(
            text.get(R.string.sync_base_line, base.items.size),
            text.get(R.string.sync_route_line, base.sourceName, base.targetName),
        )
        host.saveLastSync(host.currentLastSyncAt, summary)
        host.setResult(
            ResultView(
                title = text.get(R.string.base_loaded_title),
                detail = text.get(R.string.base_loaded_detail, base.sourceName, base.targetName),
                extra = listOfNotNull(
                    text.get(R.string.base_loaded_count, base.items.size),
                    base.moment?.let { text.get(R.string.base_loaded_moment, it) },
                ).joinToString("\n"),
                highlight = Highlight.SUCCESS,
            )
        )
        host.sound(Sound.SUCCESS)
    }

    suspend fun loadStockDirectory(repo: DocumentRepository): DirectoryLoad {
        // Разбор тысяч строк — не для главного потока: и сеть, и склейка ответов идут в IO.
        val directory = withContext(Dispatchers.IO) {
            repo.loadStockDirectory { line -> host.setStatus(line) }
        }
        if (!host.currentSettings.stockSearchEnabled) return DirectoryLoad.Discarded
        val time = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(directory.savedAt))
        host.setResult(
            ResultView(
                title = text.get(R.string.stock_loaded_title),
                detail = text.get(R.string.stock_loaded_detail, directory.items.size, directory.stores.size),
                extra = time,
                highlight = Highlight.SUCCESS,
            )
        )
        host.sound(Sound.SUCCESS)
        return DirectoryLoad.Loaded(directory)
    }

    suspend fun sync(repo: DocumentRepository, open: List<JournalEntry>) {
        val types = open.map { it.docType }.toSet()
        val docs = mutableMapOf<DocumentType, DocInfo>()
        for (type in types) {
            val doc = resolveDoc(type, repo, required = false)
            if (doc != null) docs[type] = doc
        }
        if (docs.isEmpty()) {
            host.fail(text.get(R.string.error_no_documents))
            return
        }
        val engine = SyncEngine(repo)
        val metaTypes = host.currentSnapshot.items.associate { it.href to it.metaType }
        val outcome = engine.push(
            entries = open,
            docs = docs,
            batchSize = host.currentSettings.batchSize,
            metaTypes = metaTypes,
            onSent = { sent -> host.markSent(sent) },
            // База сохраняется сразу: если процесс убьют посреди пачек, повторная
            // отправка пойдёт от того же числа и не удвоит количество в документе.
            onBaseline = { type, href, value -> host.save(host.currentSnapshot.withBaseline(type, href, value)) },
            onStage = { line -> host.setStatus(line) },
        )
        val message = apply(outcome)
        if (outcome.abortedReason != null) host.fail(message) else host.info(message)
    }

    suspend fun checkDelivery(repo: DocumentRepository): String = checkDeliveryInternal(repo)

    private suspend fun checkDeliveryInternal(repo: DocumentRepository): String {
        val open = host.currentSnapshot.sentEntries
        if (open.isEmpty()) return text.get(R.string.check_nothing)
        val docs = mutableMapOf<DocumentType, DocInfo>()
        for (type in open.map { it.docType }.toSet()) {
            resolveDoc(type, repo, required = false)?.let { docs[type] = it }
        }
        val engine = SyncEngine(repo)
        val outcome = engine.checkDelivery(open, docs) { line -> host.setStatus(line) }
        return apply(outcome)
    }

    private fun apply(outcome: SyncEngine.Outcome): String {
        var snapshot = host.currentSnapshot
        for (entry in outcome.confirmed) {
            snapshot = snapshot.baked(entry)
        }
        val failedSeq = outcome.failed.associateBy { it.entry.seq }
        val previous = host.currentSnapshot.entries.associateBy { it.seq }
        snapshot = snapshot.withEntries(
            snapshot.entries.map { entry ->
                val failure = failedSeq[entry.seq]
                when {
                    failure != null -> entry.copy(state = LineState.ERROR, error = failure.reason)
                    else -> entry
                }
            }
        )
        host.save(snapshot)
        host.stampSync()
        for (failure in outcome.failed) {
            val before = previous[failure.entry.seq]
            if (before?.state != LineState.ERROR || before.error != failure.reason) {
                host.logOperation(failure.entry, OperationEvent.FAIL)
            }
        }

        val already = snapshot.entries.count { it.state == LineState.SENT }
        val view = renderer.outcome(outcome, already)
        host.saveLastSync(host.currentLastSyncAt, view.lines)
        host.setResult(view.result)
        host.sound(if (view.success) Sound.SUCCESS else Sound.ERROR)
        if (outcome.confirmed.isNotEmpty()) host.sound(Sound.SUCCESS)
        return view.lines.joinToString("\n")
    }

    private suspend fun resolveDoc(type: DocumentType, repo: DocumentRepository, required: Boolean): DocInfo? {
        host.currentDocs[type]?.let { return it }
        val number = host.currentSettings.documentNumber(type)
        if (number.isBlank()) {
            if (required) {
                host.fail(text.get(R.string.error_document_missing, renderer.documentTitle(type)))
            }
            return null
        }
        val doc = repo.findDocument(type, number)
        host.saveDocs(host.currentDocs + (type to doc))
        return doc
    }
}
