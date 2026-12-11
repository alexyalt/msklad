package ru.msklad.scanner.data

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import ru.msklad.scanner.api.ApiException
import ru.msklad.scanner.api.MoySkladApi
import ru.msklad.scanner.api.apiCall
import ru.msklad.scanner.api.href
import ru.msklad.scanner.api.metaType
import ru.msklad.scanner.api.obj
import ru.msklad.scanner.api.rows
import ru.msklad.scanner.api.str
import ru.msklad.scanner.api.abortsBatch
import ru.msklad.scanner.api.isRateLimited
import ru.msklad.scanner.api.mayHaveApplied
import java.util.Date

/** Строка очереди, которую сервер отверг (логическая ошибка), с текстом причины. */
data class FailedLine(val line: PendingLine, val reason: String)

/**
 * Итог выгрузки офлайн-очереди: сколько строк ушло, какие пропущены (не задан документ)
 * и какие отвергнуты сервером (например, «недостаточно товара»). Отвергнутые остаются в очереди.
 */
data class SyncOutcome(
    val sent: Int,
    val skipped: List<PendingLine>,
    val failed: List<FailedLine> = emptyList(),
)

class DocumentRepository(private val api: MoySkladApi) {

    private var uomCache: Map<String, String>? = null

    // ---------------------------------------------------------------- документы

    suspend fun findDocument(type: DocumentType, numberOrId: String): DocInfo = apiCall {
        val input = numberOrId.trim()
        if (input.isEmpty()) throw emptyMessage(type)
        val doc = if (UUID_REGEX.matches(input)) {
            requestDocument(type, input.lowercase())
        } else {
            val found = requestList(type, "name=$input").rows().firstOrNull()
                ?: throw notFound(type)
            // Строка списка может не содержать раскрытых складов — дочитываем документ целиком.
            requestDocument(type, found.str("id").orEmpty())
        }
        toDocInfo(type, doc)
    }

    /**
     * У `move` склады раскрываются через expand, у `enter` и `loss` expand может не поддерживаться.
     * На 400 повторяем запрос без раскрытия — имя склада тогда дочитаем отдельно.
     */
    private suspend fun requestDocument(type: DocumentType, id: String): JsonObject = try {
        api.document(type.apiName, id, expand(type))
    } catch (e: retrofit2.HttpException) {
        when (e.code()) {
            404 -> throw notFound(type)
            400 -> api.document(type.apiName, id, null)
            else -> throw e
        }
    }

    private suspend fun requestList(type: DocumentType, filter: String): JsonObject = try {
        api.documents(type.apiName, filter, expand(type))
    } catch (e: retrofit2.HttpException) {
        if (e.code() == 400) api.documents(type.apiName, filter, null) else throw e
    }

    private suspend fun toDocInfo(type: DocumentType, doc: JsonObject): DocInfo {
        val id = doc.str("id")
        if (id.isNullOrBlank()) throw notFound(type)
        val name = doc.str("name").orEmpty()
        return if (type.hasTarget) {
            DocInfo(type, id, name, doc.store("sourceStore", type), doc.store("targetStore", type))
        } else {
            DocInfo(type, id, name, doc.store("store", type))
        }
    }

    private fun expand(type: DocumentType): String =
        if (type.hasTarget) "sourceStore,targetStore" else "store"

    // ---------------------------------------------------------------- позиции документа

    suspend fun addItem(doc: DocInfo, code: String, quantity: Double): AddResult = apiCall {
        addToDocument(doc, findProduct(code.trim()), quantity)
    }

    suspend fun addItemByHref(doc: DocInfo, productHref: String, quantity: Double): AddResult = apiCall {
        // Фильтр id= принимает только UUID, полный href даёт 400 (ошибка 1014).
        val product = api.assortment(filter = "id=${uuidOf(productHref)}").rows().firstOrNull()
            ?: throw ApiException("Товар не найден на сервере МойСклад")
        addToDocument(doc, product, quantity)
    }

