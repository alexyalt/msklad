package ru.msklad.scanner.testing

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import okhttp3.ResponseBody.Companion.toResponseBody
import retrofit2.HttpException
import retrofit2.Response
import ru.msklad.scanner.api.MoySkladApi
import java.io.IOException
import ru.msklad.scanner.api.obj
import ru.msklad.scanner.api.str

/**
 * Сервер МойСклад в памяти: одна накладная с позициями.
 *
 * Повторяет то, что для нас важно в настоящем API:
 * - `positions` отдаёт строки постранично и раскрытым `assortment`, у каждой строки есть `id`;
 * - `PUT .../positions/{id}` меняет количество **этой** строки, остальные строки и поля
 *   документа не трогаются, а повтор тем же числом ничего не удваивает: значение абсолютное;
 * - `POST .../positions` заводит новую строку по `assortment.meta` товара;
 * - `PATCH` не поддерживается вовсе — в API 1.2 это `405` с кодом `1039`;
 * - `PUT` всего документа не реализован: он стирает чужие строки, приложению так нельзя.
 *
 * Остальные методы намеренно падают: если синхронизация начнёт их вызывать, тест должен
 * это заметить, а не тихо пройти.
 */
class FakeMoySkladApi : MoySkladApi {

    private val rows = mutableListOf<JsonObject>()
    private var sequence = 0

    /** Тела всех запросов записи в порядке отправки — для проверки «что именно записали». */
    val writes = mutableListOf<JsonObject>()

    /** Адрес записи по каждому запросу: `id` позиции, а для новой строки — [NEW_POSITION]. */
    val writeTargets = mutableListOf<String>()

    /** Вызывается перед применением записи: тест может подменить ответ сервера. */
    var onWrite: ((JsonObject) -> Unit)? = null

    /** Тело ответа с `errors` — сервер принял запрос (200), но отказал по строке. */
    var responseErrors: List<String> = emptyList()

    /** Если true — запрос принимается, но количество в документе не меняется (сбой на сервере). */
    var ignoreWrites: Boolean = false

    /** Документ, который отдаёт `document()`; null — метод в этом тесте не ожидается. */
    var documentBody: JsonObject? = null

    /** Если задано — `documents()` отвечает этой ошибкой HTTP (как сервер на плохой фильтр). */
    var documentsFailure: Int? = null

    /** Строки отчёта остатков по href склада (для проверки загрузки базы и штрихкодов). */
    private val stockRows = mutableMapOf<String, MutableList<JsonObject>>()

    /** Карточки товаров по типу сущности (`product`, `variant`) для пакетного чтения штрихкодов. */
    private val cardRows = mutableMapOf<String, MutableList<JsonObject>>()

    /** Склады (`entity/store`): `meta.href`, `name`, `archived` — для справочника «остатки по складам». */
    private val storeRows = mutableListOf<JsonObject>()

    /** Сколько ближайших вызовов `stock()` упадут обрывом связи: проверка повтора страницы. */
    var stockIoFailures: Int = 0

    /** Фильтры всех вызовов `stock()` («`store=…`», «`store=…;moment=…`») — для проверки даты остатков. */
    val stockFilters = mutableListOf<String>()

    /** Номенклатура постранично, как `entity/assortment`. */
    private val assortmentRows = mutableListOf<JsonObject>()

    fun withStockRow(storeHref: String, row: JsonObject): FakeMoySkladApi = apply {
        stockRows.getOrPut(storeHref) { mutableListOf() } += row
    }

    fun withCard(type: String, card: JsonObject): FakeMoySkladApi = apply {
        cardRows.getOrPut(type) { mutableListOf() } += card
    }

    fun withStore(
        href: String,
        name: String,
        archived: Boolean = false,
        parent: String? = null,
    ): FakeMoySkladApi = apply {
        storeRows += JsonObject().apply {
            add(
                "meta",
                JsonObject().apply {
                    addProperty("href", href)
                    addProperty("type", "store")
                },
            )
            addProperty("name", name)
            addProperty("archived", archived)
            if (parent != null) {
                add(
                    "parent",
                    JsonObject().apply {
                        add(
                            "meta",
                            JsonObject().apply {
                                addProperty("href", parent)
                                addProperty("type", "store")
                            },
                        )
                    },
                )
            }
        }
    }

    fun withAssortmentRow(row: JsonObject): FakeMoySkladApi = apply {
        assortmentRows += row
    }

    // ------------------------------------------------------------ подготовка

