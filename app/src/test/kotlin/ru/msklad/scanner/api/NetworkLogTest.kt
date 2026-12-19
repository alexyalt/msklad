package ru.msklad.scanner.api

import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.msklad.scanner.testing.TestStrings

/** Строки живой ленты обмена с сервером: короткие, без секретов и лишнего шума. */
class NetworkLogTest {

    @Before
    fun setUp() {
        TestStrings.install()
    }

    @Test
    fun `путь сокращается до ресурса и коротких идентификаторов`() {
        val path = NetworkLog.path(
            "/api/remap/1.2/entity/move/12345678-1234-1234-1234-123456789abc/positions/abcdef00-1111-2222-3333-444455556666"
        )

        assertEquals("entity/move/12345678/positions/abcdef00", path)
    }

    @Test
    fun `в query остаются только лимит и смещение`() {
        val request = Request.Builder()
            .url("https://api.moysklad.ru/api/remap/1.2/entity/move?filter=store=длинный-href&offset=100&limit=1000")
            .build()

        val query = NetworkLog.query(request)

        assertTrue(query.contains("offset=100"))
        assertTrue(query.contains("limit=1000"))
        assertTrue(!query.contains("filter"))
    }

    @Test
    fun `тело позиции сокращается до количества`() {
        val body = """{"assortment":{"meta":{"href":"https://api.moysklad.ru/api/remap/1.2/entity/product/11111111-1111-1111-1111-111111111111"}},"quantity":13.0}"""

        assertEquals("кол-во 13", NetworkLog.summarize(body))
    }

    @Test
    fun `длинное незнакомое тело обрезается`() {
        val summary = NetworkLog.summarize("""{"name":"очень длинное название товара без количества"}""")

        assertTrue(summary.length <= NetworkLog.MAX_TEXT)
    }

    @Test
    fun `ошибка сервера читается из массива errors`() {
        val json = """{"errors":[{"error":"Остаток товара не может быть отрицательным"}]}"""

        assertEquals("Остаток товара не может быть отрицательным", NetworkLog.errorMessage(json))
    }

    @Test
    fun `успешный ответ без errors не даёт ошибки`() {
        assertNull(NetworkLog.errorMessage("""{"id":"doc-1","positions":[]}"""))
        assertNull(NetworkLog.errorMessage(""))
        assertNull(NetworkLog.errorMessage("{не json"))
    }
}
