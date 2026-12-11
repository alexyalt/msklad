package ru.msklad.scanner.api

import com.google.gson.JsonObject
import retrofit2.http.Body
import retrofit2.http.GET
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

    @PUT("entity/{type}/{id}")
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

    /**
     * Остатки по складам (1.8.0): одна строка товара с массивом `stockByStore`, то есть оба склада
     * перемещения за один запрос. Нужен сверке гибрида: `report/stock/all` пришлось бы спрашивать
     * по разу на склад.
     */
    @GET("report/stock/bystore")
    suspend fun stockByStore(
        @Query("filter") filter: String,
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 1000,
    ): JsonObject
}
