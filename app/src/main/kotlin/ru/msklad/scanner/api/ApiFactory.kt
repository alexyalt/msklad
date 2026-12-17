package ru.msklad.scanner.api

import okhttp3.Credentials
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

object ApiFactory {
    const val BASE_URL = "https://api.moysklad.ru/api/remap/1.2/"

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
            .build()
        return Retrofit.Builder()
            .baseUrl(BASE_URL)
            .client(client)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(MoySkladApi::class.java)
    }
}
