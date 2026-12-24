package ru.msklad.scanner.data

import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.msklad.scanner.api.obj
import ru.msklad.scanner.api.str
import ru.msklad.scanner.testing.FakeMoySkladApi
import ru.msklad.scanner.testing.TestStrings

/**
 * Ячейка в документах списания и оприходования (1.16.0).
 *
 * Строка журнала помнит ячейку склада-источника (`slotHref`): по умолчанию — где лежит больше
 * всего товара, либо выбранная в фильтре склада. В документ (`loss`, `enter`) ячейка уходит
 * полем `slot` позиции; у перемещения ячеек в позициях нет.
 */
class SlotDocumentTest {

    private val apiBase = "https://api.moysklad.ru/api/remap/1.2"
    private val storeA = "$apiBase/entity/store/00000000-0000-0000-0000-000000000010"
    private val storeB = "$apiBase/entity/store/00000000-0000-0000-0000-000000000020"
    private val product1 = "$apiBase/entity/product/00000000-0000-0000-0000-000000000001"

    private val slotA1 = SlotRef("slot-a1", storeA, "A-1")
    private val slotA2 = SlotRef("slot-a2", storeA, "A-2")
    private val slotB1 = SlotRef("slot-b1", storeB, "B-1")

    private val api = FakeMoySkladApi()
    private val engine = SyncEngine(DocumentRepository(api))

    private val loss = DocInfo(
        type = DocumentType.LOSS,
        id = "doc-loss",
        name = "Списание 1",
        store = StoreRef(storeA, "Склад А"),
    )
    private val supply = DocInfo(
        type = DocumentType.SUPPLY,
        id = "doc-enter",
        name = "Оприходование 1",
        store = StoreRef(storeA, "Склад А"),
    )
    private val move = DocInfo(
        type = DocumentType.MOVE,
        id = "doc-move",
        name = "Перемещение 1",
        store = StoreRef(storeA, "Склад А"),
        target = StoreRef(storeB, "Склад Б"),
    )

    @Before
    fun setUp() {
        TestStrings.install()
    }

    private fun item(cells: Map<String, Double> = mapOf("slot-a1" to 3.0, "slot-a2" to 7.0)) = OfflineItem(
        href = product1,
        name = "Товар",
        code = "0001",
        uom = "шт",
        sourceQty = cells.values.sum(),
        sourceCells = cells,
    )

    private fun snapshot(cells: Map<String, Double> = mapOf("slot-a1" to 3.0, "slot-a2" to 7.0)) =
        OfflineSnapshot(
            sourceName = "Склад А",
            targetName = "Склад Б",
            items = listOf(item(cells)),
            slots = listOf(slotA1, slotA2, slotB1),
        )

    private fun entry(
        seq: Long,
        quantity: Double,
        slotHref: String = "",
        docType: DocumentType = DocumentType.LOSS,
        state: LineState = LineState.QUEUED,
    ) = JournalEntry(
        seq = seq,
        code = "0001",
        name = "Товар",
        productHref = product1,
        quantity = quantity,
        docType = docType,
        uom = "шт",
        state = state,
        slotHref = slotHref,
    )

    // ------------------------------------------------------------ строка журнала

    @Test
    fun `списание берёт ячейку, где лежит больше всего товара`() {
        val added = JournalEditor.add(
            snapshot = snapshot(),
            product = item(),
            code = "0001",
            quantity = 1.0,
            manual = false,
            type = DocumentType.LOSS,
            now = 1000L,
        )
        assertEquals(slotA2.href, added.entry.slotHref)
        assertEquals("slot-a2", added.entry.slotId)
    }

    @Test
    fun `оприходование тоже получает ячейку склада`() {
        val added = JournalEditor.add(
            snapshot = snapshot(),
            product = item(),
            code = "0001",
            quantity = 1.0,
            manual = false,
            type = DocumentType.SUPPLY,
            now = 1000L,
        )
        assertEquals(slotA2.href, added.entry.slotHref)
    }

    @Test
    fun `ячейка из фильтра склада важнее ячейки по умолчанию`() {
        val added = JournalEditor.add(
            snapshot = snapshot(),
            product = item(),
            code = "0001",
            quantity = 1.0,
            manual = false,
            type = DocumentType.LOSS,
            now = 1000L,
            preferredSlotId = "slot-a1",
        )
        assertEquals(slotA1.href, added.entry.slotHref)
    }

    @Test
    fun `ячейка из фильтра без остатка не используется`() {
        val added = JournalEditor.add(
            snapshot = snapshot(),
            product = item(),
            code = "0001",
            quantity = 1.0,
            manual = false,
            type = DocumentType.LOSS,
            now = 1000L,
            preferredSlotId = "slot-b1",
        )
        assertEquals(slotA2.href, added.entry.slotHref)
    }

