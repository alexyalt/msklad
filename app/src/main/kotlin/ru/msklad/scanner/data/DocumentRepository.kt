package ru.msklad.scanner.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.delay
import ru.msklad.scanner.api.ApiException
import ru.msklad.scanner.api.MoySkladApi
import ru.msklad.scanner.api.apiCall
import ru.msklad.scanner.api.href
import ru.msklad.scanner.api.isRateLimited
import ru.msklad.scanner.api.metaType
import ru.msklad.scanner.api.obj
import ru.msklad.scanner.api.rows
import ru.msklad.scanner.api.str

/** Результат загрузки локальной базы: остатки двух складов перемещения. */
data class BaseLoad(
    val sourceName: String,
    val targetName: String,
    val items: List<OfflineItem>,
)

/** Итог пакетной отправки одного документа. */
data class PushReport(
    val sent: Int = 0,
    val confirmed: Int = 0,
    val failed: List<FailedLine> = emptyList(),
    val unconfirmed: List<JournalEntry> = emptyList(),
)

/** Строка, которую сервер или проверка доставки отклонили, с причиной. */
data class FailedLine(val entry: JournalEntry, val reason: String)

/**
 * Вся работа с МойСклад: документы, локальная база остатков, пакетная запись позиций
 * и проверка доставки.
 *
 * Пакетная отправка — главное отличие 1.8.0-lite: вместо двух запросов на каждую строку
 * (GET документа + PUT документа) выполняется один GET позиций, затем по одному PATCH на пачку
 * товаров и один контрольный GET. При лимите 2 запроса в секунду это разница между
 * «50 сканов = 100 секунд» и «50 сканов = 3 секунды».
 */
class DocumentRepository(private val api: MoySkladApi) {

    private var uomCache: Map<String, String>? = null

    // ---------------------------------------------------------------- документы

    suspend fun findDocument(type: DocumentType, numberOrId: String): DocInfo = apiCall {
        val input = numberOrId.trim()
        if (input.isEmpty()) throw ApiException(emptyMessage(type))
        val doc = if (UUID_REGEX.matches(input)) {
            requestDocument(type, input.lowercase())
        } else {
            val found = requestList(type, "name=$input").rows().firstOrNull()
                ?: throw ApiException(notFoundMessage(type, input))
            requestDocument(type, found.str("id").orEmpty())
        }
        toDocInfo(type, doc)
    }

    suspend fun document(type: DocumentType, id: String): JsonObject = apiCall {
        api.document(type.apiName, id)
    }

    private suspend fun requestDocument(type: DocumentType, id: String): JsonObject = try {
        api.document(type.apiName, id)
    } catch (e: retrofit2.HttpException) {
        when (e.code()) {
            404 -> throw ApiException(notFoundMessage(type, id))
            400 -> throw ApiException(badRequestMessage(type))
            else -> throw e
        }
    }

    private suspend fun requestList(type: DocumentType, filter: String): JsonObject = try {
        api.documents(type.apiName, filter)
    } catch (e: retrofit2.HttpException) {
        if (e.code() == 400) api.documents(type.apiName, filter) else throw e
    }

    private suspend fun toDocInfo(type: DocumentType, doc: JsonObject): DocInfo {
        val id = doc.str("id")
        if (id.isNullOrBlank()) throw ApiException(notFoundMessage(type, ""))
        val name = doc.str("name").orEmpty()
        val store = storeRef(doc.obj("store"), type, "склад")
        val target = if (type.hasTarget) storeRef(doc.obj("target"), type, "склад-получатель") else null
        return DocInfo(type = type, id = id, name = name, store = store, target = target)
    }

    private suspend fun storeRef(element: JsonObject?, type: DocumentType, field: String): StoreRef {
        val href = element?.href()
            ?: throw ApiException("В документе «${title(type)}» не указан $field")
        val name = element.str("name")?.takeIf { it.isNotBlank() } ?: storeName(href)
        return StoreRef(href, name)
    }

    private suspend fun storeName(href: String): String = try {
        api.store(href.substringAfterLast('/')).str("name").orEmpty()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        ""
    }

    // ---------------------------------------------------------------- локальная база

