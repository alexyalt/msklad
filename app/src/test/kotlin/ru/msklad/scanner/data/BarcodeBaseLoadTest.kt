package ru.msklad.scanner.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.msklad.scanner.testing.FakeMoySkladApi

/**
 * Загрузка базы: штрихкод берётся из карточки товара первым из `barcodes`.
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

    private fun card(n: Int, vararg barcodes: String): JsonObject = JsonObject().apply {
        addProperty("id", uuid(n))
        add("meta", JsonObject().apply { addProperty("href", productHref(n)) })
        add(
            "barcodes",
            JsonArray().apply {
                for (b in barcodes) add(JsonObject().apply { addProperty("code", b) })
            },
        )
    }

    @Test
    fun `первый штрихкод карточки попадает в товар снимка`() = runTest {
        api.withStockRow(storeA, stockRow(storeA, 1, 5.0))
        api.withCard("product", card(1, "2000000000001", "2000000000002"))

        val base = repository.loadBase(move)

        val item = base.items.single()
        assertEquals("2000000000001", item.barcode)
        assertEquals(listOf("2000000000001"), item.barcodes)
        // По этому штрихкоду товар находится локальным поиском, как со сканера.
        assertEquals(item.href, OfflineSnapshot(items = base.items).find("2000000000001")?.href)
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
}
