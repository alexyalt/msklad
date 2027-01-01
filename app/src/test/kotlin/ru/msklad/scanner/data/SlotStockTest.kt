package ru.msklad.scanner.data

import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.msklad.scanner.testing.FakeMoySkladApi
import ru.msklad.scanner.testing.MapPrefs
import ru.msklad.scanner.testing.TestStrings

/**
 * Ячейки хранения (1.15.0): загрузка ячеек складов и остатков по ним — в базу перемещения (исходный и целевой
 * склад) и в справочник «остатки по складам», — а также тексты строк склада и ячейки.
 *
 * Отчёт по ячейкам (`report/stock/byslot/current`) отдаёт только товары, лежащие в ячейках: остальное
 * «вне ячеек» и показывается как раньше, без ячеек.
 */
class SlotStockTest {

    private val api = FakeMoySkladApi()
    private val apiBase = "https://api.moysklad.ru/api/remap/1.2"
    private val storeA = "$apiBase/entity/store/00000000-0000-0000-0000-000000000010"
    private val storeB = "$apiBase/entity/store/00000000-0000-0000-0000-000000000020"
    private val product1 = "$apiBase/entity/product/00000000-0000-0000-0000-000000000001"

    private fun move(moment: String? = "2026-12-17T16:45:00+03:00") = DocInfo(
        type = DocumentType.MOVE,
        id = "doc-1",
        name = "Перемещение 1",
        store = StoreRef(storeA, "Склад А"),
        target = StoreRef(storeB, "Склад Б"),
        moment = moment,
    )

    private fun stockRow(href: String, qty: Double): JsonObject = JsonObject().apply {
        addProperty("name", "Товар")
        addProperty("code", "00001")
        addProperty("stock", qty)
        add("meta", JsonObject().apply {
            addProperty("href", href)
            addProperty("type", "product")
        })
    }

    private fun withCard() {
        api.withCard(
            "product",
            JsonObject().apply {
                addProperty("id", "00000000-0000-0000-0000-000000000001")
                add("meta", JsonObject().apply { addProperty("href", product1) })
            },
        )
    }

    @Before
    fun setUp() {
        TestStrings.install()
    }

    @Test
    fun `база перемещения получает ячейки складов и остатки по ним`() = runTest {
        api.withStockRow(storeA, stockRow(product1, 5.0))
        api.withStockRow(storeB, stockRow(product1, 4.0))
        api.withSlot(storeA, "slot-a1", "A-1")
        api.withSlot(storeA, "slot-a2", "A-2")
        api.withSlot(storeB, "slot-b1", "B-1")
        api.withSlotStock("00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000010", "slot-a1", 3.0)
        api.withSlotStock("00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000010", "slot-a2", 2.0)
        api.withSlotStock("00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000020", "slot-b1", 4.0)
        withCard()

        val base = DocumentRepository(api).loadBase(move())

        assertEquals(3, base.slots.size)
        assertEquals("A-1", base.slots.first { it.id == "slot-a1" }.name)
        assertEquals(storeA, base.slots.first { it.id == "slot-a1" }.storeHref)
        assertEquals(storeB, base.slots.first { it.id == "slot-b1" }.storeHref)
        val item = base.items.single()
        assertEquals(mapOf("slot-a1" to 3.0, "slot-a2" to 2.0), item.sourceCells)
        assertEquals(mapOf("slot-b1" to 4.0), item.targetCells)
    }

    @Test
    fun `справочник по складам получает ячейки и остатки по ним`() = runTest {
        api.withStore(storeA, "Склад А")
        api.withStore(storeB, "Склад Б")
        api.withStockRow(storeA, stockRow(product1, 5.0))
        api.withAssortmentRow(
            JsonObject().apply {
                addProperty("id", "00000000-0000-0000-0000-000000000001")
                addProperty("name", "Товар")
                addProperty("code", "00001")
                add("meta", JsonObject().apply {
                    addProperty("href", product1)
                    addProperty("type", "product")
                })
            },
        )
        api.withSlot(storeA, "slot-a1", "A-1")
        api.withSlot(storeA, "slot-a2", "A-2")
        api.withSlotStock("00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000010", "slot-a1", 3.0)
        api.withSlotStock("00000000-0000-0000-0000-000000000001", "00000000-0000-0000-0000-000000000010", "slot-a2", 2.0)

        val directory = DocumentRepository(api).loadStockDirectory()

        assertEquals(2, directory.slots.size)
        val item = directory.items.single { it.href == product1 }
        assertEquals(mapOf("slot-a1" to 3.0, "slot-a2" to 2.0), item.cells)
        val cells = directory.cellsFor(item, storeA)
        assertEquals(listOf("A-1", "A-2"), cells.map { it.name })
        assertEquals(listOf(3.0, 2.0), cells.map { it.quantity })
        assertTrue(directory.cellsFor(item, storeB).isEmpty())
    }

