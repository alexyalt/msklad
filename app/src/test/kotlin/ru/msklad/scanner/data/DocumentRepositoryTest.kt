package ru.msklad.scanner.data

import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.msklad.scanner.api.ApiException
import ru.msklad.scanner.testing.FakeMoySkladApi

/**
 * Чтение позиций документа и запись количеств.
 *
 * Здесь живёт самый дорогой класс ошибок: PATCH задевает чужую строку или пишет
 * в неё приращение вместо абсолютного числа. Ни то, ни другое не видно в интерфейсе.
 */
class DocumentRepositoryTest {

    private val api = FakeMoySkladApi()
    private val repository = DocumentRepository(api)

    private val move = DocInfo(
        type = DocumentType.MOVE,
        id = "doc-1",
        name = "Перемещение 1",
        store = StoreRef("https://api.moysklad.ru/store/1", "Склад А"),
        target = StoreRef("https://api.moysklad.ru/store/2", "Склад Б"),
    )

    // ------------------------------------------------------------- quantities

    @Test
    fun `две строки одного товара суммируются`() {
        val positions = listOf(
            position("P1", 10.0),
            position("P2", 4.0),
            position("P1", 5.0),
        )

        val quantities = repository.quantities(positions)

        assertEquals(15.0, quantities["P1"]!!, 1e-9)
        assertEquals(4.0, quantities["P2"]!!, 1e-9)
    }

    @Test
    fun `строка без товара не участвует в сумме`() {
        val positions = listOf(
            position("P1", 10.0),
            JsonObject().apply { addProperty("quantity", 99.0) },
        )

        val quantities = repository.quantities(positions)

        assertEquals(mapOf("P1" to 10.0), quantities)
    }

    @Test
    fun `строка без количества считается нулевой`() {
        val positions = listOf(JsonObject().apply { add("assortment", assortment("P1")) })

        assertEquals(0.0, repository.quantities(positions)["P1"]!!, 1e-9)
    }

    @Test
    fun `позиции читаются со всех страниц`() = runTest {
        repeat(1500) { api.withPosition("P1", 1.0) }

        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        // Страница API — 1000 строк, значит документ больше одной страницы.
        assertEquals(1500, positions.size)
    }

    // ----------------------------------------------------------- putPositions

    @Test
    fun `в теле запроса только товары пачки`() = runTest {
        api.withPosition("P1", 10.0).withPosition("P2", 4.0).withPosition("P3", 7.0)
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P1" to 13.0),
            metaTypes = emptyMap(),
        )

        val body = api.patches.single().getAsJsonArray("positions")
        assertEquals(1, body.size())
    }

    @Test
    fun `существующая строка адресуется своим meta`() = runTest {
        api.withPosition("P1", 10.0)
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P1" to 13.0),
            metaTypes = emptyMap(),
        )

        val written = api.patches.single().getAsJsonArray("positions").single().asJsonObject
        assertTrue(written.has("meta"))
        assertEquals(13.0, written.get("quantity").asDouble, 1e-9)
    }

    @Test
    fun `новый товар добавляется ссылкой на товар`() = runTest {
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P9" to 2.0),
            metaTypes = mapOf("P9" to "variant"),
        )

        val written = api.patches.single().getAsJsonArray("positions").single().asJsonObject
        val link = written.getAsJsonObject("assortment").getAsJsonObject("meta")
        assertEquals("P9", link.get("href").asString)
        assertEquals("variant", link.get("type").asString)
    }

    @Test
    fun `количество записывается абсолютным, а не приращением`() = runTest {
        api.withPosition("P1", 10.0)
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P1" to 13.0),
            metaTypes = emptyMap(),
        )
        // Повторный PATCH тем же числом не должен дать 26.
        repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P1" to 13.0),
            metaTypes = emptyMap(),
        )

        assertEquals(13.0, api.total("P1"), 1e-9)
    }

    @Test
    fun `дубль строк сводится в первую строку, остальные не трогаются`() = runTest {
        api.withPosition("P1", 10.0).withPosition("P1", 3.0)
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        val duplicates = repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P1" to 16.0),
            metaTypes = emptyMap(),
        )

        assertTrue(duplicates.isEmpty())
        // Цель абсолютна, вторая строка остаётся на месте — значит в первую идёт 16 − 3.
        assertEquals(listOf(13.0, 3.0), api.quantitiesByRow())
        assertEquals(16.0, api.total("P1"), 1e-9)
    }

    @Test
    fun `соседний товар пишется вместе со сведённым дублем`() = runTest {
        api.withPosition("P1", 10.0).withPosition("P1", 3.0).withPosition("P2", 4.0)
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        val duplicates = repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P1" to 16.0, "P2" to 5.0),
            metaTypes = emptyMap(),
        )

        assertTrue(duplicates.isEmpty())
        assertEquals(2, api.patches.single().getAsJsonArray("positions").size())
        assertEquals(16.0, api.total("P1"), 1e-9)
        assertEquals(5.0, api.total("P2"), 1e-9)
    }

    @Test
    fun `если цель меньше чужих строк, товар уходит в дубли`() = runTest {
        // Так бывает, если документ правили между чтением позиций и записью:
        // 2 − 3 дало бы отрицательное количество, а такое сервер не примет.
        api.withPosition("P1", 10.0).withPosition("P1", 3.0)
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        val duplicates = repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P1" to 2.0),
            metaTypes = emptyMap(),
        )

        assertEquals(setOf("P1"), duplicates)
        assertTrue(api.patches.isEmpty())
        assertEquals(13.0, api.total("P1"), 1e-9)
    }

    @Test
    fun `пустой список целей не отправляет запрос`() = runTest {
        api.withPosition("P1", 10.0)
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = emptyMap(),
            metaTypes = emptyMap(),
        )

        assertTrue(api.patches.isEmpty())
    }

    @Test
    fun `ошибка внутри ответа 200 превращается в исключение`() = runTest {
        api.withPosition("P1", 10.0)
        api.responseErrors = listOf("Недостаточно товара Товар P1")
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        val failure = runCatching {
            repository.putPositions(
                type = DocumentType.MOVE,
                id = "doc-1",
                existing = positions,
                targets = mapOf("P1" to 13.0),
                metaTypes = emptyMap(),
            )
        }.exceptionOrNull()

        assertTrue(failure is ApiException)
        assertTrue(failure!!.message!!.contains("Недостаточно товара"))
    }

    // -------------------------------------------------------------- служебное

    private fun position(href: String, quantity: Double): JsonObject = JsonObject().apply {
        add("assortment", assortment(href))
        addProperty("quantity", quantity)
    }

    private fun assortment(href: String): JsonObject = JsonObject().apply {
        add(
            "meta",
            JsonObject().apply {
                addProperty("href", href)
                addProperty("type", "product")
            },
        )
    }
}