    /**
     * Собирает локальную базу: остатки склада-источника и склада-получателя перемещения.
     *
     * В базу попадают только товары с положительным остатком: в рабочей базе тысячи товаров
     * и несколько складов, тянуть всю номенклатуру ради сканера бессмысленно и дорого.
     */
    suspend fun loadBase(move: DocInfo): BaseLoad = apiCall {
        val target = move.target
            ?: throw ApiException("В перемещении не указан склад-получатель")
        val sourceRows = stockRows(move.store.href)
        val targetRows = stockRows(target.href)
        val items = LinkedHashMap<String, OfflineItem>(sourceRows.size + targetRows.size)
        for ((href, row) in sourceRows) {
            items[href] = OfflineItem(
                href = href,
                name = row.name,
                code = row.code,
                article = row.article,
                barcode = row.barcodes.firstOrNull().orEmpty(),
                barcodes = row.barcodes,
                uom = row.uom,
                metaType = row.metaType,
                sourceQty = row.qty,
                targetQty = 0.0,
            )
        }
        for ((href, row) in targetRows) {
            val exist = items[href]
            items[href] = if (exist == null) {
                OfflineItem(
                    href = href,
                    name = row.name,
                    code = row.code,
                    article = row.article,
                    barcode = row.barcodes.firstOrNull().orEmpty(),
                    barcodes = row.barcodes,
                    uom = row.uom,
                    metaType = row.metaType,
                    sourceQty = 0.0,
                    targetQty = row.qty,
                )
            } else {
                exist.copy(targetQty = row.qty)
            }
        }
        BaseLoad(
            sourceName = move.store.name,
            targetName = target.name,
            items = items.values.toList(),
        )
    }

    private data class StockRow(
        val name: String,
        val code: String,
        val article: String,
        val barcodes: List<String>,
        val uom: String,
        val metaType: String,
        val qty: Double,
    )

    private suspend fun stockRows(storeHref: String): Map<String, StockRow> {
        val result = LinkedHashMap<String, StockRow>()
        var offset = 0
        while (true) {
            val rows = api.stock(filter = "store=$storeHref", offset = offset, limit = PAGE_LIMIT).rows()
            for (row in rows) {
                // В отчёте report/stock/all строка описывает товар напрямую: href лежит в meta.href,
                // поля assortment в ответе нет.
                val href = row.obj("assortment")?.href() ?: row.href() ?: continue
                val previous = result[href]
                result[href] = StockRow(
                    name = row.str("name") ?: previous?.name.orEmpty(),
                    code = row.str("code") ?: previous?.code.orEmpty(),
                    article = row.str("article") ?: previous?.article.orEmpty(),
                    barcodes = barcodes(row).ifEmpty { previous?.barcodes.orEmpty() },
                    uom = uomName(row.obj("uom")).ifBlank { previous?.uom.orEmpty() },
                    metaType = row.metaType() ?: previous?.metaType ?: "product",
                    qty = (previous?.qty ?: 0.0) + row.stockQuantity(),
                )
            }
            if (rows.size < PAGE_LIMIT) break
            offset += PAGE_LIMIT
            if (offset >= MAX_PAGES * PAGE_LIMIT) break
        }
        return result.filterValues { it.qty > EPSILON }
    }

    private fun barcodes(row: JsonObject): List<String> {
        val element = row.get("barcodes") ?: return emptyList()
        if (!element.isJsonArray) return emptyList()
        return element.asJsonArray.mapNotNull { item ->
            val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            BARCODE_FIELDS.firstNotNullOfOrNull { obj.str(it)?.takeIf(String::isNotBlank) }
        }.distinct()
    }

    private fun JsonObject.stockQuantity(): Double = when {
        has("stock") -> get("stock").asDouble
        has("quantity") -> get("quantity").asDouble
        has("availableStock") -> get("availableStock").asDouble
        else -> 0.0
    }

    private suspend fun uomName(element: JsonObject?): String {
        element?.str("name")?.takeIf { it.isNotBlank() }?.let { return it }
        val fromDictionary = element?.href()?.let { href ->
            uomDictionary()[href.substringAfterLast('/')]
        }.orEmpty()
        return fromDictionary.ifBlank { DEFAULT_UOM }
    }

