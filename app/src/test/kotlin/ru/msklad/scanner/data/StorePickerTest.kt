package ru.msklad.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Окно «позиции склада» и запрет уводить со склада больше, чем там есть.
 *
 * Обе вещи считаются по живому остатку (база плюс журнал), поэтому проверяются вместе:
 * список показывает то же число, в которое упирается ввод количества.
 */
class StorePickerTest {

    private fun item(
        href: String,
        name: String,
        code: String = "",
        article: String = "",
        barcodes: List<String> = emptyList(),
        sourceQty: Double = 0.0,
        targetQty: Double = 0.0,
        uom: String = "шт",
    ) = OfflineItem(
        href = href,
        name = name,
        code = code,
        article = article,
        barcodes = barcodes,
        uom = uom,
        sourceQty = sourceQty,
        targetQty = targetQty,
    )

    private fun move(href: String, quantity: Double, seq: Long = 1L) = JournalEntry(
        seq = seq,
        productHref = href,
        quantity = quantity,
        docType = DocumentType.MOVE,
    )

    // ------------------------------------------------------------- список склада

    @Test
    fun `в список склада попадают только позиции с остатком`() {
        val snapshot = OfflineSnapshot(
            items = listOf(
                item("p1", "Карандаш", sourceQty = 5.0),
                item("p2", "Ластик", sourceQty = 0.0),
                item("p3", "Тетрадь", sourceQty = 3.0),
            )
        )
        val names = StorePicker.items(snapshot, onTarget = false).map { it.name }
        assertEquals(listOf("Карандаш", "Тетрадь"), names)
    }

    @Test
    fun `живой остаток вычитает то, что уже в журнале`() {
        val snapshot = OfflineSnapshot(
            items = listOf(
                item("p1", "Карандаш", sourceQty = 5.0),
                item("p2", "Ластик", sourceQty = 2.0),
            ),
            entries = listOf(move("p1", 5.0, seq = 1L)),
        )
        // Карандаш уведён целиком — в списке остаётся только ластик.
        assertEquals(listOf("Ластик"), StorePicker.items(snapshot, onTarget = false).map { it.name })
    }

    @Test
    fun `отрицательный остаток в список не попадает`() {
        val snapshot = OfflineSnapshot(
            items = listOf(item("p1", "Карандаш", sourceQty = 1.0)),
            entries = listOf(move("p1", 3.0)),
        )
        assertTrue(StorePicker.items(snapshot, onTarget = false).isEmpty())
    }

    @Test
    fun `список получателя считается по целевому складу`() {
        val snapshot = OfflineSnapshot(
            items = listOf(
                item("p1", "Карандаш", sourceQty = 5.0, targetQty = 0.0),
                item("p2", "Ластик", sourceQty = 0.0, targetQty = 2.0),
            )
        )
        assertEquals(listOf("Ластик"), StorePicker.items(snapshot, onTarget = true).map { it.name })
        assertEquals(listOf("Карандаш"), StorePicker.items(snapshot, onTarget = false).map { it.name })
    }

    @Test
    fun `список отсортирован по названию без учёта регистра`() {
        val snapshot = OfflineSnapshot(
            items = listOf(
                item("p1", "яблоко", sourceQty = 1.0),
                item("p2", "Арбуз", sourceQty = 1.0),
                item("p3", "банан", sourceQty = 1.0),
            )
        )
        assertEquals(
            listOf("Арбуз", "банан", "яблоко"),
            StorePicker.items(snapshot, onTarget = false).map { it.name },
        )
    }

    // ------------------------------------------------------------- поиск

    private val all = listOf(
        item("p1", "Карандаш синий", code = "4600001", article = "KAR-1", barcodes = listOf("2000001")),
        item("p2", "Ручка шариковая", code = "4600002"),
        item("p3", "Тетрадь 48 листов", code = "4600003"),
    )

    @Test
    fun `пустой ввод оставляет весь список`() {
        assertEquals(3, StorePicker.filter(all, "").size)
        assertEquals(3, StorePicker.filter(all, "   ").size)
    }

    @Test
    fun `поиск по любой части названия`() {
        assertEquals(listOf("Карандаш синий"), StorePicker.filter(all, "рандаш").map { it.name })
        assertEquals(listOf("Тетрадь 48 листов"), StorePicker.filter(all, "тетрад").map { it.name })
    }

    @Test
    fun `поиск не зависит от регистра`() {
        assertEquals(listOf("Ручка шариковая"), StorePicker.filter(all, "РУЧКА").map { it.name })
    }

    @Test
    fun `пробелы в запросе не мешают`() {
        // Сканер и буфер обмена любят лишние пробелы, а название в базе — с ними.
        assertEquals(listOf("Карандаш синий"), StorePicker.filter(all, "карандашсиний").map { it.name })
    }

    @Test
    fun `поиск по коду и по его части`() {
        assertEquals(listOf("Ручка шариковая"), StorePicker.filter(all, "4600002").map { it.name })
        assertEquals(3, StorePicker.filter(all, "460000").size)
    }

    @Test
    fun `поиск по артикулу и штрихкоду`() {
        assertEquals(listOf("Карандаш синий"), StorePicker.filter(all, "kar-1").map { it.name })
        assertEquals(listOf("Карандаш синий"), StorePicker.filter(all, "2000001").map { it.name })
    }

