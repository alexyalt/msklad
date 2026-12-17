package ru.msklad.scanner.api

import com.google.gson.JsonElement
import com.google.gson.JsonObject

fun JsonObject.obj(name: String): JsonObject? =
    get(name)?.takeIf { it.isJsonObject }?.asJsonObject

fun JsonObject.str(name: String): String? =
    get(name)?.takeIf { it.isJsonPrimitive }?.asString

/** Число из JSON: строки-числа тоже читаются, отсутствующее или нечисловое поле — null. */
fun JsonObject.number(name: String): Double? =
    get(name)?.takeIf { it.isJsonPrimitive }?.let { runCatching { it.asDouble }.getOrNull() }

fun JsonObject.rows(): List<JsonObject> =
    getAsJsonArray("rows")?.mapNotNull { it.takeIf(JsonElement::isJsonObject)?.asJsonObject }.orEmpty()

fun JsonObject.href(): String? = obj("meta")?.str("href")?.substringBefore('?')

/** Родительский склад (`parent.meta.href`): верхние склады в иерархии — только группы. */
fun JsonObject.parentHref(): String? = obj("parent")?.href()

fun JsonObject.metaType(): String? = obj("meta")?.str("type")
