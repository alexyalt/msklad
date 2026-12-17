package ru.msklad.scanner.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.msklad.scanner.testing.FakeMoySkladApi
import ru.msklad.scanner.testing.MapPrefs

/**
 * Тяжёлый справочник 1.11.0 «остатки по складам + вся номенклатура»: поиск, склады позиции с живым
 * остатком исходного и целевого склада, загрузка через API и хранение на диске.
 *
 * Отдельный от снимка двух складов: тот лёгкий и грузится часто, этот — только по кнопке в настройках.
 */
class StockDirectoryTest {

    private val api = "https://api.moysklad.ru/api/remap/1.2"

    private fun storeHref(id: String) = "$api/entity/store/$id"
    private fun productHref(id: String) = "$api/entity/product/$id"

    private fun item(
        href: String,
        name: String = "",
        code: String = "",
        article: String = "",
        barcodes: List<String> = emptyList(),
        stores: Map<String, Double> = emptyMap(),
    ) = StockItem(
        href = href,
        name = name,
        code = code,
        article = article,
        barcodes = barcodes,
        stores = stores,
    )

    private fun dir(vararg items: StockItem, stores: List<StoreRef> = emptyList()) =
        StockDirectory(stores = stores, items = items.toList())

    private fun move(href: String, quantity: Double, seq: Long = 1L) = JournalEntry(
        seq = seq,
        productHref = href,
        quantity = quantity,
        docType = DocumentType.MOVE,
    )

    private fun supply(href: String, quantity: Double, seq: Long = 1L) = JournalEntry(
        seq = seq,
        productHref = href,
        quantity = quantity,
        docType = DocumentType.SUPPLY,
    )

    private fun loss(href: String, quantity: Double, seq: Long = 1L) = JournalEntry(
        seq = seq,
        productHref = href,
        quantity = quantity,
        docType = DocumentType.LOSS,
    )

    // ------------------------------------------------------------ поиск

    @Test
    fun `поиск находит позицию по коду, артикулу, штрихкоду и части названия`() {
        val pencil = item(productHref("p1"), name = "Карандаш синий", code = "00001", article = "A-1", barcodes = listOf("1234567890123"))
        val pen = item(productHref("p2"), name = "Ручка", code = "00002", article = "B-2", barcodes = listOf("2000000000002"))
        val directory = dir(pencil, pen)

        assertEquals(listOf(pencil), directory.search("00001"))
        assertEquals(listOf(pencil), directory.search("a-1"))
        assertEquals(listOf(pencil), directory.search("1234567890123"))
        assertEquals(listOf(pen), directory.search("ручк"))
        assertEquals(listOf(pencil), directory.search("СИНИЙ карандаш"))
        assertTrue(directory.search("нет-такого").isEmpty())
    }

    @Test
    fun `поиск ставит точное совпадение кода выше вхождения в названии`() {
        val byName = item(productHref("p1"), name = "00001 набор", code = "77777")
        val byCode = item(productHref("p2"), name = "Набор", code = "00001")
        val directory = dir(byName, byCode)

        val found = directory.search("00001")
        assertEquals(byCode, found.first())
        assertEquals(2, found.size)
    }

    @Test
    fun `поиск без запроса отдаёт первые позиции списка`() {
        val first = item(productHref("p1"), name = "Первый", code = "1")
        val second = item(productHref("p2"), name = "Второй", code = "2")
        val directory = dir(first, second)

        assertEquals(listOf(first, second), directory.search(""))
    }

    @Test
    fun `find ищет по штрихкоду раньше кода и возвращает null на пустой запрос`() {
        val item = item(productHref("p1"), name = "Товар", code = "123", article = "art", barcodes = listOf("4607000000001"))
        val directory = dir(item)

        assertEquals(item, directory.find("4607000000001"))
        assertEquals(item, directory.find("123"))
        assertEquals(item, directory.find("ART"))
        assertEquals(item, directory.find("ТОВАР"))
        assertNull(directory.find(""))
        assertNull(directory.find("   "))
        assertNull(directory.find("неизвестный"))
    }

