package ru.msklad.scanner.data

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Чтение локального снапшота с нормализацией под 1.8.0.
 *
 * Почему отдельным классом: Gson не вызывает конструктор Kotlin-класса и не применяет дефолты полей.
 * Для любого ключа, которого нет в JSON (старый снапшот), поле остаётся `null`/`0`/`false`.
 * Поэтому нормализация сделана на уровне JSON-дерева до разбора — так её видно целиком и её можно
 * проверить JVM-тестом без Android (`SnapshotCodecTest`).
 *
 * Что нормализуется:
 * - отсутствующие `items`/`pending` → пустые массивы;
 * - строки очереди без `productHref` (или без `type`/`quantity`) → отбрасываются и считаются
 *   в [OfflineSnapshot.unreadable], а не теряются молча;
 * - отсутствующие `stockMoment`, `sourceHref`, `targetHref`, `delivery` → `null`/пустая строка;
 * - мусор в JSON (обрезанный файл, не объект) → пустой снапшот вместо падения.
 */
object SnapshotCodec {

    fun decode(gson: Gson, raw: String?): OfflineSnapshot {
        if (raw.isNullOrBlank()) return OfflineSnapshot()
        val root = runCatching { JsonParser.parseString(raw) }.getOrNull() ?: return OfflineSnapshot()
        if (!root.isJsonObject) return OfflineSnapshot()
        val obj = root.asJsonObject

        if (!obj.has("items") || obj.get("items") == null || obj.get("items").isJsonNull || !obj.get("items").isJsonArray) {
            obj.add("items", JsonArray())
        }

        var dropped = 0
        val kept = JsonArray()
        val rawPending = obj.get("pending")
        if (rawPending != null && rawPending.isJsonArray) {
            for (element in rawPending.asJsonArray) {
                val line = element as? JsonObject
                if (line == null) {
                    dropped++
                    continue
                }
                val href = line.get("productHref")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val type = line.get("type")?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                val qty = line.get("quantity")?.takeIf { it.isJsonPrimitive }?.asDouble ?: 0.0
                if (href.isBlank() || type.isBlank() || qty <= 0.0) {
                    dropped++
                    continue
                }
                // delivery = null в JSON — то же самое, что отсутствие ключа: исход не помечен.
                val delivery = line.get("delivery")
                if (delivery == null || delivery.isJsonNull) line.remove("delivery")
                kept.add(line)
            }
        }
        obj.add("pending", kept)

        val parsed = runCatching { gson.fromJson(obj, OfflineSnapshot::class.java) }.getOrNull()
            ?: return OfflineSnapshot()

        val pending = parsed.pending.orEmpty().filterNotNull()
        // unreadable живёт до тех пор, пока в очереди что-то есть: после очистки/полной отправки
        // счётчик обнуляется, иначе он висел бы в сводке вечно.
        val unreadable = when {
            dropped > 0 -> maxOf(parsed.unreadable, dropped)
            pending.isEmpty() -> 0
            else -> maxOf(parsed.unreadable, 0)
        }

        return parsed.copy(
            items = parsed.items.orEmpty().filterNotNull(),
            pending = pending,
            stockMoment = parsed.stockMoment.orEmpty(),
            sourceHref = parsed.sourceHref?.takeIf { it.isNotBlank() },
            targetHref = parsed.targetHref?.takeIf { it.isNotBlank() },
            unreadable = unreadable,
        )
    }
}
