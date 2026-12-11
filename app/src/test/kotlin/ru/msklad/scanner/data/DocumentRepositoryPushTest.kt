package ru.msklad.scanner.data

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import ru.msklad.scanner.api.MoySkladApi

/**
 * Выгрузка офлайн-очереди пачками (1.8.0): позиции одного документа уходят одним PUT, а не по строке.
 *
 * Проверяем ровно то, что даёт выигрыш по запросам и не даёт потерять данные:
 * — N строк одного документа = 1 GET документа + 1 PUT (а не 4 запроса на строку);
 * — старые позиции документа не пропадают: массив `positions` заменяет их целиком, поэтому они
 *   обязаны уехать обратно вместе с новыми;
 * — строки одного товара сворачиваются в одну позицию с суммарным количеством;
 * — если сервер отверг пачку, строки разбираются по одной и в очереди остаётся только виноватая.
 */
class DocumentRepositoryPushTest {

    private val moveDoc = DocInfo(
        type = DocumentType.MOVE,
        id = "0f1e2d3c-0000-0000-0000-000000000001",
        name = "Перемещение 1",
        store = StoreRef("https://api.moysklad.ru/api/remap/1.2/entity/store/1", "Склад А"),
        target = StoreRef("https://api.moysklad.ru/api/remap/1.2/entity/store/2", "Склад Б"),
    )

    private fun href(id: String) = "https://api.moysklad.ru/api/remap/1.2/entity/product/$id"

    private fun line(id: String, quantity: Double) = PendingLine(
        type = DocumentType.MOVE,
        productHref = href(id),
        code = id,
        name = "Товар $id",
        quantity = quantity,
        uom = "шт",
    )

    /** Документ с одной уже существующей позицией: её id и количество должны выжить после PUT. */
    private fun document(existingId: String = "old", existingQty: Double = 5.0): JsonObject =
        JsonParser.parseString(
            """
            {
              "id": "${moveDoc.id}",
              "name": "${moveDoc.name}",
              "positions": {
                "rows": [
                  {
                    "id": "77777777-7777-7777-7777-777777777777",
                    "quantity": $existingQty,
                    "assortment": { "meta": { "href": "${href(existingId)}", "type": "product" } }
                  }
                ]
              }
            }
            """.trimIndent()
        ).asJsonObject

    private class FakeApi(
        private val doc: JsonObject,
        private val reject: (JsonObject) -> Boolean = { false },
    ) : MoySkladApi {

        var gets = 0
        var puts = 0
        val bodies = mutableListOf<JsonObject>()

        override suspend fun document(type: String, id: String, expand: String?): JsonObject {
            gets++
            return doc
        }

        override suspend fun updateDocument(type: String, id: String, body: JsonObject): JsonObject {
            puts++
            bodies.add(body)
            if (reject(body)) {
                val error = """{"errors":[{"error":"Недостаточно товара"}]}"""
                throw HttpException(
                    Response.error<Any>(400, error.toResponseBody("application/json".toMediaType()))
                )
            }
            return body
        }

        override suspend fun assortment(filter: String, limit: Int): JsonObject = unused()
        override suspend fun documents(type: String, filter: String, expand: String?, limit: Int) = unused()
        override suspend fun uoms(limit: Int): JsonObject = unused()
        override suspend fun store(id: String): JsonObject = unused()
        override suspend fun stock(filter: String, groupBy: String?, offset: Int, limit: Int): JsonObject = unused()
        override suspend fun stockByStore(filter: String, offset: Int, limit: Int): JsonObject = unused()

        private fun unused(): JsonObject = throw IllegalStateException("в выгрузке очереди не используется")
    }

    private fun positions(of: JsonObject): List<JsonObject> =
        of.getAsJsonArray("positions").map { it.asJsonObject }