    @Test
    fun `find по имени сначала ищет точное совпадение названия`() {
        val short = item(productHref("p1"), name = "Ручка", code = "1")
        val long = item(productHref("p2"), name = "Ручка синяя", code = "2")
        val directory = dir(long, short)

        assertEquals(short, directory.find("Ручка"))
        assertEquals(long, directory.find("ручка синяя"))
    }

    // ------------------------------------------------------------ склады позиции

    @Test
    fun `склады позиции показывают живой остаток исходного и целевого склада`() {
        val product = item(
            productHref("p1"),
            name = "Карандаш",
            stores = mapOf(storeHref("s1") to 10.0, storeHref("s2") to 4.0, storeHref("s3") to 7.0),
        )
        val directory = dir(
            product,
            stores = listOf(
                StoreRef(storeHref("s1"), "Основной"),
                StoreRef(storeHref("s2"), "Магазин"),
                StoreRef(storeHref("s3"), "Дальний"),
            ),
        )
        val snapshot = OfflineSnapshot(
            entries = listOf(move(productHref("p1"), 3.0, seq = 1L), move(productHref("p1"), 2.0, seq = 2L)),
        )

        val lines = StockDirectoryQuery.storesFor(
            item = product,
            directory = directory,
            snapshot = snapshot,
            sourceHref = storeHref("s1"),
            targetHref = storeHref("s2"),
        )

        assertEquals(3, lines.size)
        assertEquals(storeHref("s1"), lines[0].href)
        assertEquals(5.0, lines[0].quantity, 1e-9)
        assertTrue(lines[0].isSource)
        assertEquals("Основной", lines[0].name)

        assertEquals(storeHref("s2"), lines[1].href)
        assertEquals(9.0, lines[1].quantity, 1e-9)
        assertTrue(lines[1].isTarget)

        assertEquals(storeHref("s3"), lines[2].href)
        assertEquals(7.0, lines[2].quantity, 1e-9)
        assertFalse(lines[2].isSource)
        assertFalse(lines[2].isTarget)
    }

    @Test
    fun `оприходование и списание меняют только исходный склад`() {
        val product = item(productHref("p1"), stores = mapOf(storeHref("s1") to 10.0, storeHref("s2") to 4.0))
        val directory = dir(
            product,
            stores = listOf(StoreRef(storeHref("s1"), "Основной"), StoreRef(storeHref("s2"), "Магазин")),
        )
        val snapshot = OfflineSnapshot(
            entries = listOf(supply(productHref("p1"), 5.0, seq = 1L), loss(productHref("p1"), 3.0, seq = 2L)),
        )

        val lines = StockDirectoryQuery.storesFor(
            item = product,
            directory = directory,
            snapshot = snapshot,
            sourceHref = storeHref("s1"),
            targetHref = storeHref("s2"),
        )

        assertEquals(12.0, lines.first { it.href == storeHref("s1") }.quantity, 1e-9)
        assertEquals(4.0, lines.first { it.href == storeHref("s2") }.quantity, 1e-9)
    }

    @Test
    fun `исходный и целевой склад видны даже если остаток по ним нулевой`() {
        val product = item(productHref("p1"), stores = mapOf(storeHref("s3") to 2.0))
        val directory = dir(
            product,
            stores = listOf(
                StoreRef(storeHref("s1"), "Основной"),
                StoreRef(storeHref("s2"), "Магазин"),
                StoreRef(storeHref("s3"), "Дальний"),
            ),
        )
        val snapshot = OfflineSnapshot(entries = listOf(move(productHref("p1"), 1.0)))

        val lines = StockDirectoryQuery.storesFor(
            item = product,
            directory = directory,
            snapshot = snapshot,
            sourceHref = storeHref("s1"),
            targetHref = storeHref("s2"),
        )

        val source = lines.first { it.href == storeHref("s1") }
        val target = lines.first { it.href == storeHref("s2") }
        assertEquals(-1.0, source.quantity, 1e-9)
        assertTrue(source.isSource)
        assertEquals(1.0, target.quantity, 1e-9)
        assertTrue(target.isTarget)
        assertEquals(listOf(storeHref("s1"), storeHref("s2"), storeHref("s3")), lines.map { it.href })
    }

