package ru.msklad.scanner.data

import com.google.gson.JsonObject
import ru.msklad.scanner.AppText
import ru.msklad.scanner.R
import ru.msklad.scanner.api.ApiException
import ru.msklad.scanner.api.MoySkladApi
import ru.msklad.scanner.api.apiCall
import ru.msklad.scanner.api.href
import ru.msklad.scanner.api.metaType
import ru.msklad.scanner.api.obj
import ru.msklad.scanner.api.rows
import ru.msklad.scanner.api.str

/**
 * Локальная база остатков двух складов перемещения: отчёт `report/stock/all` по каждому
 * складу плюс догрузка штрихкодов из карточек товара. Вынесено из `DocumentRepository` (1.13.0).
 */
internal class BaseLoader(
    private val api: MoySkladApi,
    private val uoms: UomResolver,
) {

    // ---------------------------------------------------------------- локальная база

    /**
     * Собирает локальную базу: остатки склада-источника и склада-получателя перемещения.
     *
     * В базу попадают только товары с положительным остатком: в рабочей базе тысячи товаров
     * и несколько складов, тянуть всю номенклатуру ради сканера бессмысленно и дорого.
     */
    suspend fun loadBase(move: DocInfo, onStage: (String) -> Unit = {}): BaseLoad = apiCall {
        val target = move.target
            ?: throw ApiException(AppText.get(R.string.error_move_target_missing))
        // Остатки берём на дату перемещения (поле moment документа), а не на текущий момент:
        // в отчёте это фильтр `moment=ГГГГ-ММ-ДД ЧЧ:мм:сс` (МСК). Момент не задан или не
        // распознан — отчёт без moment, на текущий момент (как раньше).
        val moment = reportMoment(move.moment)
        val sourceRows = stockRows(move.store.href, moment)
        val targetRows = stockRows(target.href, moment)
        // Ячейки хранения и остатки по ним (1.15.0): только по исходному и целевому складам.
        // Отчёт по ячейкам — только на текущий момент (`moment` у него нет), поэтому даже при базе на
        // дату документа ячейки показываются текущие; ошибка этих запросов базу не валит.
        val slotLoader = SlotLoader(api)
        val slots = slotLoader.slots(listOf(move.store.href, target.href))
        val cellsById = slotLoader.cells(slots)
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
                sourceCells = SlotLoader.cellsOfStore(
                    cellsById[uuidOf(href).orEmpty()].orEmpty(), slots, move.store.href,
                ),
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
                    targetCells = SlotLoader.cellsOfStore(
                        cellsById[uuidOf(href).orEmpty()].orEmpty(), slots, target.href,
                    ),
                )
            } else {
                exist.copy(
                    targetQty = row.qty,
                    targetCells = SlotLoader.cellsOfStore(
                        cellsById[uuidOf(href).orEmpty()].orEmpty(), slots, target.href,
                    ),
                )
            }
        }
        BaseLoad(
            sourceName = move.store.name,
            targetName = target.name,
            items = fillBarcodes(items.values.toList(), onStage),
            moment = if (moment != null) formatDocMoment(move.moment) else null,
            slots = slots,
        )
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
                onStage(AppText.get(R.string.stage_loading_barcodes, processed, missing.size))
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
     * Остатки одного склада из `report/stock/all`. [moment] — дата-время отчёта в формате API
     * (`ГГГГ-ММ-ДД ЧЧ:мм:сс`, МСК): добавляется к фильтру как `moment=...`; null — на текущий момент.
     */
    private suspend fun stockRows(storeHref: String, moment: String? = null): Map<String, StockRow> {
        val filter = if (moment.isNullOrEmpty()) "store=$storeHref" else "store=$storeHref;moment=$moment"
        val result = LinkedHashMap<String, StockRow>()
        var offset = 0
        while (true) {
            val rows = api.stock(filter = filter, offset = offset, limit = PAGE_LIMIT).rows()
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
                    uom = uoms.name(row.obj("uom")).ifBlank { previous?.uom.orEmpty() },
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
}
