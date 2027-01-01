package ru.msklad.scanner.data

import java.io.IOException
import ru.msklad.scanner.AppText
import ru.msklad.scanner.R
import kotlinx.coroutines.delay
import kotlin.math.abs
import ru.msklad.scanner.api.MoySkladApi
import ru.msklad.scanner.api.apiCall
import ru.msklad.scanner.api.href
import ru.msklad.scanner.api.metaType
import ru.msklad.scanner.api.number
import ru.msklad.scanner.api.obj
import ru.msklad.scanner.api.parentHref
import ru.msklad.scanner.api.rows
import ru.msklad.scanner.api.str

/**
 * Тяжёлая загрузка справочника «остатки по складам» (1.11.0): все склады нижнего уровня
 * и вся номенклатура. Вынесено из `DocumentRepository` (1.13.0); схема и правила отбора
 * (`StockDirectory.SCHEMA`, `parentHref`, нулевые остатки не попадают) не менялись.
 */
internal class StockDirectoryLoader(
    private val api: MoySkladApi,
    private val uoms: UomResolver,
) {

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
                onStage(AppText.get(R.string.stage_stock_quantities, quantities.size))
                if (rows.size < PAGE_LIMIT) break
                if (pages >= MAX_PAGES) break
            }
        }

        // Ячейки складов (адресное хранение) и остатки по ним (1.15.0). Ячейки есть не у всех складов:
        // у склада без них `entity/store/{id}/slots` отдаёт пустой список. Остатки по ячейкам — отдельный
        // отчёт `report/stock/byslot/current`: только товары в ячейках, только на текущий момент (`moment`
        // у него нет), всё одним ответом без листания. Ошибка этих запросов не валит справочник:
        // без ячеек он такой же, как раньше.
        val slotLoader = SlotLoader(api)
        val slots = slotLoader.slots(leafStores.keys.toList())
        val cellsById = slotLoader.cells(slots)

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
                    uom = uoms.name(row.obj("uom")),
                    metaType = row.metaType() ?: metaTypes[href] ?: "product",
                    // Отрицательные остатки (перепродажи) в карточку не попадают: только что есть на складе.
                    stores = quantities[href].orEmpty().filterValues { it > EPSILON },
                    cells = cellsById[uuidOf(href).orEmpty()].orEmpty().filterValues { it > EPSILON },
                )
            }
            offset += rows.size
            pages++
            onStage(AppText.get(R.string.stage_stock_items, items.size))
            if (rows.size < PAGE_LIMIT) break
            if (pages >= MAX_PAGES) break
        }

        StockDirectory(
            savedAt = System.currentTimeMillis(),
            stores = leafStores.map { (href, name) -> StoreRef(href, name) }.sortedBy { it.name.lowercase() },
            items = items.values.toList(),
            slots = slots,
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
}
