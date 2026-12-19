package ru.msklad.scanner.api

import com.google.gson.JsonParser
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import okio.Buffer
import ru.msklad.scanner.AppText
import ru.msklad.scanner.R
import java.io.IOException
import java.math.BigDecimal
import java.util.concurrent.TimeUnit

/**
 * Живая лента обмена с сервером для блока результата на экране сканирования.
 *
 * Отправка идёт по одному запросу на товар (лимит МойСклад — 2 запроса в секунду), и без ленты
 * экран выглядит зависшим. Перехватчик пишет строку запроса до отправки и строку ответа после,
 * поэтому прогресс виден сразу, ещё до прихода ответа.
 *
 * Секретов в ленту не попадает: заголовок Authorization и тело запроса, кроме количества,
 * не выводятся. Тело запроса сокращается до `кол-во N`, а UUID в пути — до 8 символов.
 */
class NetworkLogInterceptor(
    private val onLine: (String) -> Unit,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        val query = NetworkLog.query(request)
        val body = NetworkLog.body(request)
        onLine(
            buildString {
                append("→ ").append(request.method).append(' ').append(NetworkLog.path(request.url.encodedPath))
                if (query.isNotEmpty()) append('?').append(query)
                if (body.isNotEmpty()) append(' ').append(body)
            }
        )

        val started = System.nanoTime()
        val response = try {
            chain.proceed(request)
        } catch (e: IOException) {
            onLine(
                AppText.get(
                    R.string.network_log_no_connection,
                    (e.message ?: e::class.java.simpleName).take(NetworkLog.MAX_TEXT),
                )
            )
            throw e
        }
        val millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        val error = NetworkLog.responseError(response)
        onLine(
            buildString {
                append("← ").append(response.code)
                if (error != null) append(" · ").append(error)
                append(AppText.get(R.string.network_log_ms, millis))
            }
        )
        return response
    }
}

/** Чистые преобразования строк ленты: вынесены, чтобы проверяться юнит-тестами без сети. */
object NetworkLog {
    const val MAX_TEXT = 80
    private const val MAX_BODY = 60

    private val UUID =
        Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
    private val SPACES = Regex("\\s+")

    /** Путь без общего префикса API и с короткими UUID: строка должна влезать в блок результата. */
    fun path(encodedPath: String): String {
        val relative = encodedPath.substringAfter("/api/remap/1.2/", encodedPath)
        return UUID.replace(relative) { match -> match.value.take(8) }
    }

    /** Из query оставляем только смещения и лимиты: фильтр с href склада в ленту не поместится. */
    fun query(request: Request): String = buildList {
        for (name in request.url.queryParameterNames) {
            if (name == "offset" || name == "limit") {
                request.url.queryParameter(name)?.let { add("$name=$it") }
            }
        }
    }.joinToString("&")

    /** Тело запроса: для позиции это количество, остальное сокращаем. */
    fun body(request: Request): String {
        val requestBody = request.body ?: return ""
        return try {
            val buffer = Buffer()
            requestBody.writeTo(buffer)
            summarize(buffer.readUtf8())
        } catch (e: Exception) {
            ""
        }
    }

    fun summarize(raw: String): String {
        val obj = runCatching { JsonParser.parseString(raw).asJsonObject }.getOrNull()
        val quantity = obj?.get("quantity")?.takeIf { it.isJsonPrimitive }?.let {
            runCatching { it.asDouble }.getOrNull()
        }
        if (quantity != null) return AppText.get(R.string.network_log_quantity, formatNumber(quantity))
        return compact(raw)
    }

    /** Сообщение об ошибке из тела ответа: `errors[0].error`, если сервер его прислал. */
    fun errorMessage(json: String?): String? {
        if (json.isNullOrBlank()) return null
        val obj = runCatching { JsonParser.parseString(json).asJsonObject }.getOrNull() ?: return null
        val errors = obj.get("errors") ?: return null
        if (!errors.isJsonArray) return null
        val first = errors.asJsonArray.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val message = first.get("error")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
        if (message.isBlank()) return null
        return if (message.length <= MAX_TEXT) message else message.take(MAX_TEXT - 1) + "…"
    }

    fun responseError(response: Response): String? = try {
        errorMessage(response.peekBody(PEEK_LIMIT).string())
    } catch (e: Exception) {
        null
    }

    private fun compact(raw: String): String {
        val text = SPACES.replace(raw, "")
        return if (text.length <= MAX_BODY) text else text.take(MAX_BODY - 1) + "…"
    }

    private fun formatNumber(value: Double): String =
        BigDecimal.valueOf(value).stripTrailingZeros().toPlainString()

    private const val PEEK_LIMIT = 8192L
}