    @Test
    fun `склады другого товара не показываются и журнал по нему не применяется`() {
        val product = item(productHref("p1"), stores = mapOf(storeHref("s1") to 2.0))
        val directory = dir(product, stores = listOf(StoreRef(storeHref("s1"), "Основной"), StoreRef(storeHref("s2"), "Магазин")))
        val snapshot = OfflineSnapshot(entries = listOf(move(productHref("p2"), 5.0)))

        val lines = StockDirectoryQuery.storesFor(
            item = product,
            directory = directory,
            snapshot = snapshot,
            sourceHref = storeHref("s1"),
            targetHref = storeHref("s2"),
        )

        assertEquals(2.0, lines.first { it.href == storeHref("s1") }.quantity, 1e-9)
    }

    @Test
    fun `склад сопоставляется по ссылке, а без ссылки — по имени из снимка`() {
        val directory = dir(
            stores = listOf(StoreRef(storeHref("s1"), "Основной"), StoreRef(storeHref("s2"), "Магазин")),
        )
        assertEquals(storeHref("s1"), StockDirectoryQuery.resolveStore(directory, storeHref("s1"), "что-то"))
        assertEquals(storeHref("s2"), StockDirectoryQuery.resolveStore(directory, null, "магазин"))
        assertNull(StockDirectoryQuery.resolveStore(directory, storeHref("s3"), "нет такого"))
    }

    // ------------------------------------------------------------ хранение

    @Test
    fun `справочник переживает сохранение и чтение`() {
        val prefs = MapPrefs()
        val store = StockStore(prefs)
        val directory = StockDirectory(
            stores = listOf(StoreRef(storeHref("s1"), "Основной")),
            items = listOf(
                item(
                    productHref("p1"),
                    name = "Карандаш",
                    code = "00001",
                    article = "A-1",
                    barcodes = listOf("1234567890123"),
                    stores = mapOf(storeHref("s1") to 5.5),
                )
            ),
        )

        store.save(directory)
        val loaded = store.load()

        assertEquals(1, loaded.stores.size)
        assertEquals("Основной", loaded.storeName(storeHref("s1")))
        assertEquals(1, loaded.items.size)
        val loadedItem = loaded.items.single()
        assertEquals("Карандаш", loadedItem.name)
        assertEquals("00001", loadedItem.code)
        assertEquals("A-1", loadedItem.article)
        assertEquals(listOf("1234567890123"), loadedItem.barcodes)
        assertEquals(5.5, loadedItem.stores.getValue(storeHref("s1")), 1e-9)
    }

    @Test
    fun `битые и чужие данные на диске дают пустой справочник`() {
        val prefs = MapPrefs()
        prefs.putString("directory", "{не json")
        assertFalse(StockStore(prefs).load().hasData)

        prefs.putString("directory", """{"schema":${StockDirectory.SCHEMA},"items":[{"href":""},{"href":"x"}]}""")
        val loaded = StockStore(prefs).load()
        assertEquals(1, loaded.items.size)
        assertEquals("x", loaded.items.single().href)
        assertTrue(loaded.items.single().stores.isEmpty())

        // Старый формат (schema 1, со складами-родителями) не читаем: справочник перекачается заново.
        prefs.putString("directory", """{"schema":1,"items":[{"href":"x"}]}""")
        assertFalse(StockStore(prefs).load().hasData)
    }

    @Test
    fun `очистка справочника убирает его с диска`() {
        val prefs = MapPrefs()
        val store = StockStore(prefs)
        store.save(StockDirectory(items = listOf(item(productHref("p1"), name = "Карандаш"))))
        assertTrue(store.load().hasData)
        store.clear()
        assertFalse(store.load().hasData)
    }

