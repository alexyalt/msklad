package ru.msklad.scanner.data

/**
 * Чистые операции над журналом сканирований, вынесенные из `MainViewModel` (1.13.0):
 * добавление строки, правка количества, удаление, очистка, отметка отправленных и
 * заполнение списания. Ничего не знают про Android и не трогают состояние экрана —
 * поэтому проверяются обычными JVM-тестами. Правила и тексты не менялись.
 */
object JournalEditor {

    const val EPSILON = 1e-9

    data class Added(val snapshot: OfflineSnapshot, val entry: JournalEntry)

    /** Итог правки количества: что делать вызывающему коду. */
    sealed class Adjust {
        data class Updated(val snapshot: OfflineSnapshot, val entry: JournalEntry, val delta: Double) : Adjust()
        data class Removed(val snapshot: OfflineSnapshot, val entry: JournalEntry) : Adjust()
        data class Exceeds(val limit: Double, val quantity: Double, val uom: String) : Adjust()
        object Sent : Adjust()
        object Unchanged : Adjust()
    }

    data class Marked(val snapshot: OfflineSnapshot, val newlySent: List<JournalEntry>)

    /**
     * Новая строка журнала: код берётся из ручного ввода, если он есть, иначе — код товара;
     * при пустом коде товара остаётся введённый код.
     */
    fun add(
        snapshot: OfflineSnapshot,
        product: OfflineItem,
        code: String,
        quantity: Double,
        manual: Boolean,
        type: DocumentType,
        now: Long,
        preferredSlotId: String = "",
    ): Added {
        // Списание и оприходование идут в ячейку: выбранную в фильтре списка склада, иначе ту, где товар лежит
        // на складе-источнике (больше всего). У перемещения ячеек в позициях нет.
        val slotHref = if (type == DocumentType.MOVE) "" else {
            snapshot.slotHref(snapshot.slotIdFor(product, preferredSlotId))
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
            createdAt = now,
            slotHref = slotHref,
        )
        return Added(snapshot.addEntry(entry), entry)
    }

    /**
     * Правка количества на [delta]. Ноль и минус удаляют строку; плюс упирается в остаток
     * источника, как и при вводе; отправленную строку править нельзя.
     */
    fun adjust(snapshot: OfflineSnapshot, seq: Long, delta: Double): Adjust {
        val entry = snapshot.entry(seq) ?: return Adjust.Unchanged
        if (entry.state == LineState.SENT) return Adjust.Sent
        val quantity = entry.quantity + delta
        if (quantity <= 0.0 + EPSILON) {
            return Adjust.Removed(snapshot.withoutEntry(seq), entry)
        }
        if (delta > 0 && entry.docType != DocumentType.SUPPLY) {
            // Плюс в журнале упирается в тот же остаток источника, что и ввод: строке возвращается
            // только её собственное количество, остальное уже занято другими строками журнала.
            val limit = StockGuard.limit(snapshot, entry.productHref, entry.quantity)
            if (quantity > limit + EPSILON) {
                return Adjust.Exceeds(limit, quantity, entry.uom)
            }
        }
        return Adjust.Updated(
            snapshot.replaceEntry(entry.copy(quantity = quantity, state = LineState.QUEUED, error = "")),
            entry,
            delta,
        )
    }

    fun remove(snapshot: OfflineSnapshot, seq: Long): OfflineSnapshot = snapshot.withoutEntry(seq)

    fun clear(snapshot: OfflineSnapshot): OfflineSnapshot = snapshot.withEntries(emptyList())

    /**
     * Отметка строк как отправленных; [Marked.newlySent] — те, что раньше не были в состоянии SENT
     * (только по ним пишется событие SENT в журнал операций). Пустой список — null, ничего не меняем.
     */
    fun markSent(snapshot: OfflineSnapshot, sent: List<JournalEntry>, now: Long): Marked? {
        if (sent.isEmpty()) return null
        val seqs = sent.map { it.seq }.toSet()
        val newlySent = snapshot.entries.filter { it.seq in seqs && it.state != LineState.SENT }
        val updated = snapshot.withEntries(
            snapshot.entries.map { entry ->
                if (entry.seq in seqs) entry.copy(state = LineState.SENT, sentAt = now, error = "") else entry
            }
        )
        return Marked(updated, newlySent)
    }

    fun fillLoss(snapshot: OfflineSnapshot, now: Long): List<JournalEntry> = LossFill.entries(snapshot, now)

    fun applyFillLoss(snapshot: OfflineSnapshot, entries: List<JournalEntry>): OfflineSnapshot =
        LossFill.apply(snapshot, entries)
}

/**
 * Подавление повторного срабатывания сканера: один и тот же код в пределах [windowMs]
 * считается дублем (камера видит одну этикетку десятки раз в секунду). Время передаётся
 * снаружи, чтобы класс проверялся без Android.
 */
class ScanDedup(private val windowMs: Long = DEDUP_MS) {
    private var lastCode: String? = null
    private var lastAt = 0L

    fun accept(code: String, now: Long): Boolean {
        if (code == lastCode && now - lastAt < windowMs) return false
        lastCode = code
        lastAt = now
        return true
    }

    companion object {
        const val DEDUP_MS = 1200L
    }
}
