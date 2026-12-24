package ru.msklad.scanner.data

import com.google.gson.JsonObject
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.msklad.scanner.testing.TestStrings
import ru.msklad.scanner.api.ApiException
import ru.msklad.scanner.testing.FakeMoySkladApi

/**
 * Чтение позиций документа и запись количеств.
 *
 * Здесь живёт самый дорогой класс ошибок: запись задевает чужую строку или пишет в неё
 * приращение вместо абсолютного числа. Ни то, ни другое не видно в интерфейсе.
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

    @Before
    fun setUp() {
        TestStrings.install()
    }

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

    // ---------------------------------------------------------------- склады

    @Test
    fun `у перемещения склады читаются из sourceStore и targetStore`() = runTest {
        // Так entity/move отвечает на живом аккаунте: store и target в ответе null.
        api.withDocument(
            document(
                "move",
                sourceStore = store("10", "Склад А"),
                targetStore = store("20", "Склад Б"),
                store = null,
                target = null,
            )
        )

        val doc = repository.findDocument(DocumentType.MOVE, DOC_ID)

        assertEquals("https://api.moysklad.ru/api/remap/1.2/entity/store/10", doc.store.href)
        assertEquals("Склад А", doc.store.name)
        assertEquals("https://api.moysklad.ru/api/remap/1.2/entity/store/20", doc.target!!.href)
        assertEquals("Склад Б", doc.target.name)
    }

    @Test
    fun `старое имя store остаётся запасным вариантом`() = runTest {
        api.withDocument(
            document(
                "move",
                sourceStore = null,
                targetStore = null,
                store = store("10", "Склад А"),
                target = store("20", "Склад Б"),
            )
        )

        val doc = repository.findDocument(DocumentType.MOVE, DOC_ID)

        assertEquals("Склад А", doc.store.name)
        assertEquals("Склад Б", doc.target!!.name)
    }

    @Test
    fun `у оприходования склад по-прежнему в store`() = runTest {
        api.withDocument(document("enter", store = store("10", "Склад А")))

        val doc = repository.findDocument(DocumentType.SUPPLY, DOC_ID)

        assertEquals("Склад А", doc.store.name)
        assertEquals(null, doc.target)
    }

    @Test
    fun `перемещение без склада-получателя объясняет, чего не хватает`() = runTest {
        api.withDocument(document("move", sourceStore = store("10", "Склад А")))

        val failure = runCatching { repository.findDocument(DocumentType.MOVE, DOC_ID) }.exceptionOrNull()

        assertTrue(failure is ApiException)
        assertTrue(failure!!.message!!.contains("склад-получатель"))
    }

    // ----------------------------------------------------------- putPositions

    @Test
    fun `в запрос попадают только товары пачки`() = runTest {
        api.withPosition("P1", 10.0).withPosition("P2", 4.0).withPosition("P3", 7.0)
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P1" to 13.0),
            metaTypes = emptyMap(),
        )

        assertEquals(1, api.writes.size)
        assertEquals(4.0, api.total("P2"), 1e-9)
        assertEquals(7.0, api.total("P3"), 1e-9)
    }

    @Test
    fun `существующая строка адресуется своим id, в теле только количество`() = runTest {
        api.withPosition("P1", 10.0)
        val positions = repository.positions(DocumentType.MOVE, "doc-1")
        val positionId = positions.single().get("id").asString

        repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P1" to 13.0),
            metaTypes = emptyMap(),
        )

        assertEquals(listOf(positionId), api.writeTargets)
        val written = api.writes.single()
        // Массив positions не отправляется: сервер принял бы его за замену набора строк.
        assertEquals(setOf("quantity"), written.keySet())
        assertEquals(13.0, written.get("quantity").asDouble, 1e-9)
    }

    @Test
    fun `новый товар заводится отдельной позицией со ссылкой на товар`() = runTest {
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P9" to 2.0),
            metaTypes = mapOf("P9" to "variant"),
        )

        assertEquals(listOf(FakeMoySkladApi.NEW_POSITION), api.writeTargets)
        val link = api.writes.single().getAsJsonObject("assortment").getAsJsonObject("meta")
        assertEquals("P9", link.get("href").asString)
        assertEquals("variant", link.get("type").asString)
    }

    @Test
    fun `отказ сервера в массиве ответа на новую позицию не превращается в успех`() = runTest {
        // Настоящий API отвечает на POST .../positions массивом (даже на один объект):
        // [{"errors":[{"error":"..."}]}]. Отказ по строке лежит внутри элемента массива,
        // и приложение обязано его увидеть, иначе строка уйдёт в «отправлено».
        api.responseErrors = listOf("Товар удалён из справочника")
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        val report = repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P9" to 2.0),
            metaTypes = emptyMap(),
        )

        assertEquals(setOf("P9"), report.failures.keys)
        assertTrue(report.failures.getValue("P9").contains("удалён"))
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
        // Повтор тем же числом не должен дать 26: значение абсолютное, а не приращение.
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
        val firstId = positions.first().get("id").asString

        val report = repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P1" to 16.0),
            metaTypes = emptyMap(),
        )

        assertTrue(report.duplicates.isEmpty())
        // Цель абсолютна, вторая строка остаётся на месте — значит в первую идёт 16 − 3.
        assertEquals(listOf(firstId), api.writeTargets)
        assertEquals(listOf(13.0, 3.0), api.quantitiesByRow())
        assertEquals(16.0, api.total("P1"), 1e-9)
    }

    @Test
    fun `соседний товар пишется вместе со сведённым дублем`() = runTest {
        api.withPosition("P1", 10.0).withPosition("P1", 3.0).withPosition("P2", 4.0)
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        val report = repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P1" to 16.0, "P2" to 5.0),
            metaTypes = emptyMap(),
        )

        assertTrue(report.duplicates.isEmpty())
        assertEquals(2, api.writes.size)
        assertEquals(16.0, api.total("P1"), 1e-9)
        assertEquals(5.0, api.total("P2"), 1e-9)
    }

    @Test
    fun `если цель меньше чужих строк, товар уходит в дубли`() = runTest {
        // Так бывает, если документ правили между чтением позиций и записью:
        // 2 − 3 дало бы отрицательное количество, а такое сервер не примет.
        api.withPosition("P1", 10.0).withPosition("P1", 3.0)
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        val report = repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P1" to 2.0),
            metaTypes = emptyMap(),
        )

        assertEquals(setOf("P1"), report.duplicates)
        assertTrue(report.failures.isEmpty())
        assertTrue(api.writes.isEmpty())
        assertEquals(13.0, api.total("P1"), 1e-9)
    }

    @Test
    fun `пустой список целей не отправляет запрос`() = runTest {
        api.withPosition("P1", 10.0)
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        val report = repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = emptyMap(),
            metaTypes = emptyMap(),
        )

        assertTrue(report.duplicates.isEmpty())
        assertTrue(report.failures.isEmpty())
        assertTrue(api.writes.isEmpty())
    }

    @Test
    fun `отказ сервера по товару не мешает остальным товарам пачки`() = runTest {
        // Новый товар сервер не принимает, соседний по пачке при этом записывается.
        api.withPosition("P2", 4.0)
        api.onWrite = { body ->
            if (body.toString().contains("P9")) throw ApiException("Товар удалён из справочника")
        }
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        val report = repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = linkedMapOf("P9" to 2.0, "P2" to 5.0),
            metaTypes = emptyMap(),
        )

        assertEquals(setOf("P9"), report.failures.keys)
        assertTrue(report.failures.getValue("P9").contains("удалён"))
        assertEquals(setOf("P9"), report.rejected)
        assertEquals(2, api.writes.size)
        assertEquals(5.0, api.total("P2"), 1e-9)
        assertEquals(0, api.rowsOf("P9"))
    }

    @Test
    fun `ошибка внутри ответа 200 не превращается в успех`() = runTest {
        api.withPosition("P1", 10.0)
        api.responseErrors = listOf("Недостаточно товара Товар P1")
        val positions = repository.positions(DocumentType.MOVE, "doc-1")

        val report = repository.putPositions(
            type = DocumentType.MOVE,
            id = "doc-1",
            existing = positions,
            targets = mapOf("P1" to 13.0),
            metaTypes = emptyMap(),
        )

        assertEquals(setOf("P1"), report.failures.keys)
        assertTrue(report.failures.getValue("P1").contains("Недостаточно товара"))
    }

    @Test
    fun `пропавшая сеть прерывает запись, а не выдаёт её за успех`() = runTest {
        api.withPosition("P1", 10.0)
        api.onWrite = { throw IOException("нет сети") }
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

        assertTrue(failure != null)
        assertEquals(10.0, api.total("P1"), 1e-9)
    }

    // -------------------------------------------------------------- служебное

    // ---------------------------------------------------------------- документ

    @Test
    fun `момент и введённый номер сохраняются в документе`() = runTest {
        val body = document("move", sourceStore = store("10", "Sklad A"), targetStore = store("20", "Sklad B"))
        body.addProperty("moment", "2026-12-17T16:45:00.000+03:00")
        api.withDocument(body)

        val doc = repository.findDocument(DocumentType.MOVE, DOC_ID)

        assertEquals("2026-12-17T16:45:00.000+03:00", doc.moment)
        assertEquals(DOC_ID, doc.input)
    }

    @Test
    fun `момент документа показывается в понятном виде`() {
        assertEquals("17.12.2026 16:45", formatDocMoment("2026-12-17T16:45:00.000+03:00"))
        assertEquals("", formatDocMoment(null))
        assertEquals("17.12.2026 16:45", formatDocMoment("2026-12-17 16:45"))
        assertEquals("как есть", formatDocMoment("как есть"))
    }

    @Test
    fun `момент документа для фильтра отчёта — московское время`() {
        assertEquals("2026-12-17 16:45:00", reportMoment("2026-12-17T16:45:00.000+03:00"))
        assertEquals("2026-12-17 16:45:00", reportMoment("2026-12-17 16:45:00"))
        assertEquals("2026-12-17 16:45:00", reportMoment("2026-12-17T16:45:00+03:00"))
        // Другой пояс пересчитывается в МСК: 05:00 (+05:00) — это 03:00 по Москве.
        assertEquals("2026-12-17 14:45:00", reportMoment("2026-12-17T16:45:00+05:00"))
        assertEquals("2026-12-17 19:45:00", reportMoment("2026-12-17T16:45:00Z"))
        assertEquals("2026-12-17 16:45:00", reportMoment("2026-12-17T16:45+03:00"))
        assertEquals("2026-12-17 16:45:00", reportMoment("2026-12-17 16:45"))
        assertEquals(null, reportMoment(null))
        assertEquals(null, reportMoment("  "))
        assertEquals(null, reportMoment("как есть"))
    }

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

    private fun store(id: String, name: String): JsonObject = JsonObject().apply {
        add(
            "meta",
            JsonObject().apply {
                addProperty(
                    "href",
                    "https://api.moysklad.ru/api/remap/1.2/entity/store/$id",
                )
                addProperty("type", "store")
            },
        )
        addProperty("name", name)
    }

    /** Ответ `entity/{type}/{id}`: null-поля присутствуют, как их отдаёт живой сервер. */
    private fun document(
        type: String,
        sourceStore: JsonObject? = null,
        targetStore: JsonObject? = null,
        store: JsonObject? = null,
        target: JsonObject? = null,
    ): JsonObject = JsonObject().apply {
        addProperty("id", DOC_ID)
        addProperty("name", "Документ 1")
        add(
            "meta",
            JsonObject().apply {
                addProperty(
                    "href",
                    "https://api.moysklad.ru/api/remap/1.2/entity/$type/$DOC_ID",
                )
                addProperty("type", type)
            },
        )
        add("store", store)
        add("target", target)
        add("sourceStore", sourceStore)
        add("targetStore", targetStore)
    }

    private companion object {
        const val DOC_ID = "0a1b2c3d-4e5f-6071-8293-a4b5c6d7e8f9"
    }
}
