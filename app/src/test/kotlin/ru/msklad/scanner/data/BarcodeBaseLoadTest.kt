package ru.msklad.scanner.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.msklad.scanner.testing.TestStrings
import ru.msklad.scanner.testing.FakeMoySkladApi

/**
 * Загрузка базы: штрихкоды берутся из карточки товара — массив `barcodes`, где значение лежит в поле
 * своего формата (`ean13`, `code128`, …), как отдаёт API 1.2.
 *
 * В `report/stock/all` штрихкодов нет, и без добора из карточек сканер в офлайне не находил
 * товар по этикетке. Добор идёт пакетами по `filter=id=...`, чтобы не делать по запросу на товар.
 */
class BarcodeBaseLoadTest {

    private val api = FakeMoySkladApi()
    private val repository = DocumentRepository(api)

    private val storeA = "https://api.moysklad.ru/api/remap/1.2/entity/store/10"
    private val storeB = "https://api.moysklad.ru/api/remap/1.2/entity/store/20"

    private val move = DocInfo(
        type = DocumentType.MOVE,
        id = "doc-1",
        name = "Перемещение 1",
        store = StoreRef(storeA, "Склад А"),
        target = StoreRef(storeB, "Склад Б"),
    )

    private fun uuid(n: Int) = "00000000-0000-0000-0000-0000000000%02d".format(n)

    private fun productHref(n: Int) =
        "https://api.moysklad.ru/api/remap/1.2/entity/product/${uuid(n)}"

    private fun stockRow(store: String, n: Int, qty: Double): JsonObject = JsonObject().apply {
        addProperty("name", "Товар $n")
        addProperty("code", "00$n")
        addProperty("stock", qty)
        add(
            "meta",
            JsonObject().apply {
                addProperty("href", productHref(n))
                addProperty("type", "product")
            },
        )
    }

    /** Штрихкод так, как его отдаёт API 1.2: объект с полем своего формата, а не `{code: ...}`. */
    private fun barcodeJson(code: String): JsonObject = JsonObject().apply {
        if (code.length == 13 && code.all { it.isDigit() }) addProperty("ean13", code)
        else addProperty("code128", code)
    }

    private fun card(n: Int, vararg barcodes: String): JsonObject = JsonObject().apply {
        addProperty("id", uuid(n))
        add("meta", JsonObject().apply { addProperty("href", productHref(n)) })
        add(
            "barcodes",
            JsonArray().apply {
                for (b in barcodes) add(barcodeJson(b))
            },
        )
    }

    @Before
    fun setUp() {
        TestStrings.install()
    }

    @Test
    fun `штрихкоды карточки попадают в товар снимка - все, а не только первый`() = runTest {
        api.withStockRow(storeA, stockRow(storeA, 1, 5.0))
        api.withCard("product", card(1, "2000000000001", "4601234567890"))

        val base = repository.loadBase(move)

        val item = base.items.single()
        assertEquals("2000000000001", item.barcode)
        assertEquals(listOf("2000000000001", "4601234567890"), item.barcodes)
        // По обоим штрихкодам товар находится локальным поиском, как со сканера.
        val snapshot = OfflineSnapshot(items = base.items)
        assertEquals(item.href, snapshot.find("2000000000001")?.href)
        assertEquals(item.href, snapshot.find("4601234567890")?.href)
    }

    @Test
    fun `штрихкод в формате code128 тоже читается из карточки`() = runTest {
        api.withStockRow(storeA, stockRow(storeA, 9, 1.0))
        api.withCard("product", card(9, "ABC-0001"))

        val base = repository.loadBase(move)

        assertEquals(listOf("ABC-0001"), base.items.single().barcodes)
    }

    @Test
    fun `товар, найденный на целевом складе, тоже получает штрихкод`() = runTest {
        api.withStockRow(storeB, stockRow(storeB, 2, 3.0))
        api.withCard("product", card(2, "2000000000005"))

        val base = repository.loadBase(move)

        val item = base.items.single()
        assertEquals("2000000000005", item.barcodes.single())
        assertEquals(3.0, item.targetQty, 1e-9)
    }

    @Test
    fun `карточка без штрихкодов не ломает загрузку, а товар остаётся без них`() = runTest {
        api.withStockRow(storeA, stockRow(storeA, 3, 1.0))
        api.withCard("product", card(3))

        val base = repository.loadBase(move)

        assertTrue(base.items.single().allBarcodes.isEmpty())
    }

    @Test
    fun `этап загрузки штрихкодов сообщает прогресс`() = runTest {
        api.withStockRow(storeA, stockRow(storeA, 4, 1.0))
        api.withCard("product", card(4, "2000000000009"))
        val stages = mutableListOf<String>()

        repository.loadBase(move) { stages += it }

        assertTrue(stages.any { it.contains("штрихкод") && it.contains("1") })
    }

    @Test
    fun `несколько товаров пачки читаются одним фильтром - id повторяется в каждом условии`() = runTest {
        for (n in 5..7) api.withStockRow(storeA, stockRow(storeA, n, 1.0))
        api.withCard("product", card(5, "2000000000015"))
        api.withCard("product", card(6, "2000000000016"))
        api.withCard("product", card(7, "2000000000017"))

        val base = repository.loadBase(move)

        assertEquals(
            listOf("2000000000015", "2000000000016", "2000000000017"),
            base.items.map { it.barcode },
        )
    }

    @Test
    fun `отказ сервера на фильтр штрихкодов не валит загрузку базы`() = runTest {
        api.withStockRow(storeA, stockRow(storeA, 8, 2.0))
        api.withCard("product", card(8, "2000000000018"))
        api.documentsFailure = 412

        val base = repository.loadBase(move)

        assertEquals(1, base.items.size)
        assertEquals(2.0, base.items.single().sourceQty, 1e-9)
        assertTrue(base.items.single().allBarcodes.isEmpty())
    }
}
