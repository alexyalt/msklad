package ru.msklad.scanner.data

import com.google.gson.JsonObject
import ru.msklad.scanner.AppText
import ru.msklad.scanner.R
import ru.msklad.scanner.api.MoySkladApi
import ru.msklad.scanner.api.href
import ru.msklad.scanner.api.rows
import ru.msklad.scanner.api.str

/**
 * Единицы измерения: имя из поля `uom` ответа, а если его нет — из справочника `entity/uom`
 * (один запрос на всё время жизни, как и раньше). Вынесено из `DocumentRepository` (1.13.0).
 */
internal class UomResolver(private val api: MoySkladApi) {

    private var uomCache: Map<String, String>? = null

    suspend fun name(element: JsonObject?): String {
        element?.str("name")?.takeIf { it.isNotBlank() }?.let { return it }
        val fromDictionary = element?.href()?.let { href ->
            uomDictionary()[href.substringAfterLast('/')]
        }.orEmpty()
        return fromDictionary.ifBlank { AppText.get(R.string.default_uom) }
    }

    private suspend fun uomDictionary(): Map<String, String> {
        uomCache?.let { return it }
        val map = HashMap<String, String>()
        runCatching {
            val rows = api.uoms(limit = UOM_LIMIT).rows()
            for (row in rows) {
                val id = row.str("id") ?: row.href()?.substringAfterLast('/') ?: continue
                val name = row.str("name").orEmpty()
                if (name.isNotBlank()) map[id] = name
            }
        }
        uomCache = map
        return map
    }
}
