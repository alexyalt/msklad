package ru.msklad.scanner.data

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Формат журнала на диске. Журнал переживает обновления приложения, поэтому поле
 * `baseline`, появившееся в 1.8.1, обязано читаться и у старых записей — иначе
 * после обновления база потеряется и количества уедут.
 */
class JournalEntrySerializationTest {

    private val gson = Gson()
    private val listType = object : TypeToken<List<JournalEntry>>() {}.type

    @Test
    fun `строка старой версии без поля baseline читается как null`() {
        val legacy = """
            [{"seq":1,"code":"2000000000001","name":"Товар","productHref":"P1",
              "quantity":2.0,"docType":"MOVE","uom":"шт","state":"QUEUED"}]
        """.trimIndent()

        val entries: List<JournalEntry> = gson.fromJson(legacy, listType)

        assertNull(entries.single().baseline)
    }

    @Test
    fun `сохранённая база переживает запись и чтение`() {
        val entry = JournalEntry(
            seq = 1,
            code = "2000000000001",
            name = "Товар",
            productHref = "P1",
            quantity = 2.0,
            baseline = 10.0,
        )

        val restored: List<JournalEntry> = gson.fromJson(gson.toJson(listOf(entry), listType), listType)

        assertEquals(10.0, restored.single().baseline!!, 1e-9)
        assertEquals(entry.productHref, restored.single().productHref)
        assertEquals(entry.quantity, restored.single().quantity, 1e-9)
    }

    @Test
    fun `явный null в baseline читается как отсутствие базы`() {
        val json = """
            [{"seq":1,"code":"1","name":"Товар","productHref":"P1",
              "quantity":2.0,"docType":"MOVE","uom":"шт","state":"SENT","baseline":null}]
        """.trimIndent()

        val entries: List<JournalEntry> = gson.fromJson(json, listType)

        assertNull(entries.single().baseline)
    }
}