    private suspend fun addToDocument(doc: DocInfo, product: JsonObject, quantity: Double): AddResult {
        val type = product.metaType()
        if (type != "product" && type != "variant") {
            throw ApiException("Позиция «${product.str("name").orEmpty()}» не является товаром или модификацией")
        }
        val productHref = product.href() ?: throw ApiException("У товара нет ссылки meta")
        val uom = uomName(product.obj("uom"))

        val docJson = api.document(doc.type.apiName, doc.id, "positions")
        val applied = docJson.get("applicable")?.takeIf { it.isJsonPrimitive }?.asBoolean ?: false
        // В проведённом документе его позиции уже учтены в остатках, в непроведённом — нет.
        val notYetInStock = if (applied) 0.0 else quantityInDocument(docJson, productHref)

        val storeStock = stock(type, productHref, doc.store.href)
        val sourceAfter: Double
        val targetAfter: Double
        val storeBefore: Double = when (doc.type) {
            DocumentType.MOVE -> storeStock - notYetInStock
            DocumentType.LOSS -> storeStock - notYetInStock
            DocumentType.SUPPLY -> storeStock + notYetInStock
        }

        when (doc.type) {
            DocumentType.MOVE -> {
                if (quantity > storeBefore + EPSILON) throw insufficient(storeBefore)
                val target = doc.target ?: throw ApiException("В перемещении не указан целевой склад")
                val targetStock = stock(type, productHref, target.href) + notYetInStock
                sourceAfter = storeBefore - quantity
                targetAfter = targetStock + quantity
            }

            DocumentType.LOSS -> {
                if (quantity > storeBefore + EPSILON) throw insufficient(storeBefore)
                sourceAfter = storeBefore - quantity
                targetAfter = 0.0
            }

            DocumentType.SUPPLY -> {
                sourceAfter = storeBefore + quantity
                targetAfter = 0.0
            }
        }

        val positions = mergePosition(docJson, product, productHref, quantity)
        api.updateDocument(doc.type.apiName, doc.id, JsonObject().apply { add("positions", positions) })

        return AddResult(
            docType = doc.type,
            productName = product.str("name").orEmpty(),
            productCode = product.str("code").orEmpty(),
            productHref = productHref,
            quantity = quantity,
            uom = uom,
            sourceAfter = sourceAfter,
            targetAfter = targetAfter,
            storeBefore = storeBefore,
        )
    }

    suspend fun removeQuantity(doc: DocInfo, productHref: String, productName: String, quantity: Double) = apiCall {
        val document = api.document(doc.type.apiName, doc.id, "positions")
        val positions = JsonArray()
        var found = false
        var left = quantity
        for (position in document.obj("positions")?.rows().orEmpty()) {
            val copy = position.deepCopy()
            // Один товар может стоять в документе несколькими строками: вычитаем по порядку,
            // пока не израсходуем отменяемое количество.
            if (left > EPSILON && copy.obj("assortment")?.href() == productHref) {
                found = true
                val current = copy.get("quantity")?.asDouble ?: 0.0
                val rest = current - left
                left -= current
                if (rest > EPSILON) {
                    copy.addProperty("quantity", rest)
                } else {
                    continue
                }
            }
            positions.add(copy)
        }
        if (!found) throw ApiException("Позиции «$productName» уже нет в документе")
        api.updateDocument(doc.type.apiName, doc.id, JsonObject().apply { add("positions", positions) })
    }

    suspend fun lookupProduct(code: String): ProductInfo = apiCall {
        val product = findProduct(code.trim())
        ProductInfo(
            name = product.str("name").orEmpty(),
            code = product.str("code").orEmpty(),
            uom = uomName(product.obj("uom")),
        )
    }

    // ---------------------------------------------------------------- офлайн-снимок

