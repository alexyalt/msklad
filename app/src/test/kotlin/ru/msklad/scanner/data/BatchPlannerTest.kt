package ru.msklad.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Логика целевых количеств. Самое дорогое место приложения: ошибка здесь не падает,
 * а молча пишет в накладную неверное число.
 */
class BatchPlannerTest {

    private fun entry(
        href: String,
        quantity: Double,
        baseline: Double? = null,
        seq: Long = 1L,
        state: LineState = LineState.QUEUED,
    ) = JournalEntry(
        seq = seq,
        code = "code-$href",
        name = "Товар $href",
        productHref = href,
        quantity = quantity,
        state = state,
        baseline = baseline,
    )

    // ------------------------------------------------------------- aggregate

    @Test
    fun `повторные сканы одного товара складываются в одну позицию`() {
        val journal = BatchPlanner.aggregate(
            listOf(entry("P1", 2.0), entry("P2", 1.0), entry("P1", 3.0))
        )

        assertEquals(mapOf("P1" to 5.0, "P2" to 1.0), journal)
    }

    @Test
    fun `порядок товаров как в журнале, а не по алфавиту`() {
        val journal = BatchPlanner.aggregate(
            listOf(entry("P3", 1.0), entry("P1", 1.0), entry("P2", 1.0))
        )

        // LinkedHashMap: позиции в накладной должны идти в порядке сканирования.
        assertEquals(listOf("P3", "P1", "P2"), journal.keys.toList())
    }

    @Test
    fun `строки без товара не попадают в отправку`() {
        val journal = BatchPlanner.aggregate(
            listOf(entry("", 5.0), entry("   ", 5.0), entry("P1", 1.0))
        )

        assertEquals(mapOf("P1" to 1.0), journal)
    }

    @Test
    fun `нулевые и отрицательные количества не отправляются`() {
        val journal = BatchPlanner.aggregate(
            listOf(entry("P1", 0.0), entry("P2", -2.0), entry("P3", 1.0))
        )

        assertEquals(mapOf("P3" to 1.0), journal)
    }

    @Test
    fun `пустой журнал даёт пустую отправку`() {
        assertTrue(BatchPlanner.aggregate(emptyList()).isEmpty())
    }

    // ------------------------------------------------------------ baselineOf

    @Test
    fun `база берётся из первой строки с сохранённой величиной`() {
        val entries = listOf(
            entry("P1", 1.0, seq = 1),
            entry("P1", 1.0, baseline = 10.0, seq = 2),
        )

        assertEquals(10.0, BatchPlanner.baselineOf(entries, "P1")!!, 1e-9)
    }

    @Test
    fun `база null, пока товар ни разу не отправляли`() {
        assertNull(BatchPlanner.baselineOf(listOf(entry("P1", 1.0)), "P1"))
    }

    @Test
    fun `база не уползает после второй отправки`() {
        // Первая отправка запомнила 10. После неё сервер показывает 13.
        // Вторая строка с baseline = 13 не должна стать новой базой — иначе
        // каждая следующая отправка прибавляла бы приращение заново.
        val entries = listOf(
            entry("P1", 3.0, baseline = 10.0, seq = 1),
            entry("P1", 2.0, baseline = 13.0, seq = 2),
        )

        assertEquals(10.0, BatchPlanner.baselineOf(entries, "P1")!!, 1e-9)
    }

    @Test
    fun `база ищется по своему товару`() {
        val entries = listOf(
            entry("P1", 1.0, baseline = 10.0, seq = 1),
            entry("P2", 1.0, baseline = 4.0, seq = 2),
        )

        assertEquals(4.0, BatchPlanner.baselineOf(entries, "P2")!!, 1e-9)
    }

    // --------------------------------------------------------------- targets

    @Test
    fun `целевое количество это база плюс весь журнал`() {
        val targets = BatchPlanner.targets(
            baseline = mapOf("P1" to 10.0),
            journal = mapOf("P1" to 3.0),
        )

        assertEquals(mapOf("P1" to 13.0), targets)
    }

    @Test
    fun `товар только из документа остаётся со своей базой`() {
        val targets = BatchPlanner.targets(
            baseline = mapOf("P1" to 10.0, "P2" to 4.0),
            journal = mapOf("P1" to 3.0),
        )

        assertEquals(4.0, targets["P2"]!!, 1e-9)
    }

