package ru.msklad.scanner.data

import com.google.gson.JsonObject
import ru.msklad.scanner.api.str

/**
 * Чтение полей ответов МойСклада, общее для загрузчиков (вынесено из `DocumentRepository`
 * при разбиении на части, 1.13.0). Тела функций не менялись.
 */

/**
 * Все штрихкоды карточки товара: массив `barcodes` в порядке карточки плюс поле `barcode`, если есть.
 * В API 1.2 штрихкод — это объект с полем по формату (`ean13`, `ean8`, `code128`, `gtin`, `upc`),
 * а не `{code: ...}`: из-за чтения одного `code` догонка из 1.9.x не находила ни одного штрихкода.
 */
internal fun cardBarcodes(card: JsonObject): List<String> {
    val result = barcodes(card).toMutableList()
    card.str("barcode")?.takeIf { it.isNotBlank() }?.let { if (it !in result) result.add(it) }
    return result
}

internal fun uuidOf(href: String): String? {
    val id = href.substringBefore('?').substringAfterLast('/')
    return id.takeIf { UUID_REGEX.matches(it) }
}

internal data class StockRow(
    val name: String,
    val code: String,
    val article: String,
    val barcodes: List<String>,
    val uom: String,
    val metaType: String,
    val qty: Double,
)

internal fun barcodes(row: JsonObject): List<String> {
    val element = row.get("barcodes") ?: return emptyList()
    if (!element.isJsonArray) return emptyList()
    return element.asJsonArray.mapNotNull { item ->
        if (item.isJsonPrimitive) {
            return@mapNotNull runCatching { item.asString }.getOrNull()?.takeIf { it.isNotBlank() }
        }
        val obj = item.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
        BARCODE_FIELDS.firstNotNullOfOrNull { obj.str(it)?.takeIf(String::isNotBlank) }
    }.distinct()
}

internal fun JsonObject.stockQuantity(): Double = when {
    has("stock") -> get("stock").asDouble
    has("quantity") -> get("quantity").asDouble
    has("availableStock") -> get("availableStock").asDouble
    else -> 0.0
}
