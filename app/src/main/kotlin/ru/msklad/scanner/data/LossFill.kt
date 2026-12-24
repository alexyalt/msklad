package ru.msklad.scanner.data

/**
 * Кнопка «Загр. расх.» на листе списания: переносит в журнал списания все оставшиеся остатки
 * исходного склада одним действием, чтобы не сканировать каждую позицию расхождения вручную.
 *
 * Количество строки равно живому остатку источника на момент нажатия, поэтому повторное нажатие
 * ничего не добавляет: первый перенос уже обнулил остаток журналом. Логика строк обычная —
 * их можно править, удалять и отправлять, как отсканированные.
 */
object LossFill {

    /** Строки списания по всем позициям с положительным живым остатком источника. */
    fun entries(snapshot: OfflineSnapshot, now: Long): List<JournalEntry> {
        val remaining = snapshot.liveItems()
            .filter { it.sourceQty > StockGuard.EPSILON }
            .sortedWith(compareBy({ it.name.lowercase() }, { it.code }))
        var seq = snapshot.nextSeq
        return remaining.map { item ->
            JournalEntry(
                seq = seq++,
                code = item.code.ifBlank { item.name },
                name = item.name,
                productHref = item.href,
                quantity = item.sourceQty,
                docType = DocumentType.LOSS,
                uom = item.uom,
                state = LineState.QUEUED,
                createdAt = now,
                slotHref = snapshot.slotHref(snapshot.defaultSlotId(item)),
            )
        }
    }

    /** Журнал с добавленными строками; сквозной номер следующей строки сдвигается. */
    fun apply(snapshot: OfflineSnapshot, entries: List<JournalEntry>): OfflineSnapshot =
        if (entries.isEmpty()) snapshot else snapshot.copy(
            entries = snapshot.entries + entries,
            nextSeq = maxOf(snapshot.nextSeq, entries.last().seq + 1),
        )
}
