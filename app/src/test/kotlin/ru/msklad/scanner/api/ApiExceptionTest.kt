package ru.msklad.scanner.api

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/**
 * Признак «сервер мог применить строку» (1.8.0).
 *
 * От него зависит, что делать со строкой очереди после ошибки: повторить сразу (исход известен —
 * строка не дошла) или оставить с меткой и решить судьбу сверкой остатков (исход неизвестен).
 * Ошибка в эту сторону дороже: слепой повтор перемещения спишет товар дважды.
 */
class ApiExceptionTest {

    @Test
    fun `обрыв связи - исход неизвестен`() {
        assertTrue(IOException("timeout").mayHaveApplied)
        assertTrue(ApiException("Нет связи", IOException("timeout")).mayHaveApplied)
    }

    @Test
    fun `логическая ошибка без причины - исход известен`() {
        assertFalse(ApiException("Товар не найден").mayHaveApplied)
    }

    @Test
    fun `отказ по правам и лимиту - запрос до документа не дошёл`() {
        // 401/403/429: повторять безопасно, сервер строку не применял.
        assertFalse(ApiException("Нет прав", httpCode(403)).mayHaveApplied)
        assertFalse(ApiException("Много запросов", httpCode(429)).mayHaveApplied)
    }

    @Test
    fun `ответ 5xx - сервер мог применить строку`() {
        assertTrue(ApiException("Ошибка API (500)", httpCode(500)).mayHaveApplied)
        assertTrue(ApiException("Ошибка API (503)", httpCode(503)).mayHaveApplied)
    }

    @Test
    fun `посторонняя ошибка признаком не считается`() {
        assertFalse(IllegalStateException("что-то").mayHaveApplied)
    }

    private fun httpCode(code: Int) = retrofit2.HttpException(
        retrofit2.Response.error<Any>(
            okhttp3.ResponseBody.create(null, ""),
            okhttp3.Response.Builder()
                .code(code)
                .message("error")
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .request(okhttp3.Request.Builder().url("https://api.moysklad.ru/api/remap/1.2/").build())
                .build(),
        )
    )
}
