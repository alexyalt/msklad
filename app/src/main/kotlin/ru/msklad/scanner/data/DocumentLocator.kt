package ru.msklad.scanner.data

import com.google.gson.JsonObject
import ru.msklad.scanner.AppText
import ru.msklad.scanner.R
import ru.msklad.scanner.api.ApiException
import ru.msklad.scanner.api.MoySkladApi
import ru.msklad.scanner.api.apiCall
import ru.msklad.scanner.api.href
import ru.msklad.scanner.api.obj
import ru.msklad.scanner.api.rows
import ru.msklad.scanner.api.str

/**
 * Поиск и чтение документов МойСклада (`move`, `enter`, `loss`) и товара по точному коду
 * для экрана печати этикеток. Вынесено из `DocumentRepository` (1.13.0); тексты ошибок
 * и правила разбора полей складов не менялись.
 */
internal class DocumentLocator(
    private val api: MoySkladApi,
    private val uoms: UomResolver,
) {

    // ---------------------------------------------------------------- документы

    suspend fun findDocument(type: DocumentType, numberOrId: String): DocInfo = apiCall {
        val input = numberOrId.trim()
        if (input.isEmpty()) throw ApiException(emptyMessage(type))
        val doc = if (UUID_REGEX.matches(input)) {
            requestDocument(type, input.lowercase())
        } else {
            val found = requestList(type, "name=$input").rows().firstOrNull()
                ?: throw ApiException(notFoundMessage(type, input))
            requestDocument(type, found.str("id").orEmpty())
        }
        toDocInfo(type, doc, input)
    }

    suspend fun document(type: DocumentType, id: String): JsonObject = apiCall {
        api.document(type.apiName, id)
    }

    private suspend fun requestDocument(type: DocumentType, id: String): JsonObject = try {
        api.document(type.apiName, id)
    } catch (e: retrofit2.HttpException) {
        when (e.code()) {
            404 -> throw ApiException(notFoundMessage(type, id))
            400 -> throw ApiException(badRequestMessage(type))
            else -> throw e
        }
    }

    private suspend fun requestList(type: DocumentType, filter: String): JsonObject = try {
        api.documents(type.apiName, filter)
    } catch (e: retrofit2.HttpException) {
        if (e.code() == 400) api.documents(type.apiName, filter) else throw e
    }

    private suspend fun toDocInfo(type: DocumentType, doc: JsonObject, input: String = ""): DocInfo {
        val id = doc.str("id")
        if (id.isNullOrBlank()) throw ApiException(notFoundMessage(type, ""))
        val name = doc.str("name").orEmpty()
        val store = storeRef(firstRef(doc, SOURCE_FIELDS.getValue(type)), type, AppText.get(R.string.field_store))
        val target = if (type.hasTarget) storeRef(firstRef(doc, TARGET_FIELDS.getValue(type)), type, AppText.get(R.string.field_target_store)) else null
        return DocInfo(
            type = type,
            id = id,
            name = name,
            store = store,
            target = target,
            moment = doc.str("moment")?.takeIf { it.isNotBlank() },
            input = input.trim().takeIf { it.isNotEmpty() },
        )
    }

    /**
     * Первое непустое поле из списка. Нужно из-за перемещения: `entity/move` отдаёт склады как
     * `sourceStore`/`targetStore`, а `store`/`target` в ответе `null`, тогда как у оприходования
     * и списания склад лежит именно в `store`. Откат на старое имя оставлен на случай, если
     * сервер начнёт отдавать оба.
     */
    private fun firstRef(doc: JsonObject, names: List<String>): JsonObject? =
        names.firstNotNullOfOrNull { name -> doc.obj(name) }

    private suspend fun storeRef(element: JsonObject?, type: DocumentType, field: String): StoreRef {
        val href = element?.href()
            ?: throw ApiException(AppText.get(R.string.error_doc_field_missing, title(type), field))
        val name = element.str("name")?.takeIf { it.isNotBlank() } ?: storeName(href)
        return StoreRef(href, name)
    }

    private suspend fun storeName(href: String): String = try {
        api.store(href.substringAfterLast('/')).str("name").orEmpty()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        ""
    }

    // ---------------------------------------------------------------- позиции

    /** Все позиции документа постранично, с раскрытым товаром. */
    // ---------------------------------------------------------------- печать этикеток

    /**
     * Поиск товара по точному коду, артикулу или штрихкоду — для экрана печати этикеток.
     * Параметр `search` не используем: он отдаёт частичные совпадения и легко находит чужой товар.
     */
    suspend fun lookupProduct(code: String): ProductInfo = apiCall {
        val trimmed = code.trim()
        val product = findProduct(trimmed)
        ProductInfo(
            name = product.str("name").orEmpty(),
            code = product.str("code").orEmpty(),
            uom = uoms.name(product.obj("uom")),
        )
    }

    private suspend fun findProduct(code: String): JsonObject {
        for (field in SEARCH_FIELDS) {
            val row = try {
                api.assortment(filter = "$field=$code").rows().firstOrNull()
            } catch (e: retrofit2.HttpException) {
                // 400 — поле не поддерживает такой фильтр; пробуем следующее.
                if (e.code() == 400) null else throw e
            }
            if (row != null) return row
        }
        throw ApiException(AppText.get(R.string.error_product_not_found, code))
    }

    /** Подпись типа документа — из strings.xml (единый файл подписей). */
    private fun title(type: DocumentType): String = AppText.get(type.titleRes)

    private fun emptyMessage(type: DocumentType) =
        AppText.get(R.string.error_doc_number_required, title(type))

    private fun badRequestMessage(type: DocumentType) =
        AppText.get(R.string.error_doc_bad_request, title(type))

    private fun notFoundMessage(type: DocumentType, input: String) =
        if (input.isBlank()) AppText.get(R.string.error_doc_not_found, title(type))
        else AppText.get(R.string.error_doc_not_found_input, title(type), input)
}