    /** Добавляет строку в документ. Повторный вызов с тем же href — это две строки одного товара. */
    fun withPosition(
        href: String,
        quantity: Double,
        metaType: String = "product",
        slotHref: String = "",
    ): FakeMoySkladApi = apply {
        rows += positionJson(href, quantity, metaType, slotHref)
    }

    /** Документ, который вернёт `document()`: так проверяется разбор складов у перемещения. */
    fun withDocument(body: JsonObject): FakeMoySkladApi = apply {
        documentBody = body.deepCopy()
    }

    // ------------------------------------------------------------ наблюдение

    /** Суммарное количество товара в документе — как его увидит сверка. */
    fun total(href: String): Double =
        rows.filter { assortmentHref(it) == href }.sumOf { it.get("quantity").asDouble }

    /** Сколько строк документа приходится на товар. */
    fun rowsOf(href: String): Int = rows.count { assortmentHref(it) == href }

    /** Количество товара в конкретной ячейке документа (`slot.meta.href`). */
    fun totalInSlot(slotHref: String): Double =
        rows.filter { it.obj("slot")?.obj("meta")?.str("href") == slotHref }
            .sumOf { it.get("quantity").asDouble }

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

    override suspend fun updatePosition(
        type: String,
        id: String,
        positionId: String,
        body: JsonObject,
    ): JsonObject {
        record(body, positionId)
        if (!ignoreWrites) {
            val row = rows.firstOrNull { it.str("id") == positionId }
                ?: throw IllegalStateException("в документе нет позиции $positionId")
            row.addProperty("quantity", body.get("quantity").asDouble)
        }
        return errorResponse()
    }

    /**
     * Настоящий API на `POST .../positions` отвечает МАССИВОМ созданных позиций, даже когда
     * в теле один объект: `[{"meta":{...},"id":"...","quantity":2.0}]`. Возвращаем такой же
     * конверт: если кто-то снова объявит ответ `JsonObject`, тесты упадут
     * «Expected a JsonObject but was a JsonArray» — как было на реальном аккаунте.
     */
    override suspend fun addPosition(type: String, id: String, body: JsonObject): JsonElement {
        record(body, NEW_POSITION)
        if (!ignoreWrites) {
            val link = body.obj("assortment")?.obj("meta")
                ?: error("новая позиция без assortment.meta")
            rows += positionJson(
                href = link.str("href")!!,
                quantity = body.get("quantity").asDouble,
                metaType = link.str("type") ?: "product",
                slotHref = body.obj("slot")?.obj("meta")?.str("href") ?: "",
            )
        }
        return JsonArray().apply { add(errorResponse()) }
    }

    override suspend fun document(type: String, id: String, expand: String?): JsonObject =
        documentBody ?: notStubbed("document")

    // Всё остальное синхронизация вызывать не должна.
    override suspend fun assortment(filter: String, limit: Int): JsonObject = notStubbed("assortment")

    override suspend fun documents(
        type: String,
        filter: String,
        expand: String?,
        limit: Int,
    ): JsonObject {
        documentsFailure?.let { code ->
            throw HttpException(Response.error<JsonObject>(code, "Ошибка фильтрации".toResponseBody()))
        }
        val all = cardRows[type] ?: notStubbed("documents")
        // Как настоящий сервер: фильтр — условия через `;`, в каждом условии обязателен оператор
        // (`id=<uuid>`). Голый UUID после `;` — 412 «отсутствует оператор».
        val ids = filter.split(';').filter { it.isNotBlank() }.map { condition ->
            val eq = condition.indexOf('=')
            if (eq <= 0) throw HttpException(
                Response.error<JsonObject>(
                    412,
                    "Ошибка фильтрации. Ошибка разбора фильтра: «$condition» — отсутствует оператор".toResponseBody(),
                ),
            )
            condition.substring(eq + 1)
        }.toSet()
        val filtered = all.filter { cardId(it) in ids }
        return page(filtered, 0, limit)
    }

    override suspend fun uoms(limit: Int): JsonObject = notStubbed("uoms")

    override suspend fun store(id: String): JsonObject = notStubbed("store")

    override suspend fun stock(
        filter: String,
        groupBy: String?,
        offset: Int,
        limit: Int,
    ): JsonObject {
        stockFilters += filter
        // Фильтр отчёта — условия через «;»: `store=<ссылка>;moment=<дата>`. Остатки в фейке не зависят от даты,
        // но сам moment запоминается в [stockFilters].
        val store = filter.split(';')
            .firstOrNull { it.startsWith("store=") }
            ?.removePrefix("store=")
            .orEmpty()
        if (stockIoFailures > 0) {
            stockIoFailures--
            throw IOException("обрыв связи")
        }
        if (stockRows.isEmpty()) notStubbed("stock")
        val all = stockRows[store].orEmpty()
        return page(all, offset, limit)
    }