    private fun quantityOf(row: JsonObject, id: String): Double? =
        if (row.getAsJsonObject("assortment").getAsJsonObject("meta").get("href").asString == href(id)) {
            row.get("quantity").asDouble
        } else {
            null
        }

    @Test
    fun `batch is sent with a single put`() = runBlocking {
        val api = FakeApi(document())
        val sent = mutableListOf<PendingLine>()

        val outcome = DocumentRepository(api).pushPending(
            docs = mapOf(DocumentType.MOVE to moveDoc),
            pending = listOf(line("a", 2.0), line("b", 3.0), line("c", 4.0)),
            onSent = { sent.add(it) },
        )

        assertEquals("три строки — один GET и один PUT", 1, api.gets)
        assertEquals(1, api.puts)
        assertEquals(3, outcome.sent)
        assertEquals(3, sent.size)

        // Старая позиция осталась на месте (иначе массив её просто удалил бы), новые добавились.
        val rows = positions(api.bodies.single())
        assertEquals(4, rows.size)
        assertEquals(5.0, quantityOf(rows.single { quantityOf(it, "old") != null }, "old")!!, 0.001)
        assertEquals(2.0, quantityOf(rows.single { quantityOf(it, "a") != null }, "a")!!, 0.001)
        assertEquals(4.0, quantityOf(rows.single { quantityOf(it, "c") != null }, "c")!!, 0.001)
    }

    @Test
    fun `same product lines collapse into one position`() = runBlocking {
        val api = FakeApi(document(existingId = "a", existingQty = 5.0))

        val outcome = DocumentRepository(api).pushPending(
            docs = mapOf(DocumentType.MOVE to moveDoc),
            pending = listOf(line("a", 2.0), line("a", 3.0)),
            onSent = {},
        )

        assertEquals(2, outcome.sent)
        val rows = positions(api.bodies.single())
        assertEquals("товар не должен попасть в документ дважды", 1, rows.size)
        assertEquals(10.0, rows.single().get("quantity").asDouble, 0.001)
    }

    @Test
    fun `rejected batch is retried line by line`() = runBlocking {
        // Сервер «не принимает» документ, в котором есть товар b, — как при недостатке остатка.
        val api = FakeApi(document()) { body ->
            positions(body).any { quantityOf(it, "b") != null }
        }
        val failed = mutableListOf<FailedLine>()
        val sent = mutableListOf<PendingLine>()

        val outcome = DocumentRepository(api).pushPending(
            docs = mapOf(DocumentType.MOVE to moveDoc),
            pending = listOf(line("a", 1.0), line("b", 2.0), line("c", 3.0)),
            onSent = { sent.add(it) },
            onRetained = { l, reason -> failed.add(FailedLine(l, reason)) },
        )

        assertEquals("остальные строки прошли", 2, outcome.sent)
        assertEquals(listOf("a", "c"), sent.map { it.code }.sorted())
        assertEquals("виноватая строка осталась в очереди", listOf("b"), failed.map { it.line.code })
        assertTrue(failed.single().reason.contains("Недостаточно товара"))
        assertEquals(1, outcome.failed.size)
    }

    @Test
    fun `long queue is split by batch limit`() = runBlocking {
        val api = FakeApi(document())
        val lines = (1..BATCH).map { line("p$it", 1.0) }

        val outcome = DocumentRepository(api).pushPending(
            docs = mapOf(DocumentType.MOVE to moveDoc),
            pending = lines,
            onSent = {},
        )

        val batches = (BATCH + BATCH_LINES - 1) / BATCH_LINES
        assertEquals(batches, api.puts)
        assertEquals(batches, api.gets)
        assertEquals(BATCH, outcome.sent)
        assertTrue("пачки не должны превышать лимит массива positions", api.bodies.all { positions(it).size <= BATCH_LINES + 1 })
    }

    private companion object {
        const val BATCH = 250
        /** Должно совпадать с `DocumentRepository.BATCH_LINES`. */
        const val BATCH_LINES = 100
    }
}
