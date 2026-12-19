package ru.msklad.scanner.data

import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.msklad.scanner.testing.TestStrings
import ru.msklad.scanner.api.ApiException
import ru.msklad.scanner.testing.FakeMoySkladApi

/**
 * Пакетная отправка целиком: чтение позиций, расчёт целей, PATCH, сверка доставки.
 *
 * Проверяется на поддельном сервере, поэтому повторяет и сбои, которые руками
 * на тестовом аккаунте воспроизвести почти невозможно: сбой одной пачки,
 * потерянный ответ, товар, дописанный в документ с компьютера.
 */
class SyncEngineTest {

    private val product1 = "https://api.moysklad.ru/api/remap/1.2/entity/product/p1"
    private val product2 = "https://api.moysklad.ru/api/remap/1.2/entity/product/p2"
    private val product9 = "https://api.moysklad.ru/api/remap/1.2/entity/product/p9"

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
        seq: Long = 1L,
        state: LineState = LineState.QUEUED,
        baseline: Double? = null,
        docType: DocumentType = DocumentType.MOVE,
    ) = JournalEntry(
        seq = seq,
        code = "code-$seq",
        name = "Товар $seq",
        productHref = href,
        quantity = quantity,
        docType = docType,
        state = state,
        baseline = baseline,
    )

    // ------------------------------------------------------------ первый пуш

    @Before
    fun setUp() {
        TestStrings.install()
    }

    @Test
    fun `первая отправка запоминает базу и пишет целевое количество`() = runTest {
        api.withPosition(product1, 10.0)
        val scanned = entry(product1, 3.0, seq = 1)
        val baselines = mutableMapOf<String, Double>()

        val outcome = engine.push(
            entries = listOf(scanned),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
            onBaseline = { _, href, value -> baselines[href] = value },
        )

        assertEquals(10.0, baselines[product1]!!, 1e-9)
        assertEquals(13.0, api.total(product1), 1e-9)
        assertEquals(listOf(1L), outcome.confirmed.map { it.seq })
        assertTrue(outcome.failed.isEmpty())
        assertEquals(1, outcome.sentBatches)
    }

    @Test
    fun `повторные сканы одного товара дают одну позицию в запросе`() = runTest {
        api.withPosition(product1, 10.0)

        engine.push(
            entries = listOf(entry(product1, 2.0, seq = 1), entry(product1, 1.0, seq = 2)),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
        )

        // Два скана одного товара — один запрос: строка адресуется своим id.
        val written = api.writes.single()
        assertEquals(13.0, written.get("quantity").asDouble, 1e-9)
    }

    @Test
    fun `база запоминается один раз, а не при каждом товаре пачки`() = runTest {
        api.withPosition(product1, 10.0)
        api.withPosition(product2, 4.0)
        val baselines = mutableMapOf<String, Double>()

        engine.push(
            entries = listOf(
                entry(product1, 1.0, seq = 1),
                entry(product2, 2.0, seq = 2),
            ),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
            onBaseline = { _, href, value -> baselines[href] = value },
        )

        assertEquals(mapOf(product1 to 10.0, product2 to 4.0), baselines)
    }

    // ----------------------------------------------- повтор после сбоя

    @Test
    fun `повторная отправка после сбоя не удваивает количество`() = runTest {
        // Первый пуш записал 13 и запомнил базу 10. Ответ до клиента не дошёл.
        api.withPosition(product1, 13.0)
        val scanned = entry(product1, 3.0, seq = 1, state = LineState.SENT, baseline = 10.0)

        val outcome = engine.push(
            entries = listOf(scanned),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
        )

        assertTrue(api.writes.isEmpty())
        assertEquals(13.0, api.total(product1), 1e-9)
        assertEquals(listOf(1L), outcome.confirmed.map { it.seq })
    }

    @Test
    fun `строка без сохранённой базы восстанавливает её от сервера`() = runTest {
        // Данные версии 1.8.0: базы в журнале нет, есть только сумма отправленного.
        api.withPosition(product1, 13.0)
        val scanned = entry(product1, 3.0, seq = 1, state = LineState.SENT, baseline = null)
        val baselines = mutableMapOf<String, Double>()

        val outcome = engine.push(
            entries = listOf(scanned),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
            onBaseline = { _, href, value -> baselines[href] = value },
        )

        assertEquals(10.0, baselines[product1]!!, 1e-9)
        assertTrue(api.writes.isEmpty())
        assertEquals(listOf(1L), outcome.confirmed.map { it.seq })
    }

    // ------------------------------------------------------------- новый товар

    @Test
    fun `товар, которого нет в документе, добавляется новой строкой`() = runTest {
        api.withPosition(product1, 10.0)

        val outcome = engine.push(
            entries = listOf(entry(product9, 2.0, seq = 1)),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
        )

        assertEquals(1, api.rowsOf(product9))
        assertEquals(2.0, api.total(product9), 1e-9)
        assertEquals(10.0, api.total(product1), 1e-9)
        assertEquals(listOf(1L), outcome.confirmed.map { it.seq })
    }

    // ------------------------------------------------------------- сбои

    @Test
    fun `сбой одной пачки не мешает остальным товарам`() = runTest {
        // product1 в документе нет — его позиция создаётся заново, сервер её и отвергает.
        api.withPosition(product2, 4.0)
        api.onWrite = { body ->
            if (body.toString().contains(product1)) throw ApiException("Товар удалён из справочника")
        }

        val outcome = engine.push(
            entries = listOf(
                entry(product1, 3.0, seq = 1),
                entry(product2, 1.0, seq = 2),
            ),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 1,
        )

        assertEquals(listOf(2L), outcome.confirmed.map { it.seq })
        assertEquals(listOf(1L), outcome.failed.map { it.entry.seq })
        assertTrue(outcome.failed.single().reason.contains("удалён"))
        assertEquals(5.0, api.total(product2), 1e-9)
        assertEquals(0, api.rowsOf(product1))
    }

    @Test
    fun `пропавшая сеть прерывает всю отправку`() = runTest {
        api.withPosition(product1, 10.0)
        api.onWrite = { throw IOException("нет сети") }

        val outcome = engine.push(
            entries = listOf(entry(product1, 3.0, seq = 1)),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
        )

        assertTrue(outcome.abortedReason != null)
        assertTrue(outcome.confirmed.isEmpty())
        assertEquals(10.0, api.total(product1), 1e-9)
    }

    @Test
    fun `сервер не подтвердил количество — строка остаётся в журнале`() = runTest {
        api.withPosition(product1, 10.0)
        api.ignoreWrites = true

        val outcome = engine.push(
            entries = listOf(entry(product1, 3.0, seq = 1)),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
        )

        assertEquals(1, outcome.sentBatches)
        assertTrue(outcome.confirmed.isEmpty())
        assertTrue(outcome.failed.single().reason.contains("не подтвердил"))
    }

    // ------------------------------------------------------------- дубли строк

    @Test
    fun `строки одного товара сводятся, третья строка не появляется`() = runTest {
        // Сценарий: работали в приложении, потом на компьютере добавили
        // уже отсканированный товар отдельной строкой.
        api.withPosition(product1, 13.0).withPosition(product1, 3.0)

        val outcome = engine.push(
            entries = listOf(entry(product1, 1.0, seq = 1)),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
        )

        assertEquals(listOf(1L), outcome.confirmed.map { it.seq })
        assertTrue(outcome.failed.isEmpty())
        assertEquals(2, api.rowsOf(product1))
        // База 16 плюс скан: в первую строку 17 − 3, вторая не тронута.
        assertEquals(listOf(14.0, 3.0), api.quantitiesByRow())
        assertEquals(17.0, api.total(product1), 1e-9)
    }

    // ------------------------------------------------------------- прочее

    @Test
    fun `без документа строки попадают в пропущенные`() = runTest {
        val outcome = engine.push(
            entries = listOf(entry(product1, 1.0, seq = 1)),
            docs = emptyMap(),
            batchSize = 50,
        )

        assertEquals(1, outcome.skipped[DocumentType.MOVE])
        assertTrue(outcome.confirmed.isEmpty())
        assertTrue(outcome.failed.isEmpty())
    }

    @Test
    fun `подтверждённые строки в отправку не попадают`() = runTest {
        api.withPosition(product1, 10.0)

        val outcome = engine.push(
            entries = listOf(entry(product1, 3.0, seq = 1, state = LineState.CONFIRMED)),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
        )

        assertTrue(api.writes.isEmpty())
        assertTrue(outcome.confirmed.isEmpty())
        assertTrue(outcome.failed.isEmpty())
    }

    @Test
    fun `строки с прошлой ошибкой отправляются повторно`() = runTest {
        api.withPosition(product1, 10.0)

        val outcome = engine.push(
            entries = listOf(entry(product1, 2.0, seq = 1, state = LineState.ERROR)),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
        )

        assertEquals(12.0, api.total(product1), 1e-9)
        assertEquals(listOf(1L), outcome.confirmed.map { it.seq })
        assertTrue(outcome.failed.isEmpty())
    }

    @Test
    fun `отправленные строки сообщаются вызывающему коду`() = runTest {
        api.withPosition(product1, 10.0)
        val sent = mutableListOf<Long>()

        engine.push(
            entries = listOf(entry(product1, 3.0, seq = 7)),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
            onSent = { entries -> sent += entries.map { it.seq } },
        )

        assertEquals(listOf(7L), sent)
    }
    // ------------------------------------------- перечитывание позиций перед записью

    @Test
    fun `правка документа во время записи не портит количество следующей пачки`() = runTest {
        api.withPosition(product1, 10.0)
        api.withPosition(product2, 5.0)

        // Пока идёт запись первой пачки, на компьютере добавляют тем же товаром ещё одну строку.
        // Позиции, прочитанные до записи, об этом не знают: по ним «остальные строки» — пусто.
        var added = false
        api.onWrite = {
            if (!added) {
                added = true
                api.withPosition(product2, 3.0)
            }
        }

        val outcome = engine.push(
            entries = listOf(entry(product1, 1.0, seq = 1), entry(product2, 1.0, seq = 2)),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 1,
        )

        assertTrue(outcome.failed.isEmpty())
        assertEquals(listOf(1L, 2L), outcome.confirmed.map { it.seq }.sorted())
        // Вторая пачка пишется по перечитанным строкам: 6 − 3 в первую, чужая строка цела.
        assertEquals(2, api.rowsOf(product2))
        assertEquals(6.0, api.total(product2), 1e-9)
    }

    @Test
    fun `одна пачка обходится без перечитывания позиций`() = runTest {
        api.withPosition(product1, 10.0)
        api.withPosition(product2, 5.0)

        engine.push(
            entries = listOf(entry(product1, 1.0, seq = 1), entry(product2, 1.0, seq = 2)),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
        )

        // Чтение перед записью и чтение при сверке доставки. Лишнего запроса нет.
        assertEquals(2, api.positionsCalls)
    }

    @Test
    fun `каждая следующая пачка перечитывает позиции`() = runTest {
        api.withPosition(product1, 10.0)
        api.withPosition(product2, 5.0)

        engine.push(
            entries = listOf(entry(product1, 1.0, seq = 1), entry(product2, 1.0, seq = 2)),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 1,
        )

        // Чтение перед первой пачкой, перечитывание перед второй, сверка доставки.
        assertEquals(3, api.positionsCalls)
    }
}
