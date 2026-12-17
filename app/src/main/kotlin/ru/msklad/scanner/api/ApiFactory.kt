package ru.msklad.scanner.api

import okhttp3.Credentials
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

object ApiFactory {
    const val BASE_URL = "https://api.moysklad.ru/api/remap/1.2/"

    /**
     * Отчёты МойСклад (`report/...`) собираются на сервере долго: «Остатки по складам» на 3000
     * товаров — около 13 с на страницу. Общий readTimeout 30 с рвал такие запросы (IOException →
     * «Нет связи с сервером»), поэтому для `report/` запас больше; остальные запросы (сканер,
     * документы) ждут по-прежнему 30 с.
     */
    private const val REPORT_READ_TIMEOUT_SECONDS = 90L

    private val rateLimit = RateLimitInterceptor()

    // OkHttp сам добавляет Accept-Encoding: gzip и прозрачно распаковывает ответ.
    fun create(
        login: String,
        password: String,
        onNetworkLine: ((String) -> Unit)? = null,
    ): MoySkladApi {
        val auth = Credentials.basic(login, password, Charsets.UTF_8)
        val builder = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
        // Лента снаружи ограничителя частоты: строка запроса появляется сразу, а не после
        // полусекундного ожидания слота — иначе экран снова выглядит зависшим.
        if (onNetworkLine != null) builder.addInterceptor(NetworkLogInterceptor(onNetworkLine))
        val client = builder
            .addInterceptor(rateLimit)
            .addInterceptor { chain ->
                chain.proceed(
                    chain.request().newBuilder()
                        .header("Authorization", auth)
                        .header("Accept", "application/json;charset=utf-8")
                        .build()
                )
            }
            .addInterceptor { chain ->
                val request = chain.request()
                if (request.url.encodedPath.contains("/report/")) {
                    chain.withReadTimeout(REPORT_READ_TIMEOUT_SECONDS.toInt(), TimeUnit.SECONDS).proceed(request)
                } else {
                    chain.proceed(request)
                }
            }
            .build()
        return Retrofit.Builder()
            .baseUrl(BASE_URL)
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(MoySkladApi::class.java)
    }
}