    @Test
    fun `ошибка отчёта по ячейкам не валит загрузку базы`() = runTest {
        // У складов ячеек нет: отчёт по ячейкам не запрашивается, ячейки пустые.
        api.withStockRow(storeA, stockRow(product1, 5.0))
        api.withStockRow(storeB, stockRow(product1, 0.0))
        withCard()

        val base = DocumentRepository(api).loadBase(move())

        assertTrue(base.slots.isEmpty())
        assertTrue(base.items.single().sourceCells.isEmpty())
        assertTrue(base.items.single().targetCells.isEmpty())
        assertTrue(api.bySlotFilters.isEmpty())
    }

    @Test
    fun `строка склада в поиске показывает ячейки после остатка`() {
        val cells = listOf(CellStock("A-1", 3.0), CellStock("A-2", 2.0))
        assertEquals(
            "Склад А — 5 шт (A-1 — 3 шт, A-2 — 2 шт)",
            StockText.storeLine("Склад А", 5.0, "шт", cells),
        )
        assertEquals("Склад А — 5 шт", StockText.storeLine("Склад А", 5.0, "шт", emptyList()))
    }

    @Test
    fun `подпись позиции содержит код, артикул и штрихкод`() {
        assertEquals("00001 · A-1 · 123", StockText.meta("00001", "A-1", listOf("123")))
        assertEquals("00001 · A-1", StockText.meta("00001", "A-1", emptyList()))
        assertEquals("—", StockText.meta("", "", emptyList()))
    }

    @Test
    fun `полная карточка позиции выводит склады с ячейками`() {
        val text = StockText.details(
            name = "Очень длинное наименование товара, которое не помещается в строку списка",
            code = "00001",
            article = "A-1",
            barcodes = listOf("123", "456"),
            stores = StockText.storeDetails(
                "Склад А", 5.0, "шт", listOf(CellStock("A-1", 3.0), CellStock("A-2", 2.0)),
            ),
        )
        assertTrue(text.startsWith("Очень длинное наименование товара"))
        assertTrue(text.contains("Код: 00001"))
        assertTrue(text.contains("Артикул: A-1"))
        assertTrue(text.contains("Штрихкоды: 123, 456"))
        assertTrue(text.contains("Склад А — 5 шт"))
        assertTrue(text.contains("ячейка A-1 — 3 шт"))
        assertTrue(text.contains("ячейка A-2 — 2 шт"))
    }

    @Test
    fun `ячейки и остатки по ним переживают сохранение снимка и справочника`() {
        val store = OfflineStore(MapPrefs(), MapPrefs())
        val snapshot = OfflineSnapshot(
            items = listOf(
                OfflineItem(
                    href = product1, name = "Товар", sourceQty = 5.0,
                    sourceCells = mapOf("slot-a1" to 3.0),
                )
            ),
            slots = listOf(SlotRef("slot-a1", storeA, "A-1")),
        )
        val codec = OfflineCodec()
        store.save(snapshot)
        val loaded = store.load()
        assertEquals(mapOf("slot-a1" to 3.0), loaded.items.single().sourceCells)
        assertEquals("A-1", loaded.slots.single().name)
        assertEquals(storeA, loaded.slots.single().storeHref)

        val directory = StockDirectory(
            stores = listOf(StoreRef(storeA, "Склад А")),
            items = listOf(StockItem(href = product1, name = "Товар", cells = mapOf("slot-a1" to 3.0))),
            slots = listOf(SlotRef("slot-a1", storeA, "A-1")),
        )
        val dirStore = StockStore(MapPrefs())
        dirStore.save(directory)
        val loadedDir = dirStore.load()
        assertEquals(mapOf("slot-a1" to 3.0), loadedDir.items.single().cells)
        assertEquals(listOf("A-1"), loadedDir.cellsFor(loadedDir.items.single(), storeA).map { it.name })
        assertEquals("A-1", codec.decodeDirectory(codec.encodeDirectory(directory)).slots.single().name)
    }
}
