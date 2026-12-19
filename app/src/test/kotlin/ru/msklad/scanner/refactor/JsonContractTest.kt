package ru.msklad.scanner.refactor

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.msklad.scanner.api.href
import ru.msklad.scanner.api.metaType
import ru.msklad.scanner.api.number
import ru.msklad.scanner.api.obj
import ru.msklad.scanner.api.parentHref
import ru.msklad.scanner.api.rows
import ru.msklad.scanner.api.str

/**
 * Контракт чтения JSON МойСклада (api/Json.kt).
 *
 * Рефакторинг `DocumentRepository` и `OfflineCodec` будет опираться на эти
 * хелперы, поэтому их поведение на отсутствующих и «не тех» полях закреплено здесь.
 */
class JsonContractTest {

    private fun json(raw: String): JsonObject = JsonParser.parseString(raw).asJsonObject

    @Test
    fun `вложенный объект читается по имени`() {
        val o = json("""{"meta":{"type":"product","href":"https://api.moysklad.ru/api/remap/1.2/entity/product/p1"}}""")

        assertEquals("product", o.obj("meta")!!.str("type"))
    }

    @Test
    fun `отсутствующее или не-объектное поле даёт null`() {
        val o = json("""{"name":"Товар","quantity":5}""")

        assertNull(o.obj("meta"))
        assertNull(o.obj("name"))
        assertNull(o.obj("quantity"))
    }

    @Test
    fun `строковое поле читается, отсутствующее даёт null`() {
        val o = json("""{"name":"Товар"}""")

        assertEquals("Товар", o.str("name"))
        assertNull(o.str("code"))
        assertNull(o.str("meta"))
    }

    @Test
    fun `число читается и числом, и строкой-числом`() {
        val o = json("""{"quantity":2.5,"qty":"3"}""")

        assertEquals(2.5, o.number("quantity")!!, 0.0)
        assertEquals(3.0, o.number("qty")!!, 0.0)
    }

    @Test
    fun `отсутствующее и нечисловое поле даёт null`() {
        val o = json("""{"name":"Товар","qty":"abc"}""")

        assertNull(o.number("quantity"))
        assertNull(o.number("qty"))
        assertNull(o.number("name"))
    }

    @Test
    fun `строки читаются из массива rows, не-объекты пропускаются`() {
        val o = json("""{"rows":[{"id":"1"},"x",null,{"id":"2"}]}""")

        val ids = o.rows().map { it.str("id") }

        assertEquals(listOf("1", "2"), ids)
    }

    @Test
    fun `отсутствующий rows даёт пустой список`() {
        val o = json("""{"meta":{}}""")

        assertTrue(o.rows().isEmpty())
    }

    @Test
    fun `href отдаётся без query-параметров`() {
        val o = json("""{"meta":{"href":"https://api.moysklad.ru/api/remap/1.2/entity/product/p1?expand=positions"}}""")

        assertEquals("https://api.moysklad.ru/api/remap/1.2/entity/product/p1", o.href())
    }

    @Test
    fun `href без meta даёт null`() {
        assertNull(json("""{"name":"Товар"}""").href())
        assertNull(json("""{"meta":{}}""").href())
    }

    @Test
    fun `родительский склад читается из parent meta href`() {
        val o = json("""{"parent":{"meta":{"href":"https://api.moysklad.ru/api/remap/1.2/entity/store/10?x=1"}}}""")

        assertEquals("https://api.moysklad.ru/api/remap/1.2/entity/store/10", o.parentHref())
        assertNull(json("""{"name":"Склад"}""").parentHref())
    }

    @Test
    fun `тип сущности читается из meta type`() {
        assertEquals("variant", json("""{"meta":{"type":"variant"}}""").metaType())
        assertNull(json("""{"meta":{}}""").metaType())
    }
}