    @Test
    fun `товар, которого нет в документе, получает количество из журнала`() {
        val targets = BatchPlanner.targets(
            baseline = emptyMap(),
            journal = mapOf("P9" to 2.0),
        )

        assertEquals(mapOf("P9" to 2.0), targets)
    }

    @Test
    fun `расчёт не меняет переданные карты`() {
        val baseline = mapOf("P1" to 10.0)
        val journal = mapOf("P1" to 3.0)

        BatchPlanner.targets(baseline, journal)

        assertEquals(mapOf("P1" to 10.0), baseline)
        assertEquals(mapOf("P1" to 3.0), journal)
    }

    @Test
    fun `повторный расчёт от той же базы даёт то же число`() {
        val baseline = mapOf("P1" to 10.0)
        val journal = mapOf("P1" to 3.0)

        val first = BatchPlanner.targets(baseline, journal)
        val second = BatchPlanner.targets(baseline, journal)

        assertEquals(first, second)
    }

    // ------------------------------------------------------------- достижение

    @Test
    fun `ровно целевое количество считается доставленным`() {
        assertTrue(BatchPlanner.reached(onServer = 13.0, want = 13.0))
    }

    @Test
    fun `недобор в пределах допуска считается доставленным`() {
        // Сервер хранит quantity с точностью до тысячных и округляет весовой товар.
        assertTrue(BatchPlanner.reached(onServer = 999.9995, want = 1000.0))
    }

    @Test
    fun `недобор за пределами допуска не считается доставленным`() {
        assertFalse(BatchPlanner.reached(onServer = 999.99, want = 1000.0))
    }

    @Test
    fun `превышение серверного количества считается доставленным`() {
        // Кто-то дописал товар в документ с компьютера — наше количество там есть.
        assertTrue(BatchPlanner.reached(onServer = 15.0, want = 13.0))
    }

    // ---------------------------------------------------------- delivered/pending

    @Test
    fun `доставленными считаются только доехавшие товары`() {
        val delivered = BatchPlanner.delivered(
            expected = mapOf("P1" to 13.0, "P2" to 5.0),
            actual = mapOf("P1" to 13.0, "P2" to 1.0),
        )

        assertEquals(setOf("P1"), delivered)
    }

    @Test
    fun `товар, которого нет на сервере, не считается доставленным`() {
        val delivered = BatchPlanner.delivered(
            expected = mapOf("P1" to 1.0),
            actual = emptyMap(),
        )

        assertTrue(delivered.isEmpty())
    }

    @Test
    fun `в повторную запись уходит только недоехавшее`() {
        val pending = BatchPlanner.pending(
            wanted = mapOf("P1" to 13.0, "P2" to 5.0),
            actual = mapOf("P1" to 13.0, "P2" to 1.0),
        )

        assertEquals(mapOf("P2" to 5.0), pending)
    }

    @Test
    fun `если доехало всё, записывать нечего`() {
        val pending = BatchPlanner.pending(
            wanted = mapOf("P1" to 13.0),
            actual = mapOf("P1" to 13.0),
        )

        assertTrue(pending.isEmpty())
    }

    // ---------------------------------------------------------------- chunks

    @Test
    fun `пачки нарезаются по размеру с остатком в конце`() {
        val quantities = linkedMapOf(
            "P1" to 1.0, "P2" to 1.0, "P3" to 1.0, "P4" to 1.0, "P5" to 1.0,
        )

        val chunks = BatchPlanner.chunks(quantities, batchSize = 2)

        assertEquals(3, chunks.size)
        assertEquals(listOf("P1", "P2"), chunks[0].keys.toList())
        assertEquals(listOf("P5"), chunks[2].keys.toList())
    }

    @Test
    fun `нулевой размер пачки превращается в один товар`() {
        val chunks = BatchPlanner.chunks(linkedMapOf("P1" to 1.0, "P2" to 1.0), batchSize = 0)

        assertEquals(2, chunks.size)
        assertTrue(chunks.all { it.size == 1 })
    }

    @Test
    fun `пустой список не даёт пачек`() {
        assertTrue(BatchPlanner.chunks(emptyMap(), batchSize = 10).isEmpty())
    }

    @Test
    fun `все товары попадают ровно в одну пачку`() {
        val quantities = linkedMapOf("P1" to 1.0, "P2" to 2.0, "P3" to 3.0, "P4" to 4.0)

        val flat = BatchPlanner.chunks(quantities, batchSize = 3).flatMap { it.entries }

        assertEquals(quantities.entries.toList(), flat)
    }
}
