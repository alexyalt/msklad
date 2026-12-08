package ru.msklad.scanner.data

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Нормализация локального снапшота (1.8.0).
 *
 * Главная проверка: снапшот, записанный версией 1.7.0, в котором нет `delivery`, `stockMoment`,
 * `sourceHref` и `targetHref`, читается без падений и без потери очереди.
 */
class SnapshotCodecTest {

    private val gson = Gson()

    private val oldSnapshot = """
        {
          "moveId": "03f1b6a0-0000-0000-0000-000000000001",
          "moveName": "MOV-0001",
          "savedAt": 1733500000000,
          "sourceName": "Склад А",
          "targetName": "Склад Б",
          "sourceCount": 1,
          "sourceTotal": 10.0,
          "targetCount": 0,
          "targetTotal": 0.0,
          "items": [
            {
              "href": "https://api.moysklad.ru/api/remap/1.2/entity/product/aaaa",
              "name": "Товар А",
              "code": "00001",
              "article": "",
              "barcode": "2000000000001",
              "uom": "шт",
              "sourceQty": 10.0,
              "targetQty": 0.0
            }
          ],
          "pending": [
            {
              "type": "MOVE",
              "productHref": "https://api.moysklad.ru/api/remap/1.2/entity/product/aaaa",
              "code": "00001",
              "name": "Товар А",
              "quantity": 2.0,
              "uom": "шт"
            }
          ]
        }
    """.trimIndent()

    @Test
    fun `старый снапшот без новых полей читается и очередь цела`() {
        val snapshot = SnapshotCodec.decode(gson, oldSnapshot)

        assertEquals("MOV-0001", snapshot.moveName)
        assertEquals(1, snapshot.items.size)
        assertEquals(1, snapshot.pending.size)
        assertTrue(snapshot.hasData)
        // Новые поля не пришли из JSON — они должны быть безопасными значениями, а не null-ловушкой.
        assertEquals("", snapshot.stockMoment)
        assertNull(snapshot.sourceHref)
        assertNull(snapshot.targetHref)
        assertEquals(0, snapshot.unreadable)
        assertNull(snapshot.pending.first().delivery)
        assertEquals(2.0, snapshot.pending.first().quantity, 0.0)
        // `items` — база без очереди, `sourceQty()` — «живой» остаток с учётом очереди.
        assertEquals(10.0, snapshot.items.first().sourceQty, 0.0)
        assertEquals(8.0, snapshot.sourceQty(snapshot.items.first().href), 0.0)
    }

    @Test
    fun `строка очереди без href товара уходит в unreadable`() {
        val broken = """
            {
              "items": [],
              "pending": [
                {"type": "MOVE", "productHref": "", "code": "1", "name": "X", "quantity": 1.0, "uom": "шт"},
                {"type": "MOVE", "productHref": "https://api.moysklad.ru/api/remap/1.2/entity/product/bbbb",
                 "code": "2", "name": "Y", "quantity": 3.0, "uom": "шт"}
              ]
            }
        """.trimIndent()

        val snapshot = SnapshotCodec.decode(gson, broken)

        assertEquals(1, snapshot.pending.size)
        assertEquals(1, snapshot.unreadable)
        assertEquals(1, snapshot.sendable.size)
    }

    @Test
    fun `delivery и stockMoment сохраняются при чтении`() {
        val json = """
            {
              "stockMoment": "2026-12-08 14:00:00",
              "sourceHref": "https://api.moysklad.ru/api/remap/1.2/entity/store/1111",
              "targetHref": "https://api.moysklad.ru/api/remap/1.2/entity/store/2222",
              "items": [],
              "pending": [
                {"type": "MOVE", "productHref": "https://api.moysklad.ru/api/remap/1.2/entity/product/cccc",
                 "code": "3", "name": "Z", "quantity": 1.0, "uom": "шт",
                 "delivery": {"before": 5.0, "expect": 6.0}}
              ]
            }
        """.trimIndent()

        val snapshot = SnapshotCodec.decode(gson, json)

        assertEquals("2026-12-08 14:00:00", snapshot.stockMoment)
        assertEquals("https://api.moysklad.ru/api/remap/1.2/entity/store/1111", snapshot.sourceHref)
        val delivery = snapshot.pending.first().delivery
        assertNotNull(delivery)
        assertEquals(5.0, delivery!!.before, 0.0)
        assertEquals(6.0, delivery.expect, 0.0)
    }

    @Test
    fun `битый json и пустое хранилище дают пустой снапшот`() {
        assertTrue(SnapshotCodec.decode(gson, null).items.isEmpty())
        assertTrue(SnapshotCodec.decode(gson, "   ").items.isEmpty())
        assertTrue(SnapshotCodec.decode(gson, "{обрезанный").items.isEmpty())
        assertTrue(SnapshotCodec.decode(gson, "[1,2,3]").items.isEmpty())
    }

    @Test
    fun `неизвестные ключи не ломают разбор`() {
        val json = """{"items": [], "pending": [], "version": "1.9.0", "future": {"a": 1}}"""

        val snapshot = SnapshotCodec.decode(gson, json)

        assertTrue(snapshot.pending.isEmpty())
        assertEquals("", snapshot.stockMoment)
    }

    @Test
    fun `очередь без pending в json не падает`() {
        val snapshot = SnapshotCodec.decode(gson, """{"items": [], "savedAt": 1}""")

        assertTrue(snapshot.pending.isEmpty())
        assertEquals(0, snapshot.unreadable)
    }
}
