package ru.msklad.scanner.data

import kotlinx.coroutines.delay
import ru.msklad.scanner.api.MoySkladApi
import ru.msklad.scanner.api.number
import ru.msklad.scanner.api.optionalCall
import ru.msklad.scanner.api.rows
import ru.msklad.scanner.api.str
import java.io.IOException

/**
 * Ячейки складов и остатки по ячейкам (1.15.0): общий код для загрузки базы перемещения
 * ([BaseLoader]) и справочника «остатки по складам» ([StockDirectoryLoader]).
 *
 * Ячейки есть не у всех складов: у склада без адресного хранения `entity/store/{id}/slots` отдаёт
 * пустой список. Остатки по ячейкам — отдельный отчёт `report/stock/byslot/current`: в него попадают
 * только товары, лежащие в ячейках (остальное лежит «вне ячеек»); отчёт только на текущий момент
 * (`moment` у него нет) и отдаётся целиком одним ответом без листания. Ошибка этих запросов
 * (400/403/404/412) не валит загрузку: без ячеек всё работает как раньше.
 */
internal class SlotLoader(private val api: MoySkladApi) {

    /**
     * Ячейки указанных складов: id, склад, имя. [storeHrefs] — полные ссылки складов
     * (`…/entity/store/<uuid>`); в запрос идёт uuid склада. Склады без ячеек пропускаются молча.
     */
    suspend fun slots(storeHrefs: List<String>): List<SlotRef> {
        val result = ArrayList<SlotRef>()
        for (storeHref in storeHrefs.distinct()) {
            val storeId = uuidOf(storeHref) ?: continue
            var offset = 0
            var pages = 0
            while (true) {
                val rows = optionalCall {
                    withRetry { api.slots(storeId, offset = offset, limit = PAGE_LIMIT).rows() }
                } ?: break
                for (row in rows) {
                    val id = row.str("id")?.takeIf { it.isNotBlank() } ?: continue
                    result += SlotRef(id = id, storeHref = storeHref, name = row.str("name").orEmpty())
                }
                offset += rows.size
                pages++
                if (rows.size < PAGE_LIMIT) break
                if (pages >= MAX_PAGES) break
            }
        }
        return result
    }

    /**
     * Остатки по ячейкам: id товара (uuid, как `assortmentId` в отчёте) → (id ячейки → количество).
     * Склады спрашиваются пачками по [SLOT_STORE_BATCH]: `filter=storeId=<uuid>,<uuid>…`.
     * Нулевые и отрицательные остатки не берём.
     */
    suspend fun cells(slots: List<SlotRef>): Map<String, Map<String, Double>> {
        if (slots.isEmpty()) return emptyMap()
        val storeIds = slots.mapNotNull { uuidOf(it.storeHref) }.distinct()
        val result = HashMap<String, MutableMap<String, Double>>()
        for (chunk in storeIds.chunked(SLOT_STORE_BATCH)) {
            val rows = optionalCall {
                withRetry { api.stockBySlot("storeId=" + chunk.joinToString(",")) }
            } ?: break
            for (element in rows) {
                val row = element.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                val assortmentId = row.str("assortmentId")?.takeIf { it.isNotBlank() } ?: continue
                val slotId = row.str("slotId")?.takeIf { it.isNotBlank() } ?: continue
                val stock = row.number("stock") ?: continue
                if (stock <= EPSILON) continue
                val perSlot = result.getOrPut(assortmentId) { LinkedHashMap() }
                perSlot[slotId] = (perSlot[slotId] ?: 0.0) + stock
            }
        }
        return result
    }

    /** Повтор запроса при обрыве связи: одна страница не должна ронять загрузку (как в загрузчиках). */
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

    companion object {
        /** Ячейки товара только указанного склада: id ячейки → количество. */
        fun cellsOfStore(cells: Map<String, Double>, slots: List<SlotRef>, storeHref: String): Map<String, Double> {
            if (cells.isEmpty()) return emptyMap()
            val storeSlots = slots.filter { it.storeHref == storeHref }.map { it.id }.toSet()
            return cells.filter { (slotId, quantity) -> quantity > EPSILON && slotId in storeSlots }
        }
    }
}
