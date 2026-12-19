package ru.msklad.scanner.api

import com.google.gson.JsonParser
import retrofit2.HttpException
import ru.msklad.scanner.AppText
import ru.msklad.scanner.R
import java.io.IOException

class ApiException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Ошибка, при которой продолжать пакетную выгрузку бессмысленно: нет связи, сервер перегружен (429/5xx)
 * или не принимает учётные данные (401/403). Остальные ошибки относятся к конкретной строке
 * (недостаточно товара, товар удалён и т.п.) — выгрузка остальных строк продолжается.
 */
val Throwable.abortsBatch: Boolean
    get() {
        val root = if (this is ApiException) cause ?: return false else this
        return when (root) {
            is IOException -> true
            is HttpException -> root.code() == 429 || root.code() == 401 || root.code() == 403 || root.code() >= 500
            else -> false
        }
    }

/** Превышен лимит запросов МойСклад (429) — имеет смысл подождать и повторить. */
val Throwable.isRateLimited: Boolean
    get() = ((this as? ApiException)?.cause ?: this).let { it is HttpException && it.code() == 429 }

suspend fun <T> apiCall(block: suspend () -> T): T {
    try {
        return block()
    } catch (e: ApiException) {
        throw e
    } catch (e: HttpException) {
        throw ApiException(httpMessage(e), e)
    } catch (e: IOException) {
        throw ApiException(AppText.get(R.string.error_no_connection), e)
    }
}

private fun httpMessage(e: HttpException): String {
    val detail = runCatching {
        val body = e.response()?.errorBody()?.string().orEmpty()
        JsonParser.parseString(body).asJsonObject
            .getAsJsonArray("errors")?.firstOrNull()?.asJsonObject
            ?.get("error")?.asString
    }.getOrNull()
    val base = when (e.code()) {
        401, 403 -> AppText.get(R.string.error_http_auth)
        404 -> AppText.get(R.string.error_http_not_found)
        429 -> AppText.get(R.string.error_http_too_many)
        else -> AppText.get(R.string.error_http_code, e.code())
    }
    return if (detail.isNullOrBlank()) base else AppText.get(R.string.error_with_detail, base, detail)
}
