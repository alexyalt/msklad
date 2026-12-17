package ru.msklad.scanner.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.msklad.scanner.testing.FakeMoySkladApi
import ru.msklad.scanner.testing.MapPrefs

/**
 * Справочник «остатки по складам» (1.11.0): тяжёлый отчёт по запросу, склейка двух ответов API,
 * поиск по всей номенклатуре и список складов с количеством.
 *
 * Строка `report/stock/bystore` в API 1.2 — это ссылка позиции (`meta.href`) и `stockByStore[]` с остатком,
 * без названия, кода, артикула и штрихкода: их даёт `entity/assortment`. Тест фиксирует, что склейка идёт
 * по ссылке позиции и что без второй части справочник был бы бесполезен для поиска.
 */
class StockDirectoryTest {

    private val api = FakeMoySkladApi()
    private val repository = DocumentRepository(api)

    private val storeA = "https://api.moysklad.ru/api/remap/1.2/entity/store/10"
    private val storeB = "https://api.moysklad.ru/api/remap/1.2/entity/store/20"
    private val storeC = "https://api.moysklad.ru/api/remap/1.2/entity/store/30"

    private val storeNames = mapOf(
        storeA to "Склад А",
        storeB to "Склад Б",
        storeC to "Склад В",
    )

    private fun uuid(n: Int) = "00000000-0000-0000-0000-0000000000%02d".format(n)

    private fun productHref(n: Int) =
        "https://api.moysklad.ru/api/remap/1.2/entity/product/${uuid(n)}"

    private fun storeElement(href: String, stock: Double): JsonObject = JsonObject().apply {
        add(
            "meta",
            JsonObject().apply {
                addProperty("href", href)
                addProperty("type", "store")
            },
        )
        addProperty("name", storeNames[href].orEmpty())
        addProperty("stock", stock)
        addProperty("reserve", 0.0)
        addProperty("inTransit", 0.0)
    }

    /** Строка «Остатки по складам» так, как её отдаёт API 1.2: только ссылка позиции и остатки по складам. */
    private fun byStoreRow(href: String, vararg stores: Pair<String, Double>): JsonObject = JsonObject().apply {
        add(
            "meta",
            JsonObject().apply {
                addProperty("href", href)
                addProperty("type", "product")
            },
        )
        add(
            "stockByStore",
            JsonArray().apply {
                for ((storeHref, qty) in stores) add(storeElement(storeHref, qty))
            },
        )
    }

    private fun barcodeJson(code: String): JsonObject = JsonObject().apply {
        if (code.length == 13 && code.all { it.isDigit() }) addProperty("ean13", code)
        else addProperty("code128", code)
    }

    /** Строка `entity/assortment`: реквизиты товара для поиска. */
    private fun assortmentRow(
        href: String,
        name: String,
        code: String,
        article: String,
        vararg barcodes: String,
    ): JsonObject = JsonObject().apply {
        add(
            "meta",
            JsonObject().apply {
                addProperty("href", href)
                addProperty("type", "product")
            },
        )
        addProperty("name", name)
        addProperty("code", code)
        addProperty("article", article)
        add(
            "barcodes",
            JsonArray().apply {
                for (barcode in barcodes) add(barcodeJson(barcode))
            },
        )
    }

    // ------------------------------------------------------------ загрузка

    @Test
    fun `отчёт по складам склеивается с номенклатурой по ссылке позиции`() = runTest {
        api.withByStoreRow(byStoreRow(productHref(1), storeA to 4.0, storeB to 0.0, storeC to 3.0))
        api.withAssortmentRow(assortmentRow(productHref(1), "Синий карандаш", "001", "ART-1", "2000000000001", "4601234567890"))

        val directory = repository.loadStockDirectory()

        val item = directory.items.single()
        assertEquals("Синий карандаш", item.name)
        assertEquals("001", item.code)
        assertEquals("ART-1", item.article)
        assertEquals(listOf("2000000000001", "4601234567890"), item.barcodes)
        assertEquals(4.0, item.stores[storeA]!!, 1e-9)
        assertEquals(3.0, item.stores[storeC]!!, 1e-9)
        // Нулевой остаток в справочник не попадает: вопрос «где лежит» и есть ответ.
        assertFalse(item.stores.containsKey(storeB))
        assertEquals("Склад А", directory.storeName(storeA))
        assertEquals("Склад В", directory.storeName(storeC))
    }

