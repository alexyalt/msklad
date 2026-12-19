package ru.msklad.scanner.api

import com.google.gson.JsonObject
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory

/**
 * Контракт МойСклада: `POST entity/{type}/{id}/positions` отвечает МАССИВОМ созданных позиций,
 * даже когда в теле запроса один объект. Пока `addPosition` был объявлен как `JsonObject`,
 * Gson падал «Expected a JsonObject but was a JsonArray», и новый товар никогда не доезжал
 * до документа (проверено на реальном аккаунте 2026-12-19).
 *
 * Здесь настоящий Retrofit + Gson против локального HTTP-ответа с массивом: если кто-то снова
 * поменяет тип ответа на `JsonObject`, тест упадёт.
 */
class AddPositionResponseTest {

    @Test
    fun `ответ на новую позицию — массив и читается без исключения`() = runBlocking {
        val json = """[{"meta":{"href":"https://api.moysklad.ru/api/remap/1.2/entity/move/doc-1/positions/pos-1","type":"moveposition"},"id":"pos-1","quantity":2.0}]"""
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val worker = thread(name = "add-position-http") {
            runCatching {
                server.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val body = json.toByteArray(Charsets.UTF_8)
                    val out = socket.getOutputStream()
                    out.write(
                        (
                            "HTTP/1.1 200 OK\r\n" +
                                "Content-Type: application/json; charset=utf-8\r\n" +
                                "Content-Length: ${body.size}\r\n" +
                                "Connection: close\r\n\r\n"
                            ).toByteArray(Charsets.US_ASCII)
                    )
                    out.write(body)
                    out.flush()
                }
            }
        }
        try {
            val api = Retrofit.Builder()
                .baseUrl("http://127.0.0.1:${server.localPort}/")
                .addConverterFactory(GsonConverterFactory.create())
                .build()
                .create(MoySkladApi::class.java)

            val response = api.addPosition("move", "doc-1", JsonObject())

            assertTrue(response.isJsonArray)
            assertEquals("pos-1", response.asJsonArray.get(0).asJsonObject.get("id").asString)
        } finally {
            server.close()
            worker.join(2_000)
        }
    }
}
