package ru.msklad.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Журнал сканирований без Android: добавление строки, правка количества, удаление,
 * очистка, отметка отправленных, заполнение списания и подавление дублей сканера.
 * Вынесено из MainViewModel в 1.13.0; правила перенесены без изменений.
 */
class JournalEditorTest {

    private val href = "https://api.moysklad.ru/api/remap/1.2/entity/product/p1"

    private fun item(source: Double = 10.0, code: String = "0001") = OfflineItem(
        href = href,
        name = "Товар",
        code = code,
        uom = "шт",
        sourceQty = source,
        targetQty = 0.0,
    )

    private fun entry(
        seq: Long,
        quantity: Double = 2.0,
        state: LineState = LineState.QUEUED,
        type: DocumentType = DocumentType.MOVE,
        error: String = "",
    ) = JournalEntry(
        seq = seq,
        code = "0001",
        name = "Товар",
        productHref = href,
        quantity = quantity,
        docType = type,
        uom = "шт",
        state = state,
        error = error,
    )

    private fun snapshot(
        items: List<OfflineItem> = listOf(item()),
        entries: List<JournalEntry> = emptyList(),
    ) = OfflineSnapshot(
        sourceName = "Склад А",
        targetName = "Склад Б",
        items = items,
        entries = entries,
        nextSeq = (entries.maxOfOrNull { it.seq } ?: 0L) + 1,
    )

    // ------------------------------------------------------------ добавление

    @Test
    fun `новая строка получает следующий номер и состояние QUEUED`() {
        val added = JournalEditor.add(
            snapshot = snapshot(entries = listOf(entry(1))),
            product = item(),
            code = "0001",
            quantity = 3.0,
            manual = false,
            type = DocumentType.MOVE,
            now = 1000L,
        )

        val entry = added.entry
        assertEquals(2L, entry.seq)
        assertEquals("Товар", entry.name)
        assertEquals(href, entry.productHref)
        assertEquals(3.0, entry.quantity, 0.0)
        assertEquals(DocumentType.MOVE, entry.docType)
        assertEquals("шт", entry.uom)
        assertEquals(LineState.QUEUED, entry.state)
        assertEquals(1000L, entry.createdAt)
        assertEquals(3L, added.snapshot.nextSeq)
        assertEquals(2, added.snapshot.entries.size)
    }

    @Test
    fun `ручной ввод сохраняет введённый код, скан берёт код товара`() {
        val manual = JournalEditor.add(snapshot(), item(code = "0001"), "999", 1.0, true, DocumentType.MOVE, 1L)
        val scan = JournalEditor.add(snapshot(), item(code = "0001"), "999", 1.0, false, DocumentType.MOVE, 1L)

        assertEquals("999", manual.entry.code)
        assertEquals("0001", scan.entry.code)
    }

    @Test
    fun `при пустом коде товара остаётся введённый код`() {
        val added = JournalEditor.add(snapshot(), item(code = ""), "777", 1.0, false, DocumentType.MOVE, 1L)

        assertEquals("777", added.entry.code)
    }

    // ------------------------------------------------------------ правка количества

    @Test
    fun `плюс в пределах остатка меняет количество и сбрасывает ошибку`() {
        val result = JournalEditor.adjust(
            snapshot(entries = listOf(entry(1, quantity = 2.0, state = LineState.ERROR, error = "было"))),
            seq = 1,
            delta = 3.0,
        )

        assertTrue(result is JournalEditor.Adjust.Updated)
        result as JournalEditor.Adjust.Updated
        assertEquals(5.0, result.snapshot.entry(1)!!.quantity, 0.0)
        assertEquals(LineState.QUEUED, result.snapshot.entry(1)!!.state)
        assertEquals("", result.snapshot.entry(1)!!.error)
        assertEquals(2.0, result.entry.quantity, 0.0)
        assertEquals(3.0, result.delta, 0.0)
    }

    @Test
    fun `плюс сверх остатка источника отклоняется с пределом и запрошенным количеством`() {
        val result = JournalEditor.adjust(
            snapshot(entries = listOf(entry(1, quantity = 8.0))),
            seq = 1,
            delta = 3.0,
        )

        assertTrue(result is JournalEditor.Adjust.Exceeds)
        result as JournalEditor.Adjust.Exceeds
        assertEquals(10.0, result.limit, 0.0)
        assertEquals(11.0, result.quantity, 0.0)
        assertEquals("шт", result.uom)
    }

    @Test
    fun `минус до нуля удаляет строку`() {
        val result = JournalEditor.adjust(snapshot(entries = listOf(entry(1, quantity = 2.0))), seq = 1, delta = -2.0)

        assertTrue(result is JournalEditor.Adjust.Removed)
        result as JournalEditor.Adjust.Removed
        assertEquals(0, result.snapshot.entries.size)
        assertEquals(1L, result.entry.seq)
    }

