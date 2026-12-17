package ru.msklad.scanner.api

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
     */
    @POST("entity/{type}/{id}/positions")
    suspend fun addPosition(
        @Path("type") type: String,
        @Path("id") id: String,
        @Body body: JsonObject,
    ): JsonObject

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
     * Отчёт «Остатки по складам»: строка — позиция номенклатуры (`meta.href`), `stockByStore[]` — остаток на
     * каждом складе (`meta.href`, `name`, `stock`). Названия, кода, артикула и штрихкода в строке нет —
     * их даёт [assortmentPage]. Тяжёлый: тянется постранично только по запросу из настроек.
     */
    @GET("report/stock/bystore")
    suspend fun stockByStore(
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 1000,
    ): JsonObject

    /** Вся номенклатура постранично, без фильтра: код, артикул, штрихкоды, название, единица измерения. */
    @GET("entity/assortment")
    suspend fun assortmentPage(
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 1000,
    ): JsonObject
}