    @Test
    fun `в списке складов есть все склады отчёта, даже с нулевым остатком`() = runTest {
        api.withByStoreRow(byStoreRow(productHref(1), storeA to 4.0, storeB to 0.0, storeC to 0.0))
        api.withAssortmentRow(assortmentRow(productHref(1), "Товар", "001", ""))

        val directory = repository.loadStockDirectory()

        assertEquals(listOf("Склад А", "Склад Б", "Склад В"), directory.stores.map { it.name })
    }

    @Test
    fun `отрицательный остаток сохраняется - он и есть «где лежит»`() = runTest {
        api.withByStoreRow(byStoreRow(productHref(1), storeA to -2.0))
        api.withAssortmentRow(assortmentRow(productHref(1), "Товар", "001", ""))

        val directory = repository.loadStockDirectory()

        assertEquals(-2.0, directory.items.single().stores[storeA]!!, 1e-9)
    }

    @Test
    fun `вся номенклатура попадает в справочник, даже без остатков на складах`() = runTest {
        api.withByStoreRow(byStoreRow(productHref(1), storeA to 4.0))
        api.withAssortmentRow(assortmentRow(productHref(1), "С остатком", "001", ""))
        api.withAssortmentRow(assortmentRow(productHref(2), "Без остатка", "002", "ART-2", "2000000000002"))

        val directory = repository.loadStockDirectory()

        assertEquals(2, directory.items.size)
        val withoutStock = directory.items.first { it.href == productHref(2) }
        assertTrue(withoutStock.stores.isEmpty())
        assertEquals("002", withoutStock.code)
        assertEquals("ART-2", withoutStock.article)
        assertEquals(listOf("2000000000002"), withoutStock.barcodes)
        // Такой товар всё равно находится поиском: он в справочнике.
        assertEquals("Без остатка", directory.find("2000000000002")?.name)
    }

    @Test
    fun `позиции больше страницы отчёта читаются со второй страницы`() = runTest {
        for (n in 1..1001) {
            api.withByStoreRow(byStoreRow(productHref(n), storeA to 1.0))
            api.withAssortmentRow(assortmentRow(productHref(n), "Товар $n", "00$n", ""))
        }

        val directory = repository.loadStockDirectory()

        assertEquals(1001, directory.items.size)
        assertEquals("Товар 1001", directory.items.last().name)
    }

    @Test
    fun `этап загрузки сообщает и про остатки, и про номенклатуру`() = runTest {
        api.withByStoreRow(byStoreRow(productHref(1), storeA to 1.0))
        api.withAssortmentRow(assortmentRow(productHref(1), "Товар", "001", ""))
        val stages = mutableListOf<String>()

        repository.loadStockDirectory { stages += it }

        assertTrue(stages.any { it.contains("Остатки по складам") && it.contains("1") })
        assertTrue(stages.any { it.contains("Номенклатура") && it.contains("1") })
    }

    // ------------------------------------------------------------ поиск

    private val items = listOf(
        StockItem(href = "P1", name = "Синий карандаш", code = "001", article = "ART-1", barcodes = listOf("2000000000001"), uom = "шт"),
        StockItem(href = "P2", name = "Красный карандаш", code = "0012", article = "ART-2", barcodes = listOf("4601234567890"), uom = "шт"),
        StockItem(href = "P3", name = "Бумага А4", code = "005", article = "A4", barcodes = listOf("2000000000005"), uom = "пач"),
    )

    private val directory = StockDirectory(
        stores = listOf(StoreRef(storeA, "Склад А"), StoreRef(storeB, "Склад Б"), StoreRef(storeC, "Склад В")),
        items = items,
    )

