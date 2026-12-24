package ru.msklad.scanner.api

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query

interface MoySkladApi {

    @GET("entity/assortment")
    suspend fun assortment(
        @Query("filter") filter: String,
        @Query("limit") limit: Int = 1,
    ): JsonObject

    /** Список документов любого типа: move (перемещение), enter (оприходование), loss (списание). */
    @GET("entity/{type}")
    suspend fun documents(
        @Path("type") type: String,
        @Query("filter") filter: String,
        @Query("expand") expand: String? = null,
        @Query("limit") limit: Int = 10,
    ): JsonObject

    @GET("entity/{type}/{id}")
    suspend fun document(
        @Path("type") type: String,
        @Path("id") id: String,
        @Query("expand") expand: String? = null,
    ): JsonObject

    /**
     * Позиции документа постранично. Нужны и для пакетной отправки, и для проверки доставки:
     * раскрытые в документе `positions` API отдаёт не больше 100 строк, а в накладной их
     * может быть несколько сотен.
     */
    @GET("entity/{type}/{id}/positions")
    suspend fun positions(
        @Path("type") type: String,
        @Path("id") id: String,
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 1000,
        @Query("expand") expand: String? = "assortment",
    ): JsonObject

    /**
     * Запись количества в существующую позицию документа.
     *
     * PATCH в API 1.2 нет: любой `PATCH entity/...` отдаёт 405 с кодом 1039, поэтому частичного
     * обновления не существует. Писать документ целиком нельзя — `PUT entity/{type}/{id}`
     * заменяет набор позиций и стирает всё, что добавили из веб-интерфейса или со второго ТСД.
     * Остаётся адресная запись в саму позицию: она меняет только эту строку, а повтор того же
     * запроса результат не меняет (значение абсолютное, а не приращение).
     */
    @PUT("entity/{type}/{id}/positions/{positionId}")
    suspend fun updatePosition(
        @Path("type") type: String,
        @Path("id") id: String,
        @Path("positionId") positionId: String,
        @Body body: JsonObject,
    ): JsonObject

    /**
     * Новая позиция в уже существующем документе: товара в накладной ещё нет, обновлять нечего.
     * Тело — `assortment.meta` товара и количество.
     *
     * Ответ — **массив** созданных позиций (`JsonArray`), даже когда в теле один объект:
     * `[{"meta":{...},"id":"...","quantity":2.0,...}]`. Поэтому возвращаем `JsonElement`,
     * а не `JsonObject`: с `JsonObject` Gson падает «Expected a JsonObject but was a JsonArray»
     * и новая позиция никогда не доезжает до документа (проверено на реальном API 2026-12-19).
     */
    @POST("entity/{type}/{id}/positions")
    suspend fun addPosition(
        @Path("type") type: String,
        @Path("id") id: String,
        @Body body: JsonObject,
    ): JsonElement

    /** Справочник единиц измерения: у товара `uom` приходит только как meta-ссылка. */
    @GET("entity/uom")
    suspend fun uoms(@Query("limit") limit: Int = 100): JsonObject

    /** Склад отдельным запросом — если в документе он не раскрыт. */
    @GET("entity/store/{id}")
    suspend fun store(@Path("id") id: String): JsonObject

    @GET("report/stock/all")
    suspend fun stock(
        @Query("filter") filter: String,
        @Query("groupBy") groupBy: String? = null,
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 1000,
    ): JsonObject

    /**
     * Склады (`entity/store`) постранично: `meta.href` и `name` — для справочника «остатки по складам».
     *
     * Отчёт `report/stock/bystore` (все склады одной таблицей) не используем: сервер собирает его
     * ~13 с на страницу по 1000 позиций даже на 3000 товарах, и загрузка справочника упиралась в
     * таймаут чтения («Нет связи с сервером»). Остатки по каждому складу берём тем же отчётом
     * `report/stock/all` с фильтром `store=<ссылка>` ([stock]), что и загрузка базы перемещения.
     */
    @GET("entity/store")
    suspend fun stores(
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 1000,
    ): JsonObject

    /** Вся номенклатура постранично, без фильтра: код, артикул, штрихкоды, название, единица измерения. */
    @GET("entity/assortment")
    suspend fun assortmentPage(
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 1000,
    ): JsonObject

    /**
     * Ячейки склада (`entity/store/{id}/slots`) — адресное хранение: `id`, `name`, `barcode`.
     * Пустой список означает, что у склада ячеек нет. Ячейки есть не у всех складов.
     */
    @GET("entity/store/{id}/slots")
    suspend fun slots(
        @Path("id") id: String,
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 1000,
    ): JsonObject

    /**
     * Краткий отчёт «Остатки по ячейкам» (`report/stock/byslot/current`): массив строк
     * `{assortmentId, storeId, slotId, stock}` — только товары, лежащие в ячейках (товары вне ячеек
     * в отчёт не попадают). Без листания: всё приходит одним ответом. В фильтре обязателен
     * `storeId=<uuid>[,<uuid>…]` (или `assortmentId`). Отчёт только на текущий момент — параметра
     * `moment` у него нет.
     */
    @GET("report/stock/byslot/current")
    suspend fun stockBySlot(
        @Query("filter") filter: String,
    ): JsonArray
}