    // ------------------------------------------------------------ загрузка

    /** Строка отчёта `report/stock/all` с фильтром `store=...`: позиция и её остаток на этом складе. */
    private fun stockRow(href: String, qty: Double, type: String = "product"): JsonObject =
        JsonObject().apply {
            add("meta", JsonObject().apply {
                addProperty("href", href)
                addProperty("type", type)
                addProperty("mediaType", "application/json")
            })
            addProperty("stock", qty)
        }

    private fun assortmentRow(
        href: String,
        name: String,
        code: String = "",
        article: String = "",
        barcodes: List<String> = emptyList(),
        type: String = "product",
    ): JsonObject = JsonObject().apply {
        add("meta", JsonObject().apply {
            addProperty("href", href)
            addProperty("type", type)
        })
        addProperty("name", name)
        addProperty("code", code)
        addProperty("article", article)
        add("uom", JsonObject().apply { addProperty("name", "шт") })
        add("barcodes", JsonArray().apply {
            for (barcode in barcodes) {
                add(JsonObject().apply { addProperty("ean13", barcode) })
            }
        })
    }

    @Test
    fun `загрузка склеивает отчёт по складам и номенклатуру`() = runTest {
        val api = FakeMoySkladApi()
            .withStore(storeHref("s1"), "Склад 1")
            .withStore(storeHref("s2"), "Склад 2")
            .withStore(storeHref("s3"), "Склад 3")
            .withStockRow(storeHref("s1"), stockRow(productHref("p1"), 5.0))
            .withStockRow(storeHref("s3"), stockRow(productHref("p1"), 2.5))
            .withAssortmentRow(
                assortmentRow(productHref("p1"), name = "Карандаш", code = "00001", article = "A-1", barcodes = listOf("1234567890123"))
            )
            .withAssortmentRow(
                assortmentRow(productHref("p2"), name = "Служебная позиция без остатка", code = "00002", article = "A-2")
            )

        val directory = DocumentRepository(api).loadStockDirectory()

        assertEquals(2, directory.items.size)
        val pencil = directory.items.first { it.href == productHref("p1") }
        assertEquals("Карандаш", pencil.name)
        assertEquals("00001", pencil.code)
        assertEquals("A-1", pencil.article)
        assertEquals(listOf("1234567890123"), pencil.barcodes)
        assertEquals("шт", pencil.uom)
        assertEquals(mapOf(storeHref("s1") to 5.0, storeHref("s3") to 2.5), pencil.stores)
        assertFalse(pencil.stores.containsKey(storeHref("s2")))

        val service = directory.items.first { it.href == productHref("p2") }
        assertTrue(service.stores.isEmpty())

        // Словарь складов — все склады из entity/store, даже если у этого товара на них ноль.
        assertEquals(3, directory.stores.size)
        assertNotNull(directory.stores.firstOrNull { it.href == storeHref("s1") })
        assertNotNull(directory.stores.firstOrNull { it.href == storeHref("s2") })
        assertNotNull(directory.stores.firstOrNull { it.href == storeHref("s3") })
    }

    @Test
    fun `загрузка читает больше тысячи позиций постранично`() = runTest {
        val api = FakeMoySkladApi()
        for (n in 1..1001) {
            api.withAssortmentRow(
                assortmentRow(productHref("p$n"), name = "Товар $n", code = "%05d".format(n))
            )
        }
        api.withStore(storeHref("s1"), "Склад 1")
        api.withStockRow(storeHref("s1"), stockRow(productHref("p1"), 1.0))

        val directory = DocumentRepository(api).loadStockDirectory()

        assertEquals(1001, directory.items.size)
        assertEquals("Товар 1001", directory.items.first { it.href == productHref("p1001") }.name)
        assertEquals(1.0, directory.items.first { it.href == productHref("p1") }.stores.getValue(storeHref("s1")), 1e-9)
    }

