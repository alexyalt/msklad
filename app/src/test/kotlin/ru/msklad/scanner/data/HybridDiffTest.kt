package ru.msklad.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Чистая арифметика сверки остатков (§8 ТЗ). Никакой сети, никакого Android — только функции.
 *
 * Термины:
 * - `base` — базовый остаток снапшота (`items`), без очереди, но с уже «запечёнными» отправками;
 * - `fresh` — остаток из отчёта `report/stock/all` на текущий момент;
 * - `before` — `base` по стороне склада.
 */
class HybridDiffTest {

    private val href = "https://api.moysklad.ru/api/remap/1.2/entity/product/aaaa"
    private val now = 1_800_000_000_000L

    private fun move(qty: Double, at: Long, confirmed: Boolean = true, type: DocumentType = DocumentType.MOVE) =
        OwnMove(productHref = href, type = type, quantity = qty, at = at, confirmed = confirmed)

    private fun diff(
        base: StockPair,
        fresh: StockPair,
        moves: List<OwnMove> = emptyList(),
        calibrating: Boolean = false,
        at: Long = now,
    ) = diffStock(
        href = href,
        name = "Товар А",
        code = "00001",
        base = base,
        fresh = fresh,
        moves = moves,
        now = at,
        sourceStoreName = "Склад А",
        targetStoreName = "Склад Б",
        calibrating = calibrating,
    )

    // §8.1
    @Test
    fun `своя операция в пределах окна 3 минут не даёт расхождения и база подтягивается`() {
        // Отправили перемещение 5 шт 1 минуту назад: база уже 95, отчёт ещё показывает 100.
        val changes = diff(
            base = StockPair(source = 95.0, target = 5.0),
            fresh = StockPair(source = 100.0, target = 0.0),
            moves = listOf(move(5.0, at = now - 60_000)),
        )
        assertTrue(changes.isEmpty())

        val updated = applyStock(
            listOf(item(source = 95.0, target = 5.0)),
            href,
            StockPair(source = 100.0, target = 0.0),
        )
        assertEquals(100.0, updated.first().sourceQty, 0.0)
        assertEquals(0.0, updated.first().targetQty, 0.0)
    }

    // §8.2
    @Test
    fun `та же операция старше окна 3 минут даёт расхождение`() {
        val changes = diff(
            base = StockPair(source = 95.0, target = 5.0),
            fresh = StockPair(source = 100.0, target = 0.0),
            moves = listOf(move(5.0, at = now - 200_000)),
        )
        // Отчёт за 3 минуты не увидел нашу строку — это расхождение выгрузки, база подтягивается.
        assertEquals(2, changes.size)
        val source = changes.first { it.side == Side.SOURCE }
        assertEquals(95.0, source.before, 0.0)
        assertEquals(100.0, source.fresh, 0.0)
        assertEquals(5.0, source.delta, 0.0)
        assertFalse(source.negative)
    }

    // §8.3
    @Test
    fun `строка с неизвестным исходом доставки не даёт расхождения ни при применении, ни без него`() {
        val unknown = move(5.0, at = now - 10_000, confirmed = false)
        // Сервер применил строку: в отчёте уже минус 5.
        assertTrue(diff(StockPair(100.0, 0.0), StockPair(95.0, 5.0), listOf(unknown)).isEmpty())
        // Сервер ещё не применил: в отчёте по-прежнему 100.
        assertTrue(diff(StockPair(100.0, 0.0), StockPair(100.0, 0.0), listOf(unknown)).isEmpty())
    }

    // §8.4
    @Test
    fun `чужая правка в минус даёт ровно одно предупреждение с верной дельтой и текстом`() {
        val changes = diff(StockPair(100.0, 0.0), StockPair(90.0, 0.0))
        assertEquals(1, changes.size)
        val line = changes.single()
        assertEquals(Side.SOURCE, line.side)
        assertEquals("Товар А", line.name)
        assertEquals("00001", line.code)
        assertEquals("Склад А", line.storeName)
        assertEquals(-10.0, line.delta, 0.0)
        assertTrue(line.negative)
        assertEquals("\u221210", signText(line.delta))

        val groups = groupDrift(changes)
        assertEquals(1, groups.size)
        assertEquals(AlertLevel.WARN, groups.single().level)
        assertTrue(groups.single().sound)
    }

