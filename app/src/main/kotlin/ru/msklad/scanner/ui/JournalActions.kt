package ru.msklad.scanner.ui

import android.os.SystemClock
import ru.msklad.scanner.R
import ru.msklad.scanner.data.CodeInput
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.JournalEditor
import ru.msklad.scanner.data.JournalEntry
import ru.msklad.scanner.data.OfflineItem
import ru.msklad.scanner.data.OperationEvent
import ru.msklad.scanner.data.ScanDedup
import ru.msklad.scanner.data.StockGuard
import ru.msklad.scanner.data.withUom

/**
 * Состояние главного экрана, которое нужно сценариям ввода кодов и правки журнала
 * (вынесено из MainViewModel в 1.13.0). В приложении это [MainViewModel], в тестах — подстановка.
 */
interface JournalHost : SyncHost {
    val currentDocType: DocumentType

    /** Ячейка, выбранная в фильтре списка склада-источника для следующей строки списания/оприходования; пусто — нет. */
    val preferredSlotId: String

    /** Ячейка из фильтра израсходована (строка добавлена) — следующая берёт ячейку по умолчанию. */
    fun clearPreferredSlot()
    fun clearInput()
}

/**
 * Ввод кодов (сканер и ручной ввод) и правка журнала главного экрана: добавление строки,
 * «+/−», удаление, очистка, заполнение списания и отметка отправленных. Тексты и правила —
 * прежние; вынесено из MainViewModel (1.13.0), состояние осталось в нём же.
 */
