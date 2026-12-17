package ru.msklad.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** «Загр. расх.»: перенос остатков исходного склада в журнал списания. */
class LossFillTest {

    private fun item(href: String, source: Double, target: Double = 0.0) = OfflineItem(
        href = href,
        name = "Товар $href",
        code = "00$href",
        uom = "шт",
        sourceQty = source,
        targetQty = target,
    )

    private fun snapshot() = OfflineSnapshot(
        sourceName = "Склад А",
        targetName = "Склад Б",
        items = listOf(
            item("A", 5.0),
            item("B", 0.0),
            item("C", 2.0),
            item("D", 0.0, target = 7.0),
        ),
        entries = listOf(
            // Уже отсканированная часть списания уменьшает живой остаток A до 3.
            JournalEntry(
                seq = 1,
                code = "00A",
                name = "Товар A",
                productHref = "A",
                quantity = 2.0,
                docType = DocumentType.LOSS,
                uom = "шт",
            ),
        ),
        nextSeq = 2,
    )

    @Test
    fun `в списание попадают все позиции с остатком на источнике`() {
        val entries = LossFill.entries(snapshot(), now = 500L)

        assertEquals(listOf("A", "C"), entries.map { it.productHref })
        assertEquals(listOf(3.0, 2.0), entries.map { it.quantity })
        assertTrue(entries.all { it.docType == DocumentType.LOSS })
        assertTrue(entries.all { it.state == LineState.QUEUED })
        assertEquals(listOf(2L, 3L), entries.map { it.seq })
    }

    @Test
    fun `позиция только на целевом складе не списывается`() {
        val entries = LossFill.entries(snapshot(), now = 500L)

        assertTrue(entries.none { it.productHref == "B" || it.productHref == "D" })
    }

    @Test
    fun `после переноса живой остаток источника нулевой`() {
        val base = snapshot()
        val entries = LossFill.entries(base, now = 500L)
        val updated = LossFill.apply(base, entries)

        assertEquals(0, updated.liveSourceCount())
        assertEquals(3, updated.entries.size)
        assertEquals(4L, updated.nextSeq)
    }

    @Test
    fun `повторное нажатие ничего не добавляет`() {
        val base = snapshot()
        val once = LossFill.apply(base, LossFill.entries(base, now = 500L))
        val twice = LossFill.entries(once, now = 600L)

        assertTrue(twice.isEmpty())
        assertEquals(once, LossFill.apply(once, twice))
    }
}