    suspend fun loadSnapshot(move: DocInfo, supply: DocInfo?, loss: DocInfo?): OfflineSnapshot = apiCall {
        val target = move.target ?: throw ApiException("В перемещении не указан целевой склад")
        val sourceRows = stockRows(move.store.href)
        val targetRows = stockRows(target.href)

        // Позиции документов корректировки тоже держим в индексе: товар может быть в документе,
        // но уже отсутствовать в остатках склада.
        val docRows = LinkedHashMap<String, Double>()
        for (doc in listOfNotNull(supply, loss)) {
            val positions = try {
                documentPositions(doc.type, doc.id)
            } catch (e: retrofit2.HttpException) {
                if (e.code() == 404) emptyMap() else throw e
            }
            positions.forEach { (href, qty) -> docRows[href] = (docRows[href] ?: 0.0) + qty }
        }

        val hrefs = LinkedHashSet<String>()
        hrefs.addAll(sourceRows.keys)
        hrefs.addAll(targetRows.keys)
        hrefs.addAll(docRows.keys)
        val info = assortmentInfo(hrefs.toList())

        val items = hrefs.mapNotNull { href ->
            val source = sourceRows[href]
            val targetRow = targetRows[href]
            // В снимок идёт товар с положительным остатком хотя бы на одном из двух складов
            // перемещения либо позиция документа корректировки. Нулевые остатки отбрасываем.
            if (href !in docRows &&
                (source?.qty ?: 0.0) <= EPSILON &&
                (targetRow?.qty ?: 0.0) <= EPSILON
            ) {
                return@mapNotNull null
            }
            val known = info[href]
            OfflineItem(
                href = href,
                name = known?.name?.takeIf(String::isNotBlank) ?: source?.name ?: targetRow?.name.orEmpty(),
                code = known?.code?.takeIf(String::isNotBlank) ?: source?.code ?: targetRow?.code.orEmpty(),
                article = known?.article?.takeIf(String::isNotBlank)
                    ?: source?.article ?: targetRow?.article.orEmpty(),
                barcode = known?.barcode.orEmpty(),
                uom = known?.uom?.takeIf(String::isNotBlank) ?: source?.uom ?: targetRow?.uom.orEmpty(),
                sourceQty = source?.qty ?: 0.0,
                targetQty = targetRow?.qty ?: 0.0,
            )
        }

        OfflineSnapshot(
            moveId = move.id,
            moveName = move.name,
            savedAt = System.currentTimeMillis(),
            sourceName = move.store.name,
            targetName = target.name,
            sourceCount = items.count { it.sourceQty > EPSILON },
            sourceTotal = items.sumOf { it.sourceQty },
            targetCount = items.count { it.targetQty > EPSILON },
            targetTotal = items.sumOf { it.targetQty },
            items = items,
            // 1.8.0: гибриду нужны ссылки на склады, чтобы сверять остаток точечно (`filter=product=…;store=…`).
            sourceHref = move.store.href,
            targetHref = target.href,
            stockMoment = STOCK_MOMENT.format(Date()),
        )
    }

    private data class StockRow(
        val name: String,
        val code: String,
        val article: String,
        val uom: String,
        val qty: Double,
    )

    /**
     * Остатки по одному складу, постранично, с суммированием по товару.
     *
     * В результат попадают ТОЛЬКО строки с положительным остатком (`qty > EPSILON`): нулевые
     * и отрицательные (пересорт) в офлайн-снимок не копируются. Полную номенклатуру не
     * догружаем ни при каких условиях — в рабочей базе тысячи товаров и много складов.
     */
    private suspend fun stockRows(storeHref: String): Map<String, StockRow> {
        val result = LinkedHashMap<String, StockRow>()
        var offset = 0
        while (true) {
            val rows = api.stock(filter = "store=$storeHref", offset = offset, limit = PAGE_LIMIT).rows()
            for (row in rows) {
                // В отчёте report/stock/all строка описывает товар напрямую: в meta.href лежит
                // ссылка на entity/product (или entity/variant), а поля assortment в ответе нет.
                // Пока здесь читали только assortment, все строки пропускались и остатки
                // приходили нулевыми — снимок загружался «пустым» без единой ошибки.
                val href = row.obj("assortment")?.href() ?: row.href() ?: continue
                val qty = row.stockQuantity()
                val previous = result[href]
                result[href] = StockRow(
                    name = row.str("name") ?: previous?.name.orEmpty(),
                    code = row.str("code") ?: previous?.code.orEmpty(),
                    article = row.str("article") ?: previous?.article.orEmpty(),
                    uom = uomName(row.obj("uom")).ifBlank { previous?.uom.orEmpty() },
                    qty = (previous?.qty ?: 0.0) + qty,
                )
            }
            if (rows.size < PAGE_LIMIT) break
            offset += PAGE_LIMIT
            if (offset >= MAX_PAGES * PAGE_LIMIT) break
        }
        // Только положительный остаток: ноль и минус в офлайн-снимок не копируем (AGENTS.md).
        return result.filterValues { it.qty > EPSILON }
    }

    /** Остаток из строки отчёта: обычно `stock`, но при отдельных режимах приходит объект с `value`. */
    private fun JsonObject.stockQuantity(): Double {
        val raw = get("stock") ?: get("quantity") ?: return 0.0
        if (raw.isJsonPrimitive) return raw.asDouble
        if (!raw.isJsonObject) return 0.0
        val nested = raw.asJsonObject.get("value") ?: return 0.0
        return if (nested.isJsonPrimitive) nested.asDouble else 0.0
    }