    private suspend fun uomDictionary(): Map<String, String> {
        uomCache?.let { return it }
        val map = HashMap<String, String>()
        runCatching {
            val rows = api.uoms(limit = UOM_LIMIT).rows()
            for (row in rows) {
                val id = row.str("id") ?: row.href()?.substringAfterLast('/') ?: continue
                val name = row.str("name").orEmpty()
                if (name.isNotBlank()) map[id] = name
            }
        }
        uomCache = map
        return map
    }

    // ---------------------------------------------------------------- позиции

    /** Все позиции документа постранично, с раскрытым товаром. */
    // ---------------------------------------------------------------- печать этикеток

    /**
     * Поиск товара по точному коду, артикулу или штрихкоду — для экрана печати этикеток.
     * Параметр `search` не используем: он отдаёт частичные совпадения и легко находит чужой товар.
     */
    suspend fun lookupProduct(code: String): ProductInfo = apiCall {
        val trimmed = code.trim()
        val product = findProduct(trimmed)
        ProductInfo(
            name = product.str("name").orEmpty(),
            code = product.str("code").orEmpty(),
            uom = uomName(product.obj("uom")),
        )
    }

    private suspend fun findProduct(code: String): JsonObject {
        for (field in SEARCH_FIELDS) {
            val row = try {
                api.assortment(filter = "$field=$code").rows().firstOrNull()
            } catch (e: retrofit2.HttpException) {
                // 400 — поле не поддерживает такой фильтр; пробуем следующее.
                if (e.code() == 400) null else throw e
            }
            if (row != null) return row
        }
        throw ApiException("Товар с кодом или штрихкодом «$code» не найден")
    }

    suspend fun positions(type: DocumentType, id: String): List<JsonObject> = apiCall {
        val result = mutableListOf<JsonObject>()
        var offset = 0
        while (true) {
            val rows = api.positions(type.apiName, id, offset = offset, limit = PAGE_LIMIT).rows()
            result.addAll(rows)
            if (rows.size < PAGE_LIMIT) break
            offset += PAGE_LIMIT
            if (offset >= MAX_PAGES * PAGE_LIMIT) break
        }
        result
    }

    /** Количества по товарам: сумма по всем строкам документа. */
    fun quantities(positions: List<JsonObject>): Map<String, Double> {
        val result = HashMap<String, Double>(positions.size)
        for (position in positions) {
            val href = position.obj("assortment")?.href() ?: continue
            val qty = position.get("quantity")?.asDouble ?: 0.0
            result[href] = (result[href] ?: 0.0) + qty
        }
        return result
    }

    /**
     * Записывает пачку целевых количеств одним PATCH документа.
     *
     * В теле только позиции этой пачки: существующая адресуется своим `meta` (он пришёл вместе
     * с позициями, поэтому тип ссылки заведомо верный), новая — `assortment.meta` товара.
     * Остальные позиции документа PATCH не трогает: правки из веб-интерфейса и со второго ТСД
     * не затираются, а размер запроса не растёт вместе с числом позиций в накладной.
     *
     * Количество абсолютное — сервер получает готовое значение, а не приращение, поэтому
     * повторная отправка той же пачки не меняет результат.
     *
     * Несколько строк одного товара. Обновить их одним PATCH нельзя — у каждой свой `meta`,
     * а запись в одну из них потеряла бы количество второй. Поэтому целевое количество
     * раскладывается так: в первую строку идёт `цель − то, что лежит в остальных` (они
     * остаются нетронутыми), и в сумме документ даёт ровно цель. Так срабатывает правка
     * документа с компьютера: добавили туда тот же товар отдельной строкой — приложение
     * допишет своё в первую, а не заведёт третью.
     *
     * Возвращает товары, которые всё же не отправлены: если после вычета остальных строк
     * количество не положительное, свести строки может только человек — такая строка
     * уходит в ошибку с пояснением.
     */
    suspend fun putPositions(
        type: DocumentType,
        id: String,
        existing: List<JsonObject>,
        targets: Map<String, Double>,
        metaTypes: Map<String, String>,
    ): Set<String> = apiCall {
        val byHref = existing.groupBy { position -> position.obj("assortment")?.href() ?: "" }
        val duplicates = HashSet<String>()

        val positions = JsonArray()
        for ((href, target) in targets) {
            val rows = byHref[href].orEmpty()
            val quantity = amountFor(rows, target)
            if (quantity <= 0.0) {
                duplicates.add(href)
                continue
            }
            val meta = rows.firstOrNull()?.obj("meta")
            positions.add(
                JsonObject().apply {
                    if (meta != null) add("meta", meta) else add("assortment", assortmentLink(href, metaTypes[href] ?: "product"))
                    addProperty("quantity", quantity)
                }
            )
        }
        if (positions.size() == 0) return@apiCall duplicates

        val body = JsonObject().apply { add("positions", positions) }
        val response = api.updateDocument(type.apiName, id, body)
        // 200 с errors внутри — не успех: иначе строки уйдут в «отправлено» и разбирательство
        // отложится до сверки в конце.
        errorMessageOf(response)?.let { message -> throw ApiException(message) }
        duplicates
    }