    override suspend fun stores(offset: Int, limit: Int): JsonObject {
        if (storeRows.isEmpty()) notStubbed("stores")
        return page(storeRows, offset, limit)
    }

    override suspend fun assortmentPage(offset: Int, limit: Int): JsonObject {
        if (assortmentRows.isEmpty()) notStubbed("assortmentPage")
        return page(assortmentRows, offset, limit)
    }

    // ------------------------------------------------------------ ячейки хранения (1.15.0)

    /** Ячейки по складу: uuid склада → строки `entity/store/{id}/slots` (`id`, `name`). */
    private val slotRows = mutableMapOf<String, MutableList<JsonObject>>()

    /** Остатки по ячейкам: строки `report/stock/byslot/current` (`assortmentId`, `storeId`, `slotId`, `stock`). */
    private val bySlotRows = mutableListOf<JsonObject>()

    /** Фильтры всех вызовов `stockBySlot()` — для проверки, что склады спрашиваются пачками. */
    val bySlotFilters = mutableListOf<String>()

    fun withSlot(storeHref: String, id: String, name: String): FakeMoySkladApi = apply {
        val storeId = storeHref.substringBefore('?').substringAfterLast('/')
        slotRows.getOrPut(storeId) { mutableListOf() } += JsonObject().apply {
            addProperty("id", id)
            addProperty("name", name)
        }
    }

    fun withSlotStock(assortmentId: String, storeId: String, slotId: String, stock: Double): FakeMoySkladApi = apply {
        bySlotRows += JsonObject().apply {
            addProperty("assortmentId", assortmentId)
            addProperty("storeId", storeId)
            addProperty("slotId", slotId)
            addProperty("stock", stock)
        }
    }

    override suspend fun slots(id: String, offset: Int, limit: Int): JsonObject =
        page(slotRows[id].orEmpty(), offset, limit)

    override suspend fun stockBySlot(filter: String): JsonArray {
        bySlotFilters += filter
        val ids = filter.removePrefix("storeId=").split(',').map { it.trim() }.filter { it.isNotBlank() }
        return JsonArray().apply {
            bySlotRows.filter { it.str("storeId") in ids }.forEach { add(it.deepCopy()) }
        }
    }

    // ------------------------------------------------------------ служебное

    private fun record(body: JsonObject, target: String) {
        writes += body.deepCopy()
        writeTargets += target
        onWrite?.invoke(body)
    }

    private fun errorResponse(): JsonObject = JsonObject().apply {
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

    private fun assortmentHref(position: JsonObject): String? =
        position.obj("assortment")?.obj("meta")?.str("href")

    /** Строка позиции документа; [slotHref] — ячейка (`slot.meta.href`), если позиция лежит в ячейке. */
    private fun positionJson(
        href: String,
        quantity: Double,
        metaType: String,
        slotHref: String = "",
    ): JsonObject {
        val id = "pos${++sequence}"
        return JsonObject().apply {
            addProperty("id", id)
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
            if (slotHref.isNotBlank()) {
                add(
                    "slot",
                    JsonObject().apply {
                        add(
                            "meta",
                            JsonObject().apply {
                                addProperty("href", slotHref)
                                addProperty("type", "slot")
                                addProperty("mediaType", "application/json")
                            },
                        )
                    },
                )
            }
            addProperty("quantity", quantity)
        }
    }

    private fun cardId(card: JsonObject): String =
        card.obj("meta")?.str("href").orEmpty().substringBefore('?').substringAfterLast('/')

    private fun page(rows: List<JsonObject>, offset: Int, limit: Int): JsonObject =
        JsonObject().apply {
            add(
                "rows",
                JsonArray().apply {
                    rows.drop(offset).take(limit).forEach { add(it.deepCopy()) }
                },
            )
        }

    private fun notStubbed(method: String): Nothing =
        throw IllegalStateException("FakeMoySkladApi.$method не ожидался в этом тесте")

    companion object {
        /** Адрес записи для новой строки: у неё ещё нет `id`. */
        const val NEW_POSITION = "new"

        private const val DOC_URL = "https://api.moysklad.ru/api/remap/1.2/entity/move/doc-1"
    }
}