    @Test
    fun `отрицательный остаток не попадает в карточку товара`() = runTest {
        val api = FakeMoySkladApi()
            .withStore(storeHref("s1"), "Склад 1")
            .withStore(storeHref("s2"), "Склад 2")
            .withStockRow(storeHref("s1"), stockRow(productHref("p1"), 4.0))
            .withStockRow(storeHref("s2"), stockRow(productHref("p1"), -2.0))
            .withAssortmentRow(assortmentRow(productHref("p1"), name = "Карандаш", code = "00001"))

        val directory = DocumentRepository(api).loadStockDirectory()

        val stores = directory.items.single().stores
        assertEquals(4.0, stores.getValue(storeHref("s1")), 1e-9)
        assertFalse(stores.containsKey(storeHref("s2")))
    }

    @Test
    fun `нулевой остаток товара не попадает в его карточку`() = runTest {
        val api = FakeMoySkladApi()
            .withStore(storeHref("s1"), "Склад 1")
            .withStockRow(storeHref("s1"), stockRow(productHref("p1"), 0.0))
            .withAssortmentRow(assortmentRow(productHref("p1"), name = "Карандаш", code = "00001"))

        val directory = DocumentRepository(api).loadStockDirectory()

        assertTrue(directory.items.single().stores.isEmpty())
        assertEquals(listOf(storeHref("s1")), directory.stores.map { it.href })
    }

    @Test
    fun `архивный склад в справочник не попадает`() = runTest {
        val api = FakeMoySkladApi()
            .withStore(storeHref("s1"), "Склад 1")
            .withStore(storeHref("s2"), "Старый склад", archived = true)
            .withStockRow(storeHref("s1"), stockRow(productHref("p1"), 1.0))
            .withAssortmentRow(assortmentRow(productHref("p1"), name = "Карандаш", code = "00001"))

        val directory = DocumentRepository(api).loadStockDirectory()

        assertEquals(listOf(storeHref("s1")), directory.stores.map { it.href })
    }

    @Test
    fun `загрузка повторяет страницу остатков после обрыва связи`() = runTest {
        val api = FakeMoySkladApi()
            .withStore(storeHref("s1"), "Склад 1")
            .withStockRow(storeHref("s1"), stockRow(productHref("p1"), 3.0))
            .withAssortmentRow(assortmentRow(productHref("p1"), name = "Карандаш", code = "00001"))
        api.stockIoFailures = 2

        val directory = DocumentRepository(api).loadStockDirectory()

        assertEquals(3.0, directory.items.single().stores.getValue(storeHref("s1")), 1e-9)
        assertEquals(0, api.stockIoFailures)
    }

    @Test
    fun `склады-родители в справочник не попадают — только нижний уровень иерархии`() = runTest {
        val api = FakeMoySkladApi()
            .withStore(storeHref("s1"), "1")
            .withStore(storeHref("s10"), "10", parent = storeHref("s1"))
            .withStore(storeHref("s100"), "100", parent = storeHref("s10"))
            .withStore(storeHref("s2"), "Основной склад")
            // Отчёт по родителям тоже возвращает остаток (он там суммарный) — эти строки брать нельзя.
            .withStockRow(storeHref("s1"), stockRow(productHref("p1"), 7.0))
            .withStockRow(storeHref("s10"), stockRow(productHref("p1"), 7.0))
            .withStockRow(storeHref("s100"), stockRow(productHref("p1"), 7.0))
            .withStockRow(storeHref("s2"), stockRow(productHref("p1"), 2.0))
            .withAssortmentRow(assortmentRow(productHref("p1"), name = "Товар", code = "T1"))

        val directory = DocumentRepository(api).loadStockDirectory()

        assertEquals(
            setOf(storeHref("s100"), storeHref("s2")),
            directory.stores.map { it.href }.toSet(),
        )
        val item = directory.items.first { it.href == productHref("p1") }
        assertEquals(mapOf(storeHref("s100") to 7.0, storeHref("s2") to 2.0), item.stores)
        assertFalse(item.stores.containsKey(storeHref("s1")))
        assertFalse(item.stores.containsKey(storeHref("s10")))
    }

}