    /** Проверка доставки: читает документ заново и возвращает фактические количества. */
    suspend fun deliveredQuantities(type: DocumentType, id: String): Map<String, Double> =
        quantities(positions(type, id))

    /**
     * Сколько записать в первую строку товара, чтобы в документе в сумме получилось [target].
     *
     * Одна строка — это и есть целевое количество. Несколько — остальные останутся как есть,
     * поэтому из цели вычитается всё, что лежит в них, начиная со второй строки.
     */
    private fun amountFor(rows: List<JsonObject>, target: Double): Double {
        if (rows.size <= 1) return target
        return target - rows.drop(1).sumOf { position ->
            position.get("quantity")?.asDouble ?: 0.0
        }
    }

    /** Meta-ссылка на новый товар для позиции документа. */
    private fun assortmentLink(href: String, metaType: String): JsonObject =
        JsonObject().apply {
            add(
                "meta",
                JsonObject().apply {
                    addProperty("href", href)
                    addProperty("type", metaType)
                    addProperty("mediaType", "application/json")
                }
            )
        }

    /** Первое сообщение из `errors` ответа МойСклад, если оно там есть. */
    private fun errorMessageOf(response: JsonObject): String? {
        val errors = response.get("errors") ?: return null
        if (!errors.isJsonArray) return null
        val first = errors.asJsonArray.firstOrNull() ?: return null
        val message = first.takeIf { it.isJsonObject }?.asJsonObject?.str("error")
        return message?.takeIf { it.isNotBlank() }
    }

    /** Запрос с повтором на лимит частоты: 429 не должен терять пакет. */
    suspend fun <T> withRateLimitRetry(attempts: Int = RATE_LIMIT_RETRIES, block: suspend () -> T): T {
        var attempt = 0
        while (true) {
            try {
                return block()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!e.isRateLimited || attempt >= attempts) throw e
                attempt++
                delay(RATE_LIMIT_PAUSE_MS * attempt)
            }
        }
    }

    private fun title(type: DocumentType): String = when (type) {
        DocumentType.MOVE -> "Перемещение"
        DocumentType.SUPPLY -> "Оприходование"
        DocumentType.LOSS -> "Списание"
    }

    private fun emptyMessage(type: DocumentType) = "Укажите номер или ID документа «${title(type)}»"

    private fun badRequestMessage(type: DocumentType) =
        "МойСклад не принял запрос документа «${title(type)}»"

    private fun notFoundMessage(type: DocumentType, input: String) =
        if (input.isBlank()) "Документ «${title(type)}» не найден"
        else "Документ «${title(type)}» «$input» не найден"

    private companion object {
        val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        const val PAGE_LIMIT = 1000
        const val MAX_PAGES = 50
        const val UOM_LIMIT = 1000
        const val DEFAULT_UOM = "шт"
        const val RATE_LIMIT_RETRIES = 3
        const val RATE_LIMIT_PAUSE_MS = 1000L
        const val EPSILON = 1e-9
        val BARCODE_FIELDS = listOf("code", "barcode", "value")

        /** Поля, по которым ищем товар точным фильтром на экране печати этикеток. */
        val SEARCH_FIELDS = listOf("code", "article", "barcode")
    }
}