    @Test
    fun `несовпадающий запрос даёт пустой список`() {
        assertTrue(StorePicker.filter(all, "бетономешалка").isEmpty())
    }

    // ------------------------------------------------------------- остаток склада

    @Test
    fun `нельзя увести больше остатка источника`() {
        val snapshot = OfflineSnapshot(items = listOf(item("p1", "Карандаш", sourceQty = 5.0)))
        assertFalse(StockGuard.exceeds(snapshot, "p1", 5.0))
        assertFalse(StockGuard.exceeds(snapshot, "p1", 4.5))
        assertTrue(StockGuard.exceeds(snapshot, "p1", 5.5))
        assertTrue(StockGuard.exceeds(snapshot, "p1", 6.0))
    }

    @Test
    fun `каждая строка журнала уменьшает доступное количество`() {
        val snapshot = OfflineSnapshot(
            items = listOf(item("p1", "Карандаш", sourceQty = 5.0)),
            entries = listOf(move("p1", 4.0)),
        )
        assertEquals(1.0, StockGuard.available(snapshot, "p1"), 1e-9)
        assertTrue(StockGuard.exceeds(snapshot, "p1", 2.0))
        assertFalse(StockGuard.exceeds(snapshot, "p1", 1.0))
    }

    @Test
    fun `товара вне базы доступно ноль`() {
        val snapshot = OfflineSnapshot()
        assertEquals(0.0, StockGuard.available(snapshot, "нет-такого"), 1e-9)
        assertTrue(StockGuard.exceeds(snapshot, "нет-такого", 1.0))
    }

    @Test
    fun `предел строки журнала возвращает её собственное количество`() {
        val snapshot = OfflineSnapshot(
            items = listOf(item("p1", "Карандаш", sourceQty = 5.0)),
            entries = listOf(move("p1", 5.0)),
        )
        // Пять уже стоят в строке, свободных нет — увеличить строку некуда.
        assertEquals(5.0, StockGuard.limit(snapshot, "p1", 5.0), 1e-9)

        val partial = OfflineSnapshot(
            items = listOf(item("p1", "Карандаш", sourceQty = 5.0)),
            entries = listOf(move("p1", 2.0)),
        )
        // Две в строке, три свободны — итого предел пять.
        assertEquals(5.0, StockGuard.limit(partial, "p1", 2.0), 1e-9)
    }

    // ------------------------------------------------------------- фильтр по ячейке (1.16.0)

    private fun cellItem(href: String, name: String, cells: Map<String, Double>) = OfflineItem(
        href = href,
        name = name,
        uom = "шт",
        sourceQty = cells.values.sum(),
        sourceCells = cells,
    )

    private val slots = listOf(
        SlotRef("slot-1", "store-a", "Я-1"),
        SlotRef("slot-2", "store-a", "Я-2"),
        SlotRef("slot-3", "store-a", "Я-3"),
    )

    @Test
    fun `ячейки склада собираются по позициям с остатком и сортируются по имени`() {
        val snapshot = OfflineSnapshot(
            items = listOf(
                cellItem("p1", "Товар 1", mapOf("slot-2" to 5.0, "slot-1" to 3.0)),
                cellItem("p2", "Товар 2", mapOf("slot-3" to 0.0, "slot-1" to 2.0)),
            ),
            slots = slots,
        )
        assertEquals(listOf("Я-1", "Я-2"), StorePicker.cells(snapshot, onTarget = false).map { it.name })
        assertTrue(StorePicker.cells(snapshot, onTarget = true).isEmpty())
    }

    @Test
    fun `фильтр по ячейке оставляет только позиции с остатком в ней`() {
        val snapshot = OfflineSnapshot(
            items = listOf(
                cellItem("p1", "Товар 1", mapOf("slot-2" to 5.0, "slot-1" to 3.0)),
                cellItem("p2", "Товар 2", mapOf("slot-1" to 2.0)),
            ),
            slots = slots,
        )
        val byCell = StorePicker.filterByCell(StorePicker.items(snapshot, onTarget = false), onTarget = false, slotId = "slot-2")
        assertEquals(listOf("Товар 1"), byCell.map { it.name })
        // Пустая ячейка фильтра — список как есть; пустой выбор ячейки — тоже.
        assertEquals(2, StorePicker.filterByCell(StorePicker.items(snapshot, onTarget = false), false, "").size)
        assertTrue(StorePicker.filterByCell(StorePicker.items(snapshot, onTarget = false), false, "slot-3").isEmpty())
    }

    @Test
    fun `фильтр по ячейке и поиск по тексту складываются`() {
        val items = listOf(
            cellItem("p1", "Карандаш синий", mapOf("slot-1" to 3.0)),
            cellItem("p2", "Ручка шариковая", mapOf("slot-1" to 2.0)),
            cellItem("p3", "Тетрадь", mapOf("slot-2" to 1.0)),
        )
        val byCell = StorePicker.filterByCell(items, onTarget = false, slotId = "slot-1")
        assertEquals(listOf("Карандаш синий"), StorePicker.filter(byCell, "каранд").map { it.name })
    }
}