    @Test
    fun `отправленную строку править нельзя`() {
        val result = JournalEditor.adjust(snapshot(entries = listOf(entry(1, state = LineState.SENT))), seq = 1, delta = 1.0)

        assertEquals(JournalEditor.Adjust.Sent, result)
    }

    @Test
    fun `неизвестная строка ничего не меняет`() {
        assertEquals(JournalEditor.Adjust.Unchanged, JournalEditor.adjust(snapshot(entries = listOf(entry(1))), seq = 99, delta = 1.0))
    }

    @Test
    fun `оприходование не упирается в остаток источника`() {
        val result = JournalEditor.adjust(
            snapshot(entries = listOf(entry(1, quantity = 8.0, type = DocumentType.SUPPLY))),
            seq = 1,
            delta = 5.0,
        )

        assertTrue(result is JournalEditor.Adjust.Updated)
        assertEquals(13.0, (result as JournalEditor.Adjust.Updated).snapshot.entry(1)!!.quantity, 0.0)
    }

    // ------------------------------------------------------------ удаление и очистка

    @Test
    fun `удаление убирает строку, остальные остаются`() {
        val result = JournalEditor.remove(snapshot(entries = listOf(entry(1), entry(2))), seq = 1)

        assertEquals(listOf(2L), result.entries.map { it.seq })
    }

    @Test
    fun `очистка убирает все строки, база остаётся`() {
        val result = JournalEditor.clear(snapshot(entries = listOf(entry(1), entry(2))))

        assertTrue(result.entries.isEmpty())
        assertEquals(1, result.items.size)
    }

    // ------------------------------------------------------------ отправленные

    @Test
    fun `отметка отправки ставит SENT, время и чистит ошибку`() {
        val sent = listOf(entry(1), entry(2, state = LineState.SENT))
        val marked = JournalEditor.markSent(snapshot(entries = listOf(entry(1, state = LineState.ERROR, error = "сбой"), entry(2, state = LineState.SENT))), sent, now = 500L)

        assertNotNull(marked)
        marked!!
        val first = marked.snapshot.entry(1)!!
        assertEquals(LineState.SENT, first.state)
        assertEquals(500L, first.sentAt)
        assertEquals("", first.error)
        assertEquals(listOf(1L), marked.newlySent.map { it.seq })
    }

    @Test
    fun `пустой список отправленных ничего не меняет`() {
        assertNull(JournalEditor.markSent(snapshot(entries = listOf(entry(1))), emptyList(), now = 500L))
    }

    // ------------------------------------------------------------ списание

    @Test
    fun `заполнение списания переносит остатки источника строками списания`() {
        val entries = JournalEditor.fillLoss(snapshot(), now = 700L)

        assertEquals(1, entries.size)
        val entry = entries.single()
        assertEquals(DocumentType.LOSS, entry.docType)
        assertEquals(10.0, entry.quantity, 0.0)
        assertEquals(700L, entry.createdAt)
        assertEquals(1L, entry.seq)

        val applied = JournalEditor.applyFillLoss(snapshot(), entries)
        assertEquals(listOf(entry), applied.entries)
        assertEquals(2L, applied.nextSeq)
    }

    @Test
    fun `повторное заполнение списания ничего не добавляет`() {
        val first = JournalEditor.fillLoss(snapshot(), now = 700L)
        val applied = JournalEditor.applyFillLoss(snapshot(), first)

        assertTrue(JournalEditor.fillLoss(applied, now = 800L).isEmpty())
    }

    // ------------------------------------------------------------ дубли сканера

    @Test
    fun `тот же код в пределах окна считается дублем`() {
        val dedup = ScanDedup()

        assertTrue(dedup.accept("2000000000001", 1000L))
        assertFalse(dedup.accept("2000000000001", 2000L))
        assertFalse(dedup.accept("2000000000001", 2199L))
    }

    @Test
    fun `тот же код после окна принимается снова`() {
        val dedup = ScanDedup()

        assertTrue(dedup.accept("2000000000001", 1000L))
        assertTrue(dedup.accept("2000000000001", 2200L))
    }

    @Test
    fun `другой код принимается сразу`() {
        val dedup = ScanDedup()

        assertTrue(dedup.accept("111", 1000L))
        assertTrue(dedup.accept("222", 1001L))
    }

    @Test
    fun `окно подавления - 1200 миллисекунд`() {
        assertEquals(1200L, ScanDedup.DEDUP_MS)
    }
}