    private suspend fun documentPositions(type: DocumentType, id: String): Map<String, Double> {
        val doc = try {
            api.document(type.apiName, id, "positions.assortment")
        } catch (e: retrofit2.HttpException) {
            if (e.code() == 400) api.document(type.apiName, id, "positions") else throw e
        }
        val result = LinkedHashMap<String, Double>()
        doc.obj("positions")?.rows().orEmpty().forEach { position ->
            val href = position.obj("assortment")?.href() ?: return@forEach
            val qty = position.get("quantity")?.asDouble ?: 0.0
            result[href] = (result[href] ?: 0.0) + qty
        }
        return result
    }

    private data class ItemInfo(
        val name: String,
        val code: String,
        val article: String,
        val barcode: String,
        val uom: String,
    )

    /**
     * Название, код, артикул, штрихкод и единица измерения по ссылкам на товары.
     * Запрашиваем батчами по фильтру id=..., чтобы не тянуть весь справочник.
     */
    private suspend fun assortmentInfo(hrefs: List<String>): Map<String, ItemInfo> {
        if (hrefs.isEmpty()) return emptyMap()
        val result = HashMap<String, ItemInfo>()
        for (chunk in hrefs.chunked(ID_BATCH)) {
            val rows = try {
                // Только UUID, условия разделяются «;» (через «,» и с полным href API отвечает 400).
                api.assortment(filter = chunk.joinToString(";") { "id=${uuidOf(it)}" }, limit = ID_BATCH).rows()
            } catch (e: retrofit2.HttpException) {
                if (e.code() == 400) continue else throw e
            }
            for (row in rows) {
                val href = row.href() ?: continue
                val barcode = row.get("barcodes")
                    ?.takeIf { it.isJsonArray }
                    ?.asJsonArray
                    ?.firstOrNull { it.isJsonObject }
                    ?.asJsonObject
                    ?.let { code -> BARCODE_FIELDS.firstNotNullOfOrNull { code.str(it)?.takeIf(String::isNotBlank) } }
                result[href] = ItemInfo(
                    name = row.str("name").orEmpty(),
                    code = row.str("code").orEmpty(),
                    article = row.str("article").orEmpty(),
                    barcode = barcode.orEmpty(),
                    uom = uomName(row.obj("uom")),
                )
            }
        }
        return result
    }

    // ---------------------------------------------------------------- выгрузка офлайн-очереди

    /**
     * Отправляет накопленные в офлайне позиции в документы в порядке
     * оприходование → списание → перемещение.
     *
     * Ошибка конкретной строки (недостаточно товара, товар удалён) не прерывает выгрузку — строка
     * попадает в [SyncOutcome.failed] и остаётся в очереди. Прерывает выгрузку (исключение наружу) только
     * потеря связи, отказ авторизации или перегрузка сервера: уже отправленные строки к этому моменту
     * сняты через [onSent], повтор продолжит с оставшихся. На 429 делаем паузу и повторяем строку,
     * чтобы не заспамить сервер; общий темп дополнительно ограничен RateLimitInterceptor.
     *
     * Строки уходят **пачками** (1.8.0): позиции одного документа складываются в один массив
     * `positions`, поэтому на пачку нужен один GET документа и один PUT — см. [sendPortion].
     * Порядок внутри пачки сохраняется, [onSent] вызывается для каждой строки после успешной записи.
     */
    suspend fun pushPending(
        docs: Map<DocumentType, DocInfo>,
        pending: List<PendingLine>,
        onProgress: (PendingLine) -> Unit = {},
        onSent: (PendingLine) -> Unit = {},
        /** Остаток для предварительной проверки перед отправкой (1.8.0). `null` — проверку пропускаем. */
        stockOf: (suspend (PendingLine) -> Double?)? = null,
        /** Строка помечена как отправляемая: исход доставки теперь неизвестен (1.8.0). */
        onMarked: (PendingLine, Delivery) -> Unit = { _, _ -> },
        /** Сервер строку точно не принял: исход известен, повтор безопасен (1.8.0). */
        onRetained: (PendingLine, String) -> Unit = { _, _ -> },
        /** Связь оборвалась или сервер ответил 5xx: сервер мог строку применить (1.8.0). */
        onUnconfirmed: (PendingLine, String) -> Unit = { _, _ -> },
    ): SyncOutcome {
        var sent = 0
        val skipped = mutableListOf<PendingLine>()
        val failed = mutableListOf<FailedLine>()
        for (type in SYNC_ORDER) {
            val lines = pending.filter { it.type == type }
            if (lines.isEmpty()) continue
            val doc = docs[type]
            if (doc == null) {
                skipped.addAll(lines)
                continue
            }

            // Локальная проверка остатка: сеть в гибриде может быть недоступна, а отрицательный
            // остаток сервер всё равно не примет. Считаем накопительно — две строки одного товара
            // по отдельности могут пройти проверку, а вместе превысить остаток.
            val claimed = HashMap<String, Double>()
            val accepted = mutableListOf<PendingLine>()
            for (line in lines) {
                onProgress(line)
                if (stockOf != null) {
                    val before = stockOf.invoke(line)
                    if (before != null) {
                        val key = uuidOf(line.productHref)
                        val taken = claimed[key] ?: 0.0
                        if (type != DocumentType.SUPPLY && line.quantity + taken > before + EPSILON) {
                            val reason = insufficient(before - taken).message.orEmpty()
                            failed.add(FailedLine(line, reason))
                            onRetained(line, reason)
                            continue
                        }
                        onMarked(line, deliveryOf(line, before))
                        claimed[key] = taken + line.quantity
                    }
                }
                accepted.add(line)
            }
            if (accepted.isEmpty()) continue

            // Без href товар приходится искать на сервере — это отдельный запрос на строку,
            // поэтому такие строки (редкий путь) идут по одной.
            val (linked, unlinked) = accepted.partition { it.productHref.isNotBlank() }
            for (line in unlinked) {
                sent += sendOne(doc, line, onSent, onRetained, onUnconfirmed, failed)
            }
            // Остальные — пачками: один GET документа и один PUT со всеми позициями сразу.
            for (portion in linked.chunked(BATCH_LINES)) {
                sent += sendPortion(doc, portion, onSent, onRetained, onUnconfirmed, failed)
            }
        }
        return SyncOutcome(sent, skipped, failed)
    }

