package ru.msklad.scanner.data

import com.google.gson.JsonObject
import ru.msklad.scanner.api.MoySkladApi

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

    private val uoms = UomResolver(api)
    private val locator = DocumentLocator(api, uoms)
    private val baseLoader = BaseLoader(api, uoms)
    private val directoryLoader = StockDirectoryLoader(api, uoms)
    private val positionWriter = PositionWriter(api)

    // ---------------------------------------------------------------- документы

    suspend fun findDocument(type: DocumentType, numberOrId: String): DocInfo =
        locator.findDocument(type, numberOrId)

    suspend fun document(type: DocumentType, id: String): JsonObject = locator.document(type, id)

    // ---------------------------------------------------------------- локальная база

    suspend fun loadBase(move: DocInfo, onStage: (String) -> Unit = {}): BaseLoad =
        baseLoader.loadBase(move, onStage)

    suspend fun loadStockDirectory(onStage: (String) -> Unit = {}): StockDirectory =
        directoryLoader.loadStockDirectory(onStage)

    // ---------------------------------------------------------------- печать этикеток

    suspend fun lookupProduct(code: String): ProductInfo = locator.lookupProduct(code)

    // ---------------------------------------------------------------- позиции

    suspend fun positions(type: DocumentType, id: String): List<JsonObject> =
        positionWriter.positions(type, id)

    fun quantities(positions: List<JsonObject>): Map<String, Double> =
        positionWriter.quantities(positions)

    suspend fun putPositions(
        type: DocumentType,
        id: String,
        existing: List<JsonObject>,
        targets: Map<String, Double>,
        metaTypes: Map<String, String>,
    ): WriteReport = positionWriter.putPositions(type, id, existing, targets, metaTypes)

    suspend fun deliveredQuantities(type: DocumentType, id: String): Map<String, Double> =
        positionWriter.deliveredQuantities(type, id)

    suspend fun <T> withRateLimitRetry(attempts: Int = RATE_LIMIT_RETRIES, block: suspend () -> T): T =
        positionWriter.withRateLimitRetry(attempts, block)
}