    @Test
    fun `у перемещения ячейки в строке нет`() {
        val added = JournalEditor.add(
            snapshot = snapshot(),
            product = item(),
            code = "0001",
            quantity = 1.0,
            manual = false,
            type = DocumentType.MOVE,
            now = 1000L,
            preferredSlotId = "slot-a1",
        )
        assertEquals("", added.entry.slotHref)
    }

    @Test
    fun `товар вне ячеек даёт строку без ячейки`() {
        val added = JournalEditor.add(
            snapshot = snapshot(cells = emptyMap()),
            product = item(cells = emptyMap()),
            code = "0001",
            quantity = 1.0,
            manual = false,
            type = DocumentType.LOSS,
            now = 1000L,
        )
        assertEquals("", added.entry.slotHref)
    }

    // ------------------------------------------------------------ документ

    @Test
    fun `списание из двух ячеек даёт две позиции документа со своими ячейками`() = runTest {
        val outcome = engine.push(
            entries = listOf(
                entry(1, 1.0, slotA1.href),
                entry(2, 2.0, slotA2.href),
            ),
            docs = mapOf(DocumentType.LOSS to loss),
            batchSize = 50,
        )

        assertEquals(2, api.writes.size)
        assertEquals(listOf(slotA1.href, slotA2.href), api.writes.map { it.slotOf() })
        assertEquals(listOf(1.0, 2.0), api.quantitiesByRow())
        assertEquals(listOf(1L, 2L), outcome.confirmed.map { it.seq }.sorted())
        assertTrue(outcome.failed.isEmpty())
    }

    @Test
    fun `оприходование передаёт ячейку в позицию документа`() = runTest {
        engine.push(
            entries = listOf(entry(1, 4.0, slotA1.href, docType = DocumentType.SUPPLY)),
            docs = mapOf(DocumentType.SUPPLY to supply),
            batchSize = 50,
        )

        assertEquals(1, api.writes.size)
        assertEquals(slotA1.href, api.writes.single().slotOf())
    }

    @Test
    fun `перемещение ячейку в позицию не пишет`() = runTest {
        engine.push(
            entries = listOf(entry(1, 1.0, slotA1.href, docType = DocumentType.MOVE)),
            docs = mapOf(DocumentType.MOVE to move),
            batchSize = 50,
        )

        assertEquals(1, api.writes.size)
        assertNull(api.writes.single().slotOf())
    }

    @Test
    fun `строка с чужой ячейкой уходит без ячейки`() = runTest {
        // Ячейка со склада Б, а документ списания — по складу А: сервер чужую ячейку не примет.
        val outcome = engine.push(
            entries = listOf(entry(1, 1.0, slotB1.href)),
            docs = mapOf(DocumentType.LOSS to loss),
            batchSize = 50,
        )

        assertEquals(1, api.writes.size)
        assertNull(api.writes.single().slotOf())
        assertEquals(listOf(1L), outcome.confirmed.map { it.seq })
    }

    @Test
    fun `повторная отправка не дублирует позиции в ячейках`() = runTest {
        api.withPosition(product1, 5.0, slotHref = slotA1.href)
        api.withPosition(product1, 3.0, slotHref = slotA2.href)

        val outcome = engine.push(
            entries = listOf(
                entry(1, 1.0, slotA1.href, state = LineState.SENT),
                entry(2, 2.0, slotA2.href, state = LineState.SENT),
            ),
            docs = mapOf(DocumentType.LOSS to loss),
            batchSize = 50,
        )

        assertTrue(api.writes.isEmpty())
        assertEquals(5.0, api.totalInSlot(slotA1.href), 1e-9)
        assertEquals(3.0, api.totalInSlot(slotA2.href), 1e-9)
        assertEquals(listOf(1L, 2L), outcome.confirmed.map { it.seq }.sorted())
    }

    @Test
    fun `база считается по товару и ячейке отдельно`() = runTest {
        api.withPosition(product1, 5.0, slotHref = slotA1.href)
        api.withPosition(product1, 3.0, slotHref = slotA2.href)
        val baselines = mutableMapOf<String, Double>()

        engine.push(
            entries = listOf(
                entry(1, 1.0, slotA1.href),
                entry(2, 2.0, slotA2.href),
            ),
            docs = mapOf(DocumentType.LOSS to loss),
            batchSize = 50,
            onBaseline = { _, key, value -> baselines[key] = value },
        )

        assertEquals(5.0, baselines[BatchPlanner.keyOf(product1, slotA1.href)]!!, 1e-9)
        assertEquals(3.0, baselines[BatchPlanner.keyOf(product1, slotA2.href)]!!, 1e-9)
        assertEquals(6.0, api.totalInSlot(slotA1.href), 1e-9)
        assertEquals(5.0, api.totalInSlot(slotA2.href), 1e-9)
    }

    /** Ячейка позиции из тела запроса (`slot.meta.href`); null — ячейки нет. */
    private fun JsonObject.slotOf(): String? =
        obj("slot")?.obj("meta")?.str("href")
}
