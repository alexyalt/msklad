package ru.msklad.scanner.data

import com.google.gson.JsonElement
import com.google.gson.JsonObject
import kotlinx.coroutines.delay
import ru.msklad.scanner.api.ApiException
import ru.msklad.scanner.api.MoySkladApi
import ru.msklad.scanner.api.abortsBatch
import ru.msklad.scanner.api.apiCall
import ru.msklad.scanner.api.href
import ru.msklad.scanner.api.isRateLimited
import ru.msklad.scanner.api.obj
import ru.msklad.scanner.api.rows
import ru.msklad.scanner.api.str

/**
 * Позиции документа: чтение постранично, сводка количеств и адресная запись (`PUT .../positions/{id}`
 * для существующей строки, `POST` для новой). Вынесено из `DocumentRepository` (1.13.0);
 * тела методов не менялись.
 */
internal class PositionWriter(private val api: MoySkladApi) {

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

    /**
     * Количества по позициям документа: сумма по строкам одного товара и одной ячейки (`slot`).
     * Ключ — [BatchPlanner.keyOf]: ссылка на товар, а у списания/оприходования с ячейкой — `товар|ссылка на ячейку`.
     */
    fun quantities(positions: List<JsonObject>): Map<String, Double> {
        val result = HashMap<String, Double>(positions.size)
        for (position in positions) {
            val href = position.obj("assortment")?.href() ?: continue
            val qty = position.get("quantity")?.asDouble ?: 0.0
            val key = keyOfPosition(position, href)
            result[key] = (result[key] ?: 0.0) + qty
        }
        return result
    }

    /** Ключ позиции документа: товар и её ячейка (`slot`), если она у позиции есть. */
    private fun keyOfPosition(position: JsonObject, href: String): String =
        BatchPlanner.keyOf(href, slotHrefOf(position))

    /** Ссылка на ячейку позиции из её `slot.meta.href`; пусто — ячейки у позиции нет (перемещение, товар вне ячеек). */
    private fun slotHrefOf(position: JsonObject): String =
        position.obj("slot")?.obj("meta")?.str("href")?.takeIf { it.isNotBlank() } ?: ""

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
        val byKey = existing.groupBy { position ->
            keyOfPosition(position, position.obj("assortment")?.href() ?: "")
        }
        val duplicates = HashSet<String>()
        val failures = LinkedHashMap<String, String>()

        for ((key, target) in targets) {
            val rows = byKey[key].orEmpty()
            val quantity = amountFor(rows, target)
            if (quantity <= 0.0) {
                duplicates.add(key)
                continue
            }
            val href = BatchPlanner.hrefOf(key)
            val slotHref = BatchPlanner.slotOf(key)
            try {
                val positionId = rows.firstOrNull()?.str("id")
                // Ответ на PUT — объект позиции, на POST — массив созданных позиций: общий тип JsonElement.
                val response: JsonElement = apiCall {
                    if (positionId != null) {
                        api.updatePosition(type.apiName, id, positionId, quantityBody(quantity))
                    } else {
                        api.addPosition(
                            type.apiName,
                            id,
                            newPositionBody(href, metaTypes[href] ?: "product", quantity, slotHref),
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
                failures[key] = reasonOf(e)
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

    /**
     * Тело новой позиции: товар, которого в документе ещё нет, количество и ячейка хранения (для списания
     * и оприходования — `slot`). Без ячейки тело прежнее: перемещение и товары вне ячеек.
     */
    private fun newPositionBody(href: String, metaType: String, quantity: Double, slotHref: String = ""): JsonObject =
        JsonObject().apply {
            add("assortment", assortmentLink(href, metaType))
            addProperty("quantity", quantity)
            if (slotHref.isNotBlank()) add("slot", slotLink(slotHref))
        }

    /** Meta-ссылка на ячейку хранения для поля `slot` позиции списания/оприходования. */
    private fun slotLink(slotHref: String): JsonObject =
        JsonObject().apply {
            add(
                "meta",
                JsonObject().apply {
                    addProperty("href", slotHref)
                    addProperty("type", "slot")
                    addProperty("mediaType", "application/json")
                }
            )
        }

    /** Причина отказа по конкретному товару — так, как её увидит кладовщик в красной строке. */
    private fun reasonOf(e: Exception): String =
        (e as? ApiException)?.message ?: e.message ?: e::class.java.simpleName

    /**
     * Первое сообщение из `errors` ответа МойСклад, если оно там есть.
     * `PUT` возвращает объект, `POST` новой позиции — массив объектов, поэтому проверяем
     * и сам объект, и элементы массива (отказ по строке может прийти внутри массива).
     */
    private fun errorMessageOf(response: JsonElement): String? {
        val objects = when {
            response.isJsonObject -> listOf(response.asJsonObject)
            response.isJsonArray -> response.asJsonArray.filter { it.isJsonObject }.map { it.asJsonObject }
            else -> emptyList()
        }
        for (obj in objects) {
            val errors = obj.get("errors") ?: continue
            if (!errors.isJsonArray) continue
            val first = errors.asJsonArray.firstOrNull() ?: continue
            val message = first.takeIf { it.isJsonObject }?.asJsonObject?.str("error")
            if (!message.isNullOrBlank()) return message
        }
        return null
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
}
