package ru.msklad.scanner.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import java.io.IOException
import kotlinx.coroutines.delay
import kotlin.math.abs
import ru.msklad.scanner.api.ApiException
import ru.msklad.scanner.api.MoySkladApi
import ru.msklad.scanner.api.abortsBatch
import ru.msklad.scanner.api.apiCall
import ru.msklad.scanner.api.href
import ru.msklad.scanner.api.isRateLimited
import ru.msklad.scanner.api.metaType
import ru.msklad.scanner.api.number
import ru.msklad.scanner.api.obj
import ru.msklad.scanner.api.parentHref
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
 * Итог записи пачки: что сервер не принял.
 *
 * [duplicates] — в документе несколько строк товара, и целевое количество меньше того, что уже
 * лежит в остальных; [failures] — отказ сервера по товару с причиной. В обоих случаях строки
 * журнала остаются открытыми, остальные товары пачки записываются дальше.
 */
data class WriteReport(
    val duplicates: Set<String> = emptySet(),
    val failures: Map<String, String> = emptyMap(),
) {
    /** Товары, которые сервер не записал. */
    val rejected: Set<String> get() = duplicates + failures.keys
}

/**
 * Вся работа с МойСклад: документы, локальная база остатков, пакетная запись позиций
 * и проверка доставки.
 *
 * Пакетная отправка: вместо двух запросов на каждую строку (GET документа + PUT документа)
 * выполняется один GET позиций, затем адресная запись количества по каждой позиции пачки
 * (`PUT .../positions/{id}`) и один контрольный GET. Пачка экономит чтения и сверку, но не
 * записи: адресная запись — единственный способ, который API 1.2 вообще принимает.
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
        toDocInfo(type, doc, input)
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

    private suspend fun toDocInfo(type: DocumentType, doc: JsonObject, input: String = ""): DocInfo {
        val id = doc.str("id")
        if (id.isNullOrBlank()) throw ApiException(notFoundMessage(type, ""))
        val name = doc.str("name").orEmpty()
        val store = storeRef(firstRef(doc, SOURCE_FIELDS.getValue(type)), type, "склад")
        val target = if (type.hasTarget) storeRef(firstRef(doc, TARGET_FIELDS.getValue(type)), type, "склад-получатель") else null
        return DocInfo(
            type = type,
            id = id,
            name = name,
            store = store,
            target = target,
            moment = doc.str("moment")?.takeIf { it.isNotBlank() },
            input = input.trim().takeIf { it.isNotEmpty() },
        )
    }

    /**
     * Первое непустое поле из списка. Нужно из-за перемещения: `entity/move` отдаёт склады как
     * `sourceStore`/`targetStore`, а `store`/`target` в ответе `null`, тогда как у оприходования
     * и списания склад лежит именно в `store`. Откат на старое имя оставлен на случай, если
     * сервер начнёт отдавать оба.
     */
    private fun firstRef(doc: JsonObject, names: List<String>): JsonObject? =
        names.firstNotNullOfOrNull { name -> doc.obj(name) }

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
    suspend fun loadBase(move: DocInfo, onStage: (String) -> Unit = {}): BaseLoad = apiCall {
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
            items = fillBarcodes(items.values.toList(), onStage),
        )
    }

    /**
     * Тяжёлая загрузка по запросу из настроек: остатки по всем складам + вся номенклатура.
     *
     * Остатки по складам берутся тем же отчётом `report/stock/all` с фильтром `store=<ссылка>`, что и
     * [loadBase] (загрузка базы перемещения): по 1000 строк за 1–2 с на страницу. Отчёт
     * `report/stock/bystore` (все склады одной таблицей) не используется: сервер собирает его ~13 с
     * на страницу даже на 3000 товарах, и последовательные страницы упирались в таймаут чтения —
     * отсюда «Нет связи с сервером». Склады берутся из `entity/store` (архивные пропускаются),
     * названия, коды, артикулы и штрихкоды — из `entity/assortment` постранично; склейка — по ссылке
     * позиции. Нулевые и отрицательные остатки в справочник не попадают: вопрос «где лежит» и есть
     * ответ, а размер файла важнее.
     *
     * Это не [loadBase]: тот лёгкий и грузится часто, этот — редко и только по кнопке.
     */
    suspend fun loadStockDirectory(onStage: (String) -> Unit = {}): StockDirectory = apiCall {
        val storeNames = LinkedHashMap<String, String>()
        /** Склада-родители: у них есть вложенные склады, это только группировка, а не место хранения. */
        val parentHrefs = HashSet<String>()
        val quantities = LinkedHashMap<String, MutableMap<String, Double>>()
        val metaTypes = HashMap<String, String>()

        var offset = 0
        var pages = 0
        while (true) {
            val rows = withRetry { api.stores(offset = offset, limit = PAGE_LIMIT).rows() }
            for (row in rows) {
                if (row.get("archived")?.takeIf { it.isJsonPrimitive }?.asBoolean == true) continue
                val href = row.href() ?: continue
                storeNames[href] = row.str("name").orEmpty()
                row.parentHref()?.let { parentHrefs += it }
            }
            offset += rows.size
            pages++
            if (rows.size < PAGE_LIMIT) break
            if (pages >= MAX_PAGES) break
        }

        // Иерархия складов: остаток в отчёте виден и на верхних узлах, и на нижнем складе.
        // В справочник попадает только нижний уровень (у него нет вложенных складов).
        val leafStores = storeNames.filterKeys { it !in parentHrefs }

        for (storeHref in leafStores.keys) {
            offset = 0
            pages = 0
            while (true) {
                val rows = withRetry {
                    api.stock(filter = "store=$storeHref", offset = offset, limit = PAGE_LIMIT).rows()
                }
                for (row in rows) {
                    val href = row.href() ?: continue
                    row.metaType()?.takeIf { it.isNotBlank() }?.let { metaTypes[href] = it }
                    val stock = row.number("stock") ?: continue
                    if (abs(stock) > EPSILON) {
                        val perStore = quantities.getOrPut(href) { LinkedHashMap() }
                        perStore[storeHref] = (perStore[storeHref] ?: 0.0) + stock
                    }
                }
                offset += rows.size
                pages++
                onStage("Остатки по складам: ${quantities.size} позиций")
                if (rows.size < PAGE_LIMIT) break
                if (pages >= MAX_PAGES) break
            }
        }

        val items = LinkedHashMap<String, StockItem>()
        offset = 0
        pages = 0
        while (true) {
            val rows = withRetry { api.assortmentPage(offset = offset, limit = PAGE_LIMIT).rows() }
            for (row in rows) {
                val href = row.href() ?: continue
                items[href] = StockItem(
                    href = href,
                    name = row.str("name").orEmpty(),
                    code = row.str("code").orEmpty(),
                    article = row.str("article").orEmpty(),
                    barcodes = cardBarcodes(row),
                    uom = uomName(row.obj("uom")),
                    metaType = row.metaType() ?: metaTypes[href] ?: "product",
                    // Отрицательные остатки (перепродажи) в карточку не попадают: только что есть на складе.
                    stores = quantities[href].orEmpty().filterValues { it > EPSILON },
                )
            }
            offset += rows.size
            pages++
            onStage("Номенклатура: ${items.size} позиций")
            if (rows.size < PAGE_LIMIT) break
            if (pages >= MAX_PAGES) break
        }

        StockDirectory(
            savedAt = System.currentTimeMillis(),
            stores = leafStores.map { (href, name) -> StoreRef(href, name) }.sortedBy { it.name.lowercase() },
            items = items.values.toList(),
        )
    }

    /**
     * Повтор запроса при обрыве связи: тяжёлая загрузка идёт десятками страниц, и один сбой сети
     * не должен её ронять. Отказ сервера (HTTP-ошибка) не повторяется — он уходит в [apiCall].
     */
    private suspend fun <T> withRetry(block: suspend () -> T): T {
        var attempt = 1
        while (true) {
            try {
                return block()
            } catch (e: IOException) {
                if (attempt >= NETWORK_ATTEMPTS) throw e
                delay(NETWORK_RETRY_DELAY_MS * attempt)
                attempt++
            }
        }
    }

    /**
     * Дописывает штрихкоды из карточки товара: в отчёте `report/stock/all` штрихкодов нет,
     * поэтому без этого сканер в офлайне не находит товар по этикетке. Берём все штрихкоды карточки:
     * на товаре их часто несколько (внутренний код и EAN), а сканер ищет по любому с этикетки.
     *
     * Карточки читаются пачками по `filter=id=<uuid1>;id=<uuid2>;...` (каждый id — отдельным условием): по одному запросу
     * на товар при лимите 2 запроса в секунду загрузка базы с тысячами позиций шла бы минутами.
     * Голый UUID после `;` без `id=` сервер не разбирает — 412 «Ошибка разбора фильтра ... отсутствует оператор».
     */
    private suspend fun fillBarcodes(items: List<OfflineItem>, onStage: (String) -> Unit): List<OfflineItem> {
        val missing = items.filter { it.allBarcodes.isEmpty() }
        if (missing.isEmpty()) return items

        val found = HashMap<String, List<String>>()
        var processed = 0
        for ((type, group) in missing.groupBy { it.metaType.ifBlank { "product" } }) {
            for (chunk in group.chunked(BARCODE_BATCH)) {
                val ids = chunk.mapNotNull { uuidOf(it.href) }.distinct()
                if (ids.isNotEmpty()) {
                    val filter = ids.joinToString(";") { "id=$it" }
                    val rows = try {
                        api.documents(type, filter, null, BARCODE_BATCH).rows()
                    } catch (e: retrofit2.HttpException) {
                        // 400/404/412 на фильтр — не повод валить загрузку базы: остальные данные уже есть.
                        if (e.code() == 400 || e.code() == 404 || e.code() == 412) emptyList() else throw e
                    }
                    for (row in rows) {
                        val href = row.href() ?: continue
                        val list = cardBarcodes(row)
                        if (list.isNotEmpty()) found[href] = list
                    }
                }
                processed += chunk.size
                onStage("Загружаем штрихкоды: $processed из ${missing.size}")
            }
        }
        if (found.isEmpty()) return items
        return items.map { item ->
            if (item.allBarcodes.isNotEmpty()) return@map item
            val list = found[item.href] ?: return@map item
            item.copy(barcode = list.first(), barcodes = list)
        }
    }

    /**
     * Все штрихкоды карточки товара: массив `barcodes` в порядке карточки плюс поле `barcode`, если есть.
     * В API 1.2 штрихкод — это объект с полем по формату (`ean13`, `ean8`, `code128`, `gtin`, `upc`),
     * а не `{code: ...}`: из-за чтения одного `code` догонка из 1.9.x не находила ни одного штрихкода.
     */
    private fun cardBarcodes(card: JsonObject): List<String> {
        val result = barcodes(card).toMutableList()
        card.str("barcode")?.takeIf { it.isNotBlank() }?.let { if (it !in result) result.add(it) }
        return result
    }

    private fun uuidOf(href: String): String? {
        val id = href.substringBefore('?').substringAfterLast('/')
        return id.takeIf { UUID_REGEX.matches(it) }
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
            if (item.isJsonPrimitive) {
                return@mapNotNull runCatching { item.asString }.getOrNull()?.takeIf { it.isNotBlank() }
            }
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
     * Записывает пачку целевых количеств: по одному запросу на товар, адресно в его позицию.
     *
     * Почему не пачкой. PATCH в API 1.2 нет (405/1039), а `PUT` всего документа заменяет набор
     * позиций целиком и стирает то, что успели добавить из веб-интерфейса или со второго ТСД.
     * Поэтому существующая позиция обновляется `PUT entity/{type}/{id}/positions/{positionId}`
     * с телом `{"quantity": N}`, а товар, которого в документе ещё нет, заводится через
     * `POST entity/{type}/{id}/positions`. Меняется ровно одна строка — чужие правки целы.
     *
     * Количество абсолютное — сервер получает готовое значение, а не приращение, поэтому
     * повторная отправка той же пачки не меняет результат: обрыв посреди пачки не удваивает
     * количество, а досланное после перезапуска перезаписывает то же число.
     *
     * Цена: запрос на товар, а не на пачку. При лимите МойСклада 2 запроса в секунду пачка из
     * 25 позиций идёт около 12 секунд, раньше на неё уходил один запрос. Без адресной записи
     * строки вообще не доезжают до документа, так что выбора нет.
     *
     * Несколько строк одного товара. Обновить их пачкой нельзя — у каждой свой `id`. Целевое
     * количество раскладывается так: в первую строку идёт `цель − то, что лежит в остальных`
     * (они остаются нетронутыми), и в сумме документ даёт ровно цель. Так срабатывает правка
     * документа с компьютера: добавили туда тот же товар отдельной строкой — приложение
     * допишет своё в первую, а не заведёт третью.
     *
     * Возвращает товары, которые сервер не записал: `duplicates` — строк несколько и цель
     * меньше остальных, `failures` — отказ сервера с причиной. Их строки журнала остаются
     * открытыми, остальные товары пачки пишутся дальше.
     */
    suspend fun putPositions(
        type: DocumentType,
        id: String,
        existing: List<JsonObject>,
        targets: Map<String, Double>,
        metaTypes: Map<String, String>,
    ): WriteReport {
        val byHref = existing.groupBy { position -> position.obj("assortment")?.href() ?: "" }
        val duplicates = HashSet<String>()
        val failures = LinkedHashMap<String, String>()

        for ((href, target) in targets) {
            val rows = byHref[href].orEmpty()
            val quantity = amountFor(rows, target)
            if (quantity <= 0.0) {
                duplicates.add(href)
                continue
            }
            try {
                val positionId = rows.firstOrNull()?.str("id")
                val response = apiCall {
                    if (positionId != null) {
                        api.updatePosition(type.apiName, id, positionId, quantityBody(quantity))
                    } else {
                        api.addPosition(
                            type.apiName,
                            id,
                            newPositionBody(href, metaTypes[href] ?: "product", quantity),
                        )
                    }
                }
                // 200 с errors внутри — не успех: иначе строка уйдёт в «отправлено» и разбирательство
                // отложится до сверки в конце.
                errorMessageOf(response)?.let { message -> throw ApiException(message) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Нет связи, лимит частоты, отказ в доступе — это не про товар, продолжать нельзя.
                if (e.abortsBatch || e.isRateLimited) throw e
                // Отказ по конкретному товару: остальные товары пачки пишем дальше.
                failures[href] = reasonOf(e)
            }
        }
        return WriteReport(duplicates, failures)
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

    /** Тело адресной записи: сервер получает абсолютное количество, а не приращение. */
    private fun quantityBody(quantity: Double): JsonObject =
        JsonObject().apply { addProperty("quantity", quantity) }

    /** Тело новой позиции: товар, которого в документе ещё нет, и количество. */
    private fun newPositionBody(href: String, metaType: String, quantity: Double): JsonObject =
        JsonObject().apply {
            add("assortment", assortmentLink(href, metaType))
            addProperty("quantity", quantity)
        }

    /** Причина отказа по конкретному товару — так, как её увидит кладовщик в красной строке. */
    private fun reasonOf(e: Exception): String =
        (e as? ApiException)?.message ?: e.message ?: e::class.java.simpleName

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
        const val BARCODE_BATCH = 50
        const val DEFAULT_UOM = "шт"
        const val RATE_LIMIT_RETRIES = 3
        const val RATE_LIMIT_PAUSE_MS = 1000L
        const val NETWORK_ATTEMPTS = 3
        const val NETWORK_RETRY_DELAY_MS = 700L
        const val EPSILON = 1e-9
        /** Поля штрихкода в API 1.2: объект `barcodes[]` хранит значение в поле своего формата. */
        val BARCODE_FIELDS = listOf("ean13", "ean8", "code128", "gtin", "upc", "code", "barcode", "value")

        /**
         * Где в ответе документа лежит склад. У перемещения это `sourceStore`, у оприходования
         * и списания — `store`; старые имена оставлены запасным вариантом.
         */
        val SOURCE_FIELDS = mapOf(
            DocumentType.MOVE to listOf("sourceStore", "store"),
            DocumentType.SUPPLY to listOf("store", "sourceStore"),
            DocumentType.LOSS to listOf("store", "sourceStore"),
        )

        /** Склад-получатель есть только у перемещения: `targetStore`, в старом виде — `target`. */
        val TARGET_FIELDS = mapOf(
            DocumentType.MOVE to listOf("targetStore", "target"),
        )

        /** Поля, по которым ищем товар точным фильтром на экране печати этикеток. */
        val SEARCH_FIELDS = listOf("code", "article", "barcode")
    }
}