    @Test
    fun `универсальный поиск ищет по коду, артикулу, штрихкоду и части названия`() {
        assertEquals("Бумага А4", directory.search("005").single().name)
        assertEquals("Красный карандаш", directory.search("art-2").single().name)
        assertEquals("Синий карандаш", directory.search("2000000000001").single().name)
        assertEquals(listOf("Красный карандаш", "Синий карандаш"), directory.search("карандаш").map { it.name })
        assertEquals(1, directory.search("бумага").size)
    }

    @Test
    fun `поиск не зависит от регистра и пробелов`() {
        assertEquals("Синий карандаш", directory.search("  СИНИЙ  карандаш ").first().name)
    }

    @Test
    fun `точное совпадение кода идёт раньше кода, начинающегося с той же строки`() {
        val result = directory.search("001")
        assertEquals("001", result.first().code)
        assertEquals(listOf("001", "0012"), result.map { it.code })
    }

    @Test
    fun `пустой запрос отдаёт список как есть`() {
        assertEquals(3, directory.search("").size)
    }

    @Test
    fun `поиск ограничен лимитом`() {
        assertEquals(1, directory.search("карандаш", limit = 1).size)
    }

    @Test
    fun `точное нахождение позиции - штрихкод, код, артикул, часть названия`() {
        assertEquals("P1", directory.find("2000000000001")?.href)
        assertEquals("P2", directory.find("0012")?.href)
        assertEquals("P3", directory.find("a4")?.href)
        assertEquals("P3", directory.find("бумага")?.href)
        assertNull(directory.find("не такого"))
        assertNull(directory.find(""))
    }

    @Test
    fun `пустой справочник ничего не находит`() {
        val empty = StockDirectory()
        assertFalse(empty.hasData)
        assertNull(empty.find("001"))
        assertTrue(empty.search("001").isEmpty())
    }

    // ------------------------------------------------------------ склады позиции

    private val item = StockItem(
        href = "P1",
        name = "Синий карандаш",
        code = "001",
        uom = "шт",
        stores = mapOf(storeA to 10.0, storeC to 3.0),
    )

    private fun entry(seq: Long, qty: Double, type: DocumentType = DocumentType.MOVE) = JournalEntry(
        seq = seq,
        code = "001",
        name = "Синий карандаш",
        productHref = "P1",
        quantity = qty,
        docType = type,
        uom = "шт",
    )

    @Test
    fun `склады позиции показывают остаток из отчёта`() {
        val rows = StockDirectoryQuery.storesFor(item, directory, OfflineSnapshot(), storeA, storeB)

        assertEquals(setOf(storeA, storeC, storeB), rows.map { it.href }.toSet())
        assertEquals(10.0, rows.first { it.href == storeA }.quantity, 1e-9)
        assertEquals(3.0, rows.first { it.href == storeC }.quantity, 1e-9)
        // Целевой склад в отчёте нулевой, но он есть в списке: его остаток появится после переноса.
        assertEquals(0.0, rows.first { it.href == storeB }.quantity, 1e-9)
    }

    @Test
    fun `журнал перемещения уменьшает исходный склад и увеличивает целевой`() {
        val snapshot = OfflineSnapshot(entries = listOf(entry(1, 2.0), entry(2, 1.0)))

        val rows = StockDirectoryQuery.storesFor(item, directory, snapshot, storeA, storeB)

        assertEquals(7.0, rows.first { it.href == storeA }.quantity, 1e-9)
        assertEquals(3.0, rows.first { it.href == storeB }.quantity, 1e-9)
        // Остальные склады журнал не трогает.
        assertEquals(3.0, rows.first { it.href == storeC }.quantity, 1e-9)
    }

    @Test
    fun `оприходование и списание меняют остаток исходного склада`() {
        val snapshot = OfflineSnapshot(
            entries = listOf(
                entry(1, 5.0, DocumentType.SUPPLY),
                entry(2, 4.0, DocumentType.LOSS),
            ),
        )

        val rows = StockDirectoryQuery.storesFor(item, directory, snapshot, storeA, storeB)

        assertEquals(11.0, rows.first { it.href == storeA }.quantity, 1e-9)
        assertEquals(0.0, rows.first { it.href == storeB }.quantity, 1e-9)
    }

