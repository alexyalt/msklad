package ru.msklad.scanner.testing

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import ru.msklad.scanner.api.MoySkladApi
import ru.msklad.scanner.api.href
import ru.msklad.scanner.api.obj
import ru.msklad.scanner.api.str

/**
 * Сервер МойСклад в памяти: одна накладная с позициями.
 *
 * Повторяет то, что для нас важно в настоящем API:
 * - `positions` отдаёт строки постранично и раскрытым `assortment`;
 * - `PATCH` по `meta` позиции меняет количество **этой** строки, а позиция без
 *   `meta` (только `assortment`) добавляется новой строкой;
 * - количество в строке абсолютное: повторный PATCH тем же числом ничего не удваивает.
 *
 * Остальные методы намеренно падают: если синхронизация начнёт их вызывать,
 * тест должен это заметить, а не тихо пройти.
 */
class FakeMoySkladApi : MoySkladApi {

    private val rows = mutableListOf<JsonObject>()
    private var sequence = 0

    /** Тела всех PATCH-запросов в порядке отправки — для проверки «что именно записали». */
    val patches = mutableListOf<JsonObject>()

    /** Вызывается перед применением PATCH: тест может подменить ответ сервера. */
    var onPatch: ((JsonObject) -> Unit)? = null

    /** Тело ответа с `errors` — сервер принял запрос (200), но отказал по строкам. */
    var responseErrors: List<String> = emptyList()

    /** Если true — PATCH принимается, но количество в документе не меняется (сбой на стороне сервера). */
    var ignorePatches: Boolean = false

    // ------------------------------------------------------------ подготовка

    /** Добавляет строку в документ. Повторный вызов с тем же href — это две строки одного товара. */
    fun withPosition(href: String, quantity: Double, metaType: String = "product"): FakeMoySkladApi = apply {
        rows += positionJson(href, quantity, metaType)
    }

    // ------------------------------------------------------------ наблюдение

    /** Суммарное количество товара в документе — как его увидит сверка. */
    fun total(href: String): Double =
        rows.filter { assortmentHref(it) == href }.sumOf { it.get("quantity").asDouble }

    /** Сколько строк документа приходится на товар. */
    fun rowsOf(href: String): Int = rows.count { assortmentHref(it) == href }

    /** Количества по строкам документа в порядке хранения. */
    fun quantitiesByRow(): List<Double> = rows.map { it.get("quantity").asDouble }

    /** Сколько раз читали позиции документа: тесты на перечитывание считают запросы. */
    var positionsCalls: Int = 0
        private set

    // ----------------------------------------------------------------- API

    override suspend fun positions(
        type: String,
        id: String,
        offset: Int,
        limit: Int,
        expand: String?,
    ): JsonObject = JsonObject().apply {
        positionsCalls++
        add(
            "rows",
            JsonArray().apply {
                rows.drop(offset).take(limit).forEach { add(it.deepCopy()) }
            },
        )
    }

    override suspend fun updateDocument(type: String, id: String, body: JsonObject): JsonObject {
        patches += body.deepCopy()
        onPatch?.invoke(body)

        if (!ignorePatches) {
            val positions = body.getAsJsonArray("positions")
            for (element in positions) {
                val position = element.asJsonObject
                val quantity = position.get("quantity").asDouble
                val positionHref = position.href()
                if (positionHref != null) {
                    rows.firstOrNull { it.href() == positionHref }
                        ?.addProperty("quantity", quantity)
                } else {
                    val link = position.obj("assortment")?.obj("meta")
                        ?: error("новая позиция без assortment.meta")
                    rows += positionJson(link.str("href")!!, quantity, link.str("type") ?: "product")
                }
            }
        }

        return JsonObject().apply {
            if (responseErrors.isNotEmpty()) {
                add(
                    "errors",
                    JsonArray().apply {
                        responseErrors.forEach { message ->
                            add(JsonObject().apply { addProperty("error", message) })
                        }
                    },
                )
            }
        }
    }

    // Всё остальное синхронизация вызывать не должна.
    override suspend fun assortment(filter: String, limit: Int): JsonObject = notStubbed("assortment")

    override suspend fun documents(
        type: String,
        filter: String,
        expand: String?,
        limit: Int,
    ): JsonObject = notStubbed("documents")

    override suspend fun document(type: String, id: String, expand: String?): JsonObject = notStubbed("document")

    override suspend fun uoms(limit: Int): JsonObject = notStubbed("uoms")

    override suspend fun store(id: String): JsonObject = notStubbed("store")

    override suspend fun stock(
        filter: String,
        groupBy: String?,
        offset: Int,
        limit: Int,
    ): JsonObject = notStubbed("stock")

    // -------------------------------------------------------------- служебное

    private fun assortmentHref(position: JsonObject): String? =
        position.obj("assortment")?.obj("meta")?.str("href")

    private fun positionJson(href: String, quantity: Double, metaType: String): JsonObject {
        val id = "pos${++sequence}"
        return JsonObject().apply {
            add(
                "meta",
                JsonObject().apply {
                    addProperty("href", "$DOC_URL/positions/$id")
                    addProperty("type", "moveposition")
                },
            )
            add(
                "assortment",
                JsonObject().apply {
                    add(
                        "meta",
                        JsonObject().apply {
                            addProperty("href", href)
                            addProperty("type", metaType)
                            addProperty("mediaType", "application/json")
                        },
                    )
                },
            )
            addProperty("quantity", quantity)
        }
    }

    private fun notStubbed(method: String): Nothing =
        throw IllegalStateException("FakeMoySkladApi.$method не ожидался в этом тесте")

    private companion object {
        const val DOC_URL = "https://api.moysklad.ru/api/remap/1.2/entity/move/doc-1"
    }
}
