package ru.msklad.scanner.data

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.msklad.scanner.testing.FakeMoySkladApi

/**
 * Рабочий день кладовщика одним тестом: сканируем → синхронизируем → правим документ
 * на компьютере → возвращаемся в приложение.
 *
 * Здесь проверяется главный риск всей схемы: документ живёт не только в приложении,
 * и правки с другой стороны не должны ни теряться, ни удваиваться.
 */
class WorkflowScenarioTest {

    private val product1 = "https://api.moysklad.ru/api/remap/1.2/entity/product/p1"
    private val product2 = "https://api.moysklad.ru/api/remap/1.2/entity/product/p2"

    private val api = FakeMoySkladApi()
    private val engine = SyncEngine(DocumentRepository(api))

    private val move = DocInfo(
        type = DocumentType.MOVE,
        id = "doc-1",
        name = "Перемещение 1",
        store = StoreRef("https://api.moysklad.ru/store/1", "Склад А"),
        target = StoreRef("https://api.moysklad.ru/store/2", "Склад Б"),
    )

    private fun entry(
        href: String,
        quantity: Double,
        seq: Long,
        baseline: Double? = null,
        state: LineState = LineState.QUEUED,
    ) = JournalEntry(
        seq = seq,
        code = "code$seq",
        name = "Товар $seq",
        productHref = href,
        quantity = quantity,
        docType = DocumentType.MOVE,
        state = state,
        baseline = baseline,
    )

    private suspend fun push(vararg entries: JournalEntry) = engine.push(
        entries = entries.toList(),
        docs = mapOf(DocumentType.MOVE to move),
        batchSize = 50,
    )

    @Test
    fun `сканы доезжают до документа, а повторная синхронизация ничего не удваивает`() = runTest {
        // Утро: в документе лежит 10 единиц, приложение их видит как базу.
        api.withPosition(product1, 10.0)

        // Сканируем две единицы.
        val first = push(entry(product1, 1.0, seq = 1), entry(product1, 1.0, seq = 2))
        assertEquals(12.0, api.total(product1), 1e-9)
        assertEquals(2, first.confirmed.size)

        // Синхронизация нажата ещё раз (или приложение перезапустилось).
        val second = push(
            entry(product1, 1.0, seq = 1, baseline = 10.0, state = LineState.SENT),
            entry(product1, 1.0, seq = 2, baseline = null, state = LineState.SENT),
        )

        assertTrue(second.confirmed.isNotEmpty())
        assertEquals(12.0, api.total(product1), 1e-9)
        assertEquals(1, api.patches.size)
    }

    @Test
    fun `товар, добавленный на компьютере новой строкой, не сбивает запись других`() = runTest {
        api.withPosition(product1, 10.0)

        // С компьютера добавили другой товар отдельной строкой.
        api.withPosition(product2, 7.0)

        // В приложении сканируем первый товар.
        val outcome = push(entry(product1, 2.0, seq = 1))

        assertEquals(12.0, api.total(product1), 1e-9)
        assertEquals(7.0, api.total(product2), 1e-9)
        assertEquals(1, api.rowsOf(product2))
        assertEquals(listOf(1L), outcome.confirmed.map { it.seq })
    }

    @Test
    fun `товар, добавленный на компьютере второй строкой, дописывается в первую`() = runTest {
        // 1. Работали в приложении: документ 10, отсканировали 2, ушло 12.
        api.withPosition(product1, 10.0)
        push(entry(product1, 1.0, seq = 1), entry(product1, 1.0, seq = 2))
        assertEquals(12.0, api.total(product1), 1e-9)

        // 2. На компьютере добавили тот же товар ещё одной строкой на 3 единицы.
        api.withPosition(product1, 3.0)
        assertEquals(15.0, api.total(product1), 1e-9)
        assertEquals(2, api.rowsOf(product1))

        // 3. Вернулись в приложение и отсканировали ещё одну единицу.
        val outcome = push(entry(product1, 1.0, seq = 3, baseline = null))

        // Третья строка не заводится: в первую уходит 16 − 3, вторая остаётся как была.
        assertTrue(outcome.failed.isEmpty())
        assertEquals(listOf(3L), outcome.confirmed.map { it.seq })
        assertEquals(2, api.rowsOf(product1))
        assertEquals(listOf(13.0, 3.0), api.quantitiesByRow())
        assertEquals(16.0, api.total(product1), 1e-9)
    }
}
