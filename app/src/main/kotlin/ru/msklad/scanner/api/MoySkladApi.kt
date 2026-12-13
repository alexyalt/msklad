package ru.msklad.scanner.api

import com.google.gson.JsonObject
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.PATCH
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
     * Частичное обновление документа: PATCH меняет только переданные поля, остальные позиции
     * и поля документа остаются как были. PUT здесь не годится — он заменяет набор позиций
     * целиком и стирает всё, что добавили в документ из веб-интерфейса или со второго ТСД.
     */
    @PATCH("entity/{type}/{id}")
    suspend fun updateDocument(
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
}