    // §8.5
    @Test
    fun `чужая правка в плюс даёт одно INFO без звука`() {
        val changes = diff(StockPair(100.0, 0.0), StockPair(107.5, 0.0))
        assertEquals(1, changes.size)
        assertEquals(7.5, changes.single().delta, 0.0)
        assertFalse(changes.single().negative)

        val groups = groupDrift(changes)
        assertEquals(1, groups.size)
        assertEquals(AlertLevel.INFO, groups.single().level)
        assertFalse(groups.single().sound)
        assertEquals("+7.5", signText(changes.single().delta))
    }

    // §8.6
    @Test
    fun `первый цикл калибровки подтягивает базу и не поднимает предупреждений`() {
        val changes = diff(
            base = StockPair(source = 40.0, target = 0.0),
            fresh = StockPair(source = 100.0, target = 0.0),
            calibrating = true,
        )
        assertTrue(changes.isEmpty())

        val updated = applyStock(
            listOf(item(source = 40.0, target = 0.0)),
            href,
            StockPair(source = 100.0, target = 0.0),
        )
        assertEquals(100.0, updated.first().sourceQty, 0.0)
    }

    // §8.7
    @Test
    fun `очередь сама по себе не даёт расхождений ни при каком числе сканов`() {
        // 100 сканов по одному товару лежат в очереди: база их не видит, отчёт тоже — расхождения нет.
        val pending = (1..100).map {
            PendingLine(DocumentType.MOVE, href, "00001", "Товар А", 1.0, "шт")
        }
        assertEquals(100, pending.size)
        assertTrue(diff(StockPair(100.0, 0.0), StockPair(100.0, 0.0)).isEmpty())

        // Все 100 ушли и «запеклись» в базу в пределах окна: отчёт ещё показывает старый остаток.
        val baked = (1..100).map { move(1.0, at = now - 30_000) }
        assertTrue(
            diff(
                base = StockPair(source = 0.0, target = 100.0),
                fresh = StockPair(source = 100.0, target = 0.0),
                moves = baked,
            ).isEmpty()
        )
    }

    @Test
    fun `приход и списание учитываются со своим знаком`() {
        // Приход 3 шт 1 минуту назад: база 103, отчёт 100.
        assertTrue(
            diff(
                base = StockPair(103.0, 0.0),
                fresh = StockPair(100.0, 0.0),
                moves = listOf(move(3.0, at = now - 60_000, type = DocumentType.SUPPLY)),
            ).isEmpty()
        )
        // Списание 3 шт: база 97, отчёт 100.
        assertTrue(
            diff(
                base = StockPair(97.0, 0.0),
                fresh = StockPair(100.0, 0.0),
                moves = listOf(move(-3.0, at = now - 60_000, type = DocumentType.SUPPLY)),
            ).isEmpty()
        )
        assertTrue(
            diff(
                base = StockPair(97.0, 0.0),
                fresh = StockPair(100.0, 0.0),
                moves = listOf(move(3.0, at = now - 60_000, type = DocumentType.LOSS)),
            ).isEmpty()
        )
    }

    @Test
    fun `допуск сравнения прощает дробный шум отчёта`() {
        val changes = diff(StockPair(100.0, 0.0), StockPair(100.0000004, 0.0))
        assertTrue(changes.isEmpty())
    }

    @Test
    fun `плюс и минус по разным складам попадают в две разные группы`() {
        val changes = diff(
            base = StockPair(100.0, 10.0),
            fresh = StockPair(90.0, 15.0),
        )
        assertEquals(2, changes.size)
        val groups = groupDrift(changes)
        assertEquals(2, groups.size)
        assertEquals(AlertLevel.WARN, groups[0].level)
        assertEquals(Side.SOURCE, groups[0].lines.single().side)
        assertEquals(AlertLevel.INFO, groups[1].level)
        assertEquals(Side.TARGET, groups[1].lines.single().side)
    }

    @Test
    fun `applyStock не трогает товары, которых нет в снапшоте`() {
        val other = item(source = 5.0, target = 0.0, href = "https://api.moysklad.ru/api/remap/1.2/entity/product/zzzz")
        val result = applyStock(listOf(other), href, StockPair(100.0, 0.0))
        assertEquals(1, result.size)
        assertEquals(5.0, result.first().sourceQty, 0.0)
    }

    private fun item(
        source: Double,
        target: Double,
        href: String = this.href,
    ) = OfflineItem(
        href = href,
        name = "Товар А",
        code = "00001",
        article = "",
        barcode = "2000000000001",
        uom = "шт",
        sourceQty = source,
        targetQty = target,
    )
}