    /**
     * Отправляет пачку строк одним запросом на запись (1.8.0).
     *
     * JSON API принимает `positions` массивом и трактует его как **все** позиции документа: строки
     * с совпавшим `id` обновляются, новые добавляются, отсутствующие в массиве — удаляются. Поэтому
     * документ читается целиком (`expand=positions`), а затем уходит один PUT со старыми позициями
     * и всеми новыми сразу. Стоимость — 2 запроса на пачку вместо 4 на строку
     * (поиск товара + отчёт об остатке + GET документа + PUT).
     *
     * Сервер отверг пачку целиком (4xx) — разбираем по одной, чтобы одна плохая строка не держала
     * в очереди остальные. Обрыв связи и 5xx прерывают выгрузку, как и раньше: исход строк неизвестен.
     */
    private suspend fun sendPortion(
        doc: DocInfo,
        lines: List<PendingLine>,
        onSent: (PendingLine) -> Unit,
        onRetained: (PendingLine, String) -> Unit,
        onUnconfirmed: (PendingLine, String) -> Unit,
        failed: MutableList<FailedLine>,
    ): Int {
        var attempt = 0
        while (true) {
            try {
                putPositions(doc, lines)
                // Пачка ушла одним запросом — отмечаем все её строки сразу.
                lines.forEach(onSent)
                return lines.size
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.isRateLimited && attempt < RATE_LIMIT_RETRIES) {
                    attempt++
                    kotlinx.coroutines.delay(RATE_LIMIT_PAUSE_MS * attempt)
                    continue
                }
                val reason = e.message ?: e::class.java.simpleName
                if (e.abortsBatch) {
                    if (e.mayHaveApplied) lines.forEach { onUnconfirmed(it, reason) }
                    else lines.forEach { onRetained(it, reason) }
                    throw e
                }
                if (lines.size == 1) {
                    failed.add(FailedLine(lines.first(), reason))
                    onRetained(lines.first(), reason)
                    return 0
                }
                var sent = 0
                for (line in lines) {
                    sent += sendOne(doc, line, onSent, onRetained, onUnconfirmed, failed)
                }
                return sent
            }
        }
    }

    /**
     * Одна строка. Нужна для строк без href (товар ищем по коду) и для разбора отвергнутой пачки:
     * только так видно, какая именно строка не проходит.
     */
    private suspend fun sendOne(
        doc: DocInfo,
        line: PendingLine,
        onSent: (PendingLine) -> Unit,
        onRetained: (PendingLine, String) -> Unit,
        onUnconfirmed: (PendingLine, String) -> Unit,
        failed: MutableList<FailedLine>,
    ): Int {
        var attempt = 0
        while (true) {
            try {
                putLine(doc, line)
                onSent(line)
                return 1
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.isRateLimited && attempt < RATE_LIMIT_RETRIES) {
                    attempt++
                    kotlinx.coroutines.delay(RATE_LIMIT_PAUSE_MS * attempt)
                    continue
                }
                val reason = e.message ?: e::class.java.simpleName
                if (e.abortsBatch) {
                    if (e.mayHaveApplied) onUnconfirmed(line, reason) else onRetained(line, reason)
                    throw e
                }
                failed.add(FailedLine(line, reason))
                onRetained(line, reason)
                return 0
            }
        }
    }

    private suspend fun putLine(doc: DocInfo, line: PendingLine) = apiCall {
        if (line.productHref.isNotBlank()) {
            putPositions(doc, listOf(line))
        } else {
            // href в очереди не сохранился: товар ищем по коду — без проверки типа сервер добавит
            // в перемещение услугу, поэтому проверяем как раньше.
            val product = findProduct(line.code)
            val href = product.href() ?: throw ApiException("У товара нет ссылки meta")
            val type = product.metaType()
            if (type != "product" && type != "variant") {
                throw ApiException("Позиция «${product.str("name").orEmpty()}» не является товаром или модификацией")
            }
            putPositions(doc, listOf(line.copy(productHref = href)))
        }
    }

    /** Чтение документа и запись позиций одним PUT. Ошибки HTTP — в [ApiException], как у остальных вызовов. */
    private suspend fun putPositions(doc: DocInfo, lines: List<PendingLine>) = apiCall {
        val docJson = api.document(doc.type.apiName, doc.id, "positions")
        api.updateDocument(
            doc.type.apiName,
            doc.id,
            JsonObject().apply { add("positions", mergePositions(docJson, lines)) },
        )
    }

    /**
     * Массив позиций для PUT: существующие строки документа (с их `id`, иначе сервер сочтёт их новыми
     * и удалит старые) плюс по одной строке на каждый товар из пачки.
     */
    private fun mergePositions(doc: JsonObject, lines: List<PendingLine>): JsonArray {
        val demand = LinkedHashMap<String, Double>()
        val hrefs = HashMap<String, String>()
        for (line in lines) {
            val id = uuidOf(line.productHref)
            demand[id] = (demand[id] ?: 0.0) + line.quantity
            hrefs.putIfAbsent(id, line.productHref.substringBefore('?'))
        }

        val result = JsonArray()
        val firstIndex = HashMap<String, Int>()
        for (position in doc.obj("positions")?.rows().orEmpty()) {
            val copy = position.deepCopy()
            val id = copy.obj("assortment")?.href()?.let(::uuidOf)
            val extra = id?.let { demand[it] }
            if (id == null || extra == null) {
                result.add(copy)
                continue
            }
            val first = firstIndex[id]
            if (first != null) {
                // Дубли одной и той же позиции сворачиваем в первую строку, иначе товар
                // попадает в документ несколько раз.
                val row = result[first].asJsonObject
                row.addProperty(
                    "quantity",
                    (row.get("quantity")?.asDouble ?: 0.0) + (copy.get("quantity")?.asDouble ?: 0.0),
                )
            } else {
                copy.addProperty("quantity", (copy.get("quantity")?.asDouble ?: 0.0) + extra)
                firstIndex[id] = result.size()
                result.add(copy)
            }
        }
        for ((id, quantity) in demand) {
            if (firstIndex.containsKey(id)) continue
            result.add(
                JsonObject().apply {
                    add("assortment", JsonObject().apply { add("meta", metaOf(hrefs.getValue(id))) })
                    addProperty("quantity", quantity)
                }
            )
        }
        return result
    }

    /**
     * meta товара для новой позиции. Тип берём из самого href (`/entity/product/<uuid>` → `product`),
     * чтобы не тратить запрос на справочник: позиции достаточно href и type.
     */
    private fun metaOf(href: String): JsonObject {
        val parts = href.substringBefore('?').trimEnd('/').split('/')
        val uuidIndex = parts.indexOfLast { UUID_REGEX.matches(it) }
        val type = if (uuidIndex > 0) parts[uuidIndex - 1] else "product"
        return JsonObject().apply {
            addProperty("href", href)
            addProperty("type", type)
            addProperty("mediaType", "application/json")
        }
    }

    /**
     * Метка исхода доставки (1.8.0): [Delivery.before] — остаток стороны документа до отправки,
     * [Delivery.expect] — каким он должен был стать, если сервер строку применит.
     */
    private fun deliveryOf(line: PendingLine, before: Double): Delivery = Delivery(
        before = before,
        expect = if (line.type == DocumentType.SUPPLY) before + line.quantity else before - line.quantity,
    )

    // ---------------------------------------------------------------- служебное

    /** UUID сущности из href (`…/entity/product/<uuid>?expand=…` → `<uuid>`); UUID возвращается как есть. */
    private fun uuidOf(hrefOrId: String): String =
        hrefOrId.substringBefore('?').trimEnd('/').substringAfterLast('/')

    private suspend fun findProduct(code: String): JsonObject {
        // Только точные фильтры: параметр search отдаёт частичные совпадения и приводит
        // к добавлению чужого товара.
        for (field in SEARCH_FIELDS) {
            val row = try {
                api.assortment(filter = "$field=$code").rows().firstOrNull()
            } catch (e: retrofit2.HttpException) {
                if (e.code() == 400) null else throw e
            }
            if (row != null) return row
        }
        throw ApiException("Товар с кодом или штрихкодом «$code» не найден")
    }

    /**
     * Свежий остаток товара сразу по двум складам документа — то, что нужно сверке гибрида (1.8.0).
     *
     * Основной путь — один запрос `report/stock/bystore`: он отдаёт строку товара с массивом
     * `stockByStore`, то есть оба склада сразу. Если сервер этот отчёт не отдал (старая версия API,
     * нет прав) или в ответе нет `stockByStore` — откатываемся на два запроса `report/stock/all`.
     *
     * Отчёт всегда запрашивается **на текущий момент**: `moment` не передаём. Иначе выгрузка, сделанная
     * позже даты документа, выглядела бы расхождением по каждой отсканированной позиции.
     */
    suspend fun stockPair(href: String, sourceHref: String, targetHref: String): StockPair = apiCall {
        val byStore = runCatching { stockByStore(href) }.getOrNull()
        if (byStore != null) {
            StockPair(
                source = byStore[uuidOf(sourceHref)].orZero(),
                target = byStore[uuidOf(targetHref)].orZero(),
            )
        } else {
            StockPair(
                source = stock(null, href, sourceHref),
                target = stock(null, href, targetHref),
            )
        }
    }

    private fun Double?.orZero(): Double = this ?: 0.0

    /** Остатки товара по всем складам из `report/stock/bystore`; `null` — отчёт недоступен или без `stockByStore`. */
    private suspend fun stockByStore(href: String): Map<String, Double>? {
        val report = api.stockByStore(filter = "product=$href")
        var sawField = false
        val result = HashMap<String, Double>()
        for (row in report.rows()) {
            val array = row.getAsJsonArray("stockByStore") ?: continue
            sawField = true
            for (element in array) {
                val store = element.asJsonObject
                val storeHref = store.obj("meta")?.href() ?: continue
                val qty = store.get("stock")?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0
                val id = uuidOf(storeHref)
                result[id] = (result[id] ?: 0.0) + qty
            }
        }
        return if (sawField) result else null
    }

    private suspend fun stock(type: String?, productHref: String, storeHref: String): Double {
        val key = if (type == "variant") "variant" else "product"
        val report = api.stock(
            filter = "$key=$productHref;store=$storeHref",
            groupBy = if (type == "variant") "variant" else null,
        )
        return report.rows().sumOf { row ->
            row.get("stock")?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0
        }
    }

    private fun quantityInDocument(doc: JsonObject, productHref: String): Double =
        doc.obj("positions")?.rows().orEmpty()
            .filter { it.obj("assortment")?.href() == productHref }
            .sumOf { it.get("quantity")?.asDouble ?: 0.0 }

    private fun mergePosition(
        doc: JsonObject,
        product: JsonObject,
        productHref: String,
        quantity: Double,
    ): JsonArray {
        val existing = doc.obj("positions")?.rows().orEmpty()
        val result = JsonArray()
        var firstIndex = -1
        for (position in existing) {
            val copy = position.deepCopy()
            if (copy.obj("assortment")?.href() != productHref) {
                result.add(copy)
                continue
            }
            val current = copy.get("quantity")?.asDouble ?: 0.0
            if (firstIndex < 0) {
                copy.addProperty("quantity", current + quantity)
                firstIndex = result.size()
                result.add(copy)
            } else {
                // Дубли одной и той же позиции сворачиваем в первую строку, иначе товар
                // попадает в документ несколько раз.
                val first = result[firstIndex].asJsonObject
                first.addProperty("quantity", (first.get("quantity")?.asDouble ?: 0.0) + current)
            }
        }
        if (firstIndex < 0) {
            result.add(JsonObject().apply {
                add("assortment", JsonObject().apply { add("meta", product.obj("meta")) })
                addProperty("quantity", quantity)
            })
        }
        return result
    }

    private suspend fun JsonObject.store(field: String, type: DocumentType): StoreRef {
        val store = obj(field)
        val href = store?.href()
            ?: throw ApiException("В документе «${title(type)}» не указан склад ($field)")
        val name = store.str("name")?.takeIf { it.isNotBlank() } ?: storeName(href)
        return StoreRef(href, name)
    }

    /** Склад без раскрытого имени дочитываем отдельным запросом `entity/store/{id}`. */
    private suspend fun storeName(href: String): String = try {
        api.store(href.substringAfterLast('/')).str("name").orEmpty()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        ""
    }

    /**
     * Единица измерения товара. В API `uom` — это meta-ссылка без имени, поэтому имя берём
     * из раскрытого объекта, а если его нет — из справочника `entity/uom` по id из ссылки.
     */
    private suspend fun uomName(element: JsonObject?): String {
        element?.str("name")?.takeIf { it.isNotBlank() }?.let { return it }
        val fromDictionary = element?.href()?.let { href ->
            uomDictionary()[href.substringAfterLast('/')]
        }.orEmpty()
        // У товара без явно заданной единицы МойСклад подставляет базовую единицу учёта.
        // Без этого «шт» не показывалось вообще: поле uom в ответе просто отсутствует.
        return fromDictionary.ifBlank { DEFAULT_UOM }
    }

    /** Справочник единиц измерения грузим один раз за сессию. */
    private suspend fun uomDictionary(): Map<String, String> {
        uomCache?.let { return it }
        val map = HashMap<String, String>()
        try {
            api.uoms(limit = UOM_LIMIT).rows().forEach { row ->
                val id = row.str("id") ?: return@forEach
                map[id] = row.str("name").orEmpty()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Справочник недоступен — работаем без единиц измерения, не ломая сканирование.
        }
        if (map.isNotEmpty()) uomCache = map
        return map
    }

    private fun insufficient(available: Double) =
        ApiException("Недостаточно товаров (на складе: ${formatQuantity(maxOf(available, 0.0))})")

    private fun notFound(type: DocumentType) =
        ApiException("Документ «${title(type)}» с таким номером или ID не найден")

    private fun emptyMessage(type: DocumentType) =
        ApiException("Укажите номер или ID документа «${title(type)}» в настройках")

    private fun title(type: DocumentType) = when (type) {
        DocumentType.MOVE -> "Перемещение"
        DocumentType.SUPPLY -> "Оприходование"
        DocumentType.LOSS -> "Списание"
    }

    private companion object {
        const val EPSILON = 1e-9
        const val RATE_LIMIT_RETRIES = 3
        const val RATE_LIMIT_PAUSE_MS = 3000L
        const val PAGE_LIMIT = 1000
        const val MAX_PAGES = 20
        const val ID_BATCH = 50

        /**
         * Сколько строк уходит в одном PUT `positions`. Лимит МойСклад — 1000 элементов в массиве
         * (413 при превышении), но пачка нужна мелкой ещё и чтобы отказ сервера не блокировал весь
         * остаток очереди.
         */
        const val BATCH_LINES = 100
        const val UOM_LIMIT = 100
        const val DEFAULT_UOM = "шт"

        /** Момент снятия остатков (`OfflineSnapshot.stockMoment`): локальное время без зоны. */
        val STOCK_MOMENT: java.text.SimpleDateFormat =
            java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.US)

        val SYNC_ORDER = listOf(DocumentType.SUPPLY, DocumentType.LOSS, DocumentType.MOVE)
        val SEARCH_FIELDS = listOf("barcode", "code", "article")
        val BARCODE_FIELDS = listOf("ean13", "ean8", "code128", "gtin", "gtin13", "itf14")
        val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-([0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}$")
    }
}