    @Test
    fun `исходный и целевой склады идут первыми, дальше - по убыванию количества`() {
        val rows = StockDirectoryQuery.storesFor(item, directory, OfflineSnapshot(), storeA, storeB)

        assertEquals(storeA, rows[0].href)
        assertTrue(rows[0].isSource)
        assertEquals(storeB, rows[1].href)
        assertTrue(rows[1].isTarget)
        assertEquals(storeC, rows[2].href)
        assertFalse(rows[2].isSource || rows[2].isTarget)
    }

    @Test
    fun `журнал другого товара остатки не меняет`() {
        val other = StockItem(href = "P2", name = "Красный карандаш", code = "0012", stores = mapOf(storeA to 4.0))
        val snapshot = OfflineSnapshot(entries = listOf(entry(1, 2.0)))

        val rows = StockDirectoryQuery.storesFor(other, directory, snapshot, storeA, storeB)

        assertEquals(4.0, rows.first { it.href == storeA }.quantity, 1e-9)
    }

    @Test
    fun `склад сопоставляется по ссылке документа, иначе по имени из снимка`() {
        val withHref = StockDirectoryQuery.resolveStore(directory, storeC, "Склад А")
        assertEquals(storeC, withHref)
        val byName = StockDirectoryQuery.resolveStore(directory, null, "склад в")
        assertEquals(storeC, byName)
        assertNull(StockDirectoryQuery.resolveStore(directory, null, "Нет такого"))
    }

    // ------------------------------------------------------------ формат и хранилище

    @Test
    fun `справочник переживает запись и чтение`() {
        val codec = OfflineCodec(now = { 1000L })
        val original = directory.copy(items = listOf(item, StockItem(href = "P2", name = "Красный карандаш", code = "0012")))

        val restored = codec.decodeDirectory(codec.encodeDirectory(original))

        assertEquals(original.items.map { it.href }, restored.items.map { it.href })
        assertEquals(original.items[0].stores, restored.items[0].stores)
        assertEquals("Синий карандаш", restored.items[0].name)
        assertEquals("шт", restored.items[0].uom)
        assertEquals(original.stores, restored.stores)
        assertEquals(StockDirectory.SCHEMA, restored.schema)
        assertEquals(1000L, restored.savedAt)
    }

    @Test
    fun `битый или чужой файл справочника даёт пустой справочник, а не падение`() {
        val codec = OfflineCodec()

        assertFalse(codec.decodeDirectory("{не json").hasData)
        assertFalse(codec.decodeDirectory(null).hasData)
        assertFalse(codec.decodeDirectory("").hasData)
        assertFalse(codec.decodeDirectory("{\"items\": \"строка\"}").hasData)
    }

    @Test
    fun `null в полях с диска не роняет проверку и подставляется пустым`() {
        val codec = OfflineCodec()
        val raw = """{"items":[{"href":"P1","name":null,"code":null,"barcodes":null,"stores":null,"uom":null}],"stores":null}"""

        val restored = codec.decodeDirectory(raw)

        val item = restored.items.single()
        assertEquals("P1", item.href)
        assertEquals("", item.name)
        assertEquals("", item.code)
        assertTrue(item.barcodes.isEmpty())
        assertTrue(item.stores.isEmpty())
        assertEquals("product", item.metaType)
        assertTrue(restored.stores.isEmpty())
    }

    @Test
    fun `хранилище справочника сохраняет, читает и очищает`() {
        val store = StockStore(MapPrefs(), OfflineCodec(now = { 500L }))

        assertFalse(store.load().hasData)
        store.save(directory)
        assertEquals(directory.items.map { it.href }, store.load().items.map { it.href })
        store.clear()
        assertFalse(store.load().hasData)
    }
}