class JournalActions(
    private val host: JournalHost,
    private val text: UiText,
    private val renderer: ResultRenderer,
    private val elapsed: () -> Long = { SystemClock.elapsedRealtime() },
) {

    private val dedup = ScanDedup()

    /** Простой экран: что показать, когда ничего не происходит. */
    fun refreshIdle() {
        host.setResult(renderer.idle(host.currentSnapshot))
    }

    /**
     * Код со сканера. Возвращает true, если код принят и его стоит показать в поле ввода.
     *
     * Дубли одного и того же штрихкода в пределах [ScanDedup.DEDUP_MS] гасятся: камера видит один
     * и тот же товар десятки раз в секунду и без этого добавляла бы десятки лишних сканов.
     */
    fun onScanned(raw: String): Boolean {
        val code = CodeInput.clean(raw)
        if (code.isEmpty()) return false
        if (!CodeInput.allowedForScanner(code, host.currentSettings.internalBarcodesOnly)) return false
        if (!dedup.accept(code, elapsed())) return false
        return add(product = find(code, allowName = false), code = code, quantity = 1.0, manual = false)
    }

    /** Ручной ввод: код, название или артикул плюс количество. */
    fun submit(raw: String, quantityRaw: String) {
        val code = CodeInput.clean(raw)
        if (code.isEmpty()) {
            host.fail(text.get(R.string.error_code_empty))
            return
        }
        val quantity = CodeInput.parseQuantity(quantityRaw)
        if (quantity == null) {
            host.fail(text.get(R.string.error_quantity))
            return
        }
        add(product = find(code, allowName = true), code = code, quantity = quantity, manual = true)
    }

    private fun find(code: String, allowName: Boolean): OfflineItem? =
        host.currentSnapshot.find(code, allowName)

    private fun add(product: OfflineItem?, code: String, quantity: Double, manual: Boolean): Boolean {
        if (product == null) {
            host.fail(text.get(R.string.error_not_found, code))
            return false
        }
        val type = host.currentDocType
        val snapshot = host.currentSnapshot
        // Со склада-источника нельзя увести больше, чем там есть. Проверка локальная и до журнала:
        // иначе десяток сканов по штуке при остатке пять уезжает в МойСклад и падает отказом по строке.
        if (type != DocumentType.SUPPLY && StockGuard.exceeds(snapshot, product.href, quantity)) {
            host.fail(
                text.get(
                    R.string.error_oversell,
                    withUom(StockGuard.available(snapshot, product.href), product.uom),
                    withUom(quantity, product.uom),
                )
            )
            return false
        }
        val added = JournalEditor.add(
            snapshot, product, code, quantity, manual, type, System.currentTimeMillis(), host.preferredSlotId,
        )
        host.clearPreferredSlot()
        val updated = added.snapshot
        host.save(updated)
        host.logOperation(added.entry, OperationEvent.SCAN)

        val shownCode = product.code.ifBlank { code }
        val detail = when (type) {
            DocumentType.MOVE -> text.get(
                R.string.added_detail_move,
                shownCode,
                withUom(updated.liveSourceQty(product.href), product.uom),
                withUom(quantity, product.uom),
                withUom(updated.liveTargetQty(product.href), product.uom),
            )
            DocumentType.SUPPLY -> text.get(
                R.string.added_detail_supply,
                shownCode,
                withUom(quantity, product.uom),
                withUom(updated.liveSourceQty(product.href), product.uom),
            )
            DocumentType.LOSS -> text.get(
                R.string.added_detail_loss,
                shownCode,
                withUom(quantity, product.uom),
                withUom(updated.liveSourceQty(product.href), product.uom),
            )
        }
        host.setResult(
            ResultView(
                title = text.get(R.string.added_title, product.name, withUom(quantity, product.uom)),
                detail = detail,
                highlight = Highlight.SUCCESS,
            )
        )
        host.sound(Sound.SUCCESS)
        host.clearInput()
        return true
    }

    fun adjust(seq: Long, delta: Double) {
        when (val result = JournalEditor.adjust(host.currentSnapshot, seq, delta)) {
            JournalEditor.Adjust.Unchanged -> return
            JournalEditor.Adjust.Sent -> host.fail(text.get(R.string.error_line_sent))
            is JournalEditor.Adjust.Exceeds -> host.fail(
                text.get(
                    R.string.error_oversell,
                    withUom(result.limit, result.uom),
                    withUom(result.quantity, result.uom),
                )
            )
            is JournalEditor.Adjust.Removed -> remove(seq)
            is JournalEditor.Adjust.Updated -> {
                host.save(result.snapshot)
                host.logOperation(result.entry, OperationEvent.ADJUST, result.delta)
                refreshIdle()
            }
        }
    }

    /** Удаление строки из журнала: локальный остаток сразу возвращается к базовому. */
    fun remove(seq: Long) {
        val snapshot = host.currentSnapshot
        val entry = snapshot.entry(seq) ?: return
        host.save(JournalEditor.remove(snapshot, seq))
        host.logOperation(entry, OperationEvent.REMOVE, -entry.quantity)
        host.setResult(
            ResultView(
                title = text.get(R.string.removed_title, entry.name),
                detail = text.get(R.string.removed_detail, withUom(entry.quantity, entry.uom)),
                highlight = Highlight.NONE,
            )
        )
        host.sound(Sound.SCAN)
    }

    fun clearJournal() {
        val snapshot = host.currentSnapshot
        if (snapshot.entries.isEmpty()) return
        host.save(JournalEditor.clear(snapshot))
        for (entry in snapshot.entries) {
            host.logOperation(entry, OperationEvent.REMOVE, -entry.quantity)
        }
        host.setResult(
            ResultView(
                title = text.get(R.string.journal_cleared),
                detail = text.get(R.string.journal_cleared_detail),
                highlight = Highlight.NONE,
            )
        )
    }

    /**
     * «Загр. расх.» на листе списания: все оставшиеся остатки исходного склада становятся
     * строками списания. Остальная логика не меняется — строки можно править, удалять и слать.
     */
    fun fillLoss() {
        if (host.currentDocType != DocumentType.LOSS) return
        val snapshot = host.currentSnapshot
        if (!snapshot.hasBase) {
            host.fail(text.get(R.string.result_no_base))
            return
        }
        val entries = JournalEditor.fillLoss(snapshot, System.currentTimeMillis())
        if (entries.isEmpty()) {
            host.info(text.get(R.string.fill_loss_empty))
            return
        }
        host.save(JournalEditor.applyFillLoss(snapshot, entries))
        for (entry in entries) host.logOperation(entry, OperationEvent.SCAN)
        host.setResult(
            ResultView(
                title = text.get(R.string.fill_loss_done_title, entries.size),
                detail = text.get(R.string.fill_loss_done_detail),
                highlight = Highlight.SUCCESS,
            )
        )
        host.sound(Sound.SUCCESS)
    }

    /** Отметка строк как отправленных; SENT пишется в журнал операций только по новым строкам. */
    fun markSent(sent: List<JournalEntry>) {
        val marked = JournalEditor.markSent(host.currentSnapshot, sent, System.currentTimeMillis()) ?: return
        host.save(marked.snapshot)
        for (entry in marked.newlySent) host.logOperation(entry, OperationEvent.SENT)
    }
}
