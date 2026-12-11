package ru.msklad.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Добавки снапшота для гибрида (1.8.0): [OfflineSnapshot.availableExcluding] и [OfflineSnapshot.withStock].
 *
 * Обе функции — про одно и то же число: сколько товара на складе-источнике на самом деле.
 * Первая отвечает «сколько было до этой строки» (метка исхода доставки, проверка перед отправкой),
 * вторая — «сколько сейчас на сервере» (сверка). Очередь при этом не теряется и не удваивается.
 */
class HybridSnapshotTest {

    private val productHref = "https://api.moysklad.ru/api/remap/1.2/entity/product/aaaa"
    private val otherHref = "https://api.moysklad.ru/api/remap/1.2/entity/product/bbbb"

    private fun item(href: String, sourceQty: Double, targetQty: Double = 0.0) = OfflineItem(
        href = href,
        name = "Товар",
        code = "00001",
        article = "",
        barcode = "",
        uom = "шт",
        sourceQty = sourceQty,
        targetQty = targetQty,
    )

    private fun line(
        type: DocumentType = DocumentType.MOVE,
        href: String = productHref,
        quantity: Double,
        delivery: Delivery? = null,
    ) = PendingLine(
        type = type,
        productHref = href,
        code = "00001",
        name = "Товар",
        quantity = quantity,
        uom = "шт",
        delivery = delivery,
    )

    private fun snapshot(
        sourceQty: Double = 10.0,
        pending: List<PendingLine> = emptyList(),
    ) = OfflineSnapshot(
        items = listOf(item(productHref, sourceQty), item(otherHref, 5.0)),
        pending = pending,
    )

    @Test
    fun `живой остаток без строки очереди - это остаток до самой строки`() {
        val move = line(quantity = 3.0)
        val snapshot = snapshot(sourceQty = 10.0, pending = listOf(move))

        // Живой остаток уже уменьшен строкой: 10 − 3 = 7.
        assertEquals(7.0, snapshot.available(productHref), 1e-9)
        // А «до строки» — исходные 10, иначе строка сравнивалась бы сама с собой.
        assertEquals(10.0, snapshot.availableExcluding(move), 1e-9)
    }

    @Test
    fun `своя строка вычитается только одна - чужие строки остаются в остатке`() {
        val first = line(quantity = 3.0)
        val second = line(quantity = 4.0)
        val snapshot = snapshot(sourceQty = 10.0, pending = listOf(first, second))

        assertEquals(3.0, snapshot.available(productHref), 1e-9)
        assertEquals(6.0, snapshot.availableExcluding(first), 1e-9)
        assertEquals(7.0, snapshot.availableExcluding(second), 1e-9)
    }

    @Test
    fun `приход и списание считаются по знаку эффекта`() {
        val supply = line(type = DocumentType.SUPPLY, quantity = 5.0)
        val loss = line(type = DocumentType.LOSS, quantity = 2.0)

        assertEquals(10.0, snapshot(pending = listOf(supply)).availableExcluding(supply), 1e-9)
        assertEquals(10.0, snapshot(pending = listOf(loss)).availableExcluding(loss), 1e-9)
    }

    @Test
    fun `товара нет в снимке - вычитать нечего и придумывать остаток нельзя`() {
        val stranger = line(href = "https://api.moysklad.ru/api/remap/1.2/entity/product/cccc", quantity = 2.0)

        // Ни товара, ни строки в снимке нет: живого остатка тоже нет, и «до строки» — тот же ноль,
        // а не выдуманные +2.
        assertEquals(0.0, snapshot().available(stranger.productHref), 1e-9)
        assertEquals(0.0, snapshot().availableExcluding(stranger), 1e-9)
    }

    @Test
    fun `строка с устаревшим количеством вычитается ровно на свой вклад в очереди`() {
        val merged = line(quantity = 3.0)
        val stale = line(quantity = 1.0)
        val snapshot = snapshot(sourceQty = 10.0, pending = listOf(merged))

        // В очереди уже 3 (строки свёрнуты), ссылка на строку помнит 1: живые остатки считаются
        // по очереди, значит и вычитать нужно 3, иначе остаток «до строки» уедет.
        assertEquals(10.0, snapshot.availableExcluding(stale), 1e-9)
    }

    @Test
    fun `подтяжка базы к серверу меняет базу и не трогает очередь`() {
        val move = line(quantity = 3.0)
        val before = snapshot(sourceQty = 10.0, pending = listOf(move))

        val after = before.withStock(productHref, StockPair(source = 8.0, target = 1.0))

        assertEquals(8.0, after.items.first { it.href == productHref }.sourceQty, 1e-9)
        assertEquals(1.0, after.items.first { it.href == productHref }.targetQty, 1e-9)
        assertEquals(listOf(move), after.pending)
        // Живой остаток = новая база + вклад непринятой строки: 8 − 3 = 5.
        assertEquals(5.0, after.available(productHref), 1e-9)
        // Чужой товар не задет.
        assertEquals(5.0, after.items.first { it.href == otherHref }.sourceQty, 1e-9)
    }

    @Test
    fun `подтяжка базы по незнакомому товару ничего не портит`() {
        val before = snapshot(sourceQty = 10.0)

        val after = before.withStock("https://api.moysklad.ru/api/remap/1.2/entity/product/cccc", StockPair(1.0, 2.0))

        assertEquals(before.items, after.items)
    }

    @Test
    fun `метка исхода доставки переживает правку остатка`() {
        val delivery = Delivery(before = 10.0, expect = 7.0)
        val move = line(quantity = 3.0, delivery = delivery)

        val marked = snapshot(sourceQty = 10.0).withPending(move).withDelivery(move, delivery)

        assertEquals(delivery, marked.pending.single().delivery)
        assertEquals(10.0, marked.availableExcluding(marked.pending.single()), 1e-9)
    }
}
