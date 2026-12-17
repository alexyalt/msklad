package ru.msklad.scanner.data

import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken

/**
 * Кодек локальной базы: снимок ⇄ JSON, перенос данных 1.7.0 и защита от мусора на диске.
 *
 * Вынесен из [OfflineStore] намеренно: здесь вся логика формата, и её можно проверить без
 * Android. Хранилище остаётся тонкой обвязкой над [Prefs].
 *
 * Gson не пользуется конструктором Kotlin: отсутствующие в JSON поля приходят как `null`,
 * даже если в модели объявлен не-null тип. Поэтому всё, что читается с диска, прогоняется
 * через явные проверки — иначе приложение падает на первом же старом снимке.
 */
class OfflineCodec(
    private val gson: Gson = Gson(),
    private val now: () -> Long = System::currentTimeMillis,
) {

    /**
     * Снимок в строку. Схема проставляется здесь, а не у вызывающего: на диске не должно
     * остаться чужой версии, иначе после отката приложения данные прочитаются как новые.
     */
    fun encode(snapshot: OfflineSnapshot): String = gson.toJson(
        snapshot.copy(schema = OfflineSnapshot.SCHEMA, savedAt = now())
    )

    /** Строка с диска в снимок. Пусто, мусор и чужой формат дают пустую базу, а не падение. */
    fun decode(raw: String?): OfflineSnapshot {
        if (raw.isNullOrBlank()) return OfflineSnapshot()
        val parsed = runCatching { gson.fromJson(raw, OfflineSnapshot::class.java) }.getOrNull()
            ?: return OfflineSnapshot()
        return parsed.sanitized()
    }

    /** Разрешённые документы: один на тип, без пустых идентификаторов. */
    fun encodeDocs(docs: Collection<DocInfo>): String =
        gson.toJson(docs.filter { it.id.isNotBlank() }.distinctBy { it.type })

    fun decodeDocs(raw: String?): Map<DocumentType, DocInfo> {
        if (raw.isNullOrBlank()) return emptyMap()
        val type = object : TypeToken<List<DocInfo>>() {}.type
        val list = runCatching { gson.fromJson<List<DocInfo>>(raw, type) }.getOrNull().orEmpty()
        return list
            .filter { it != null && !it.id.isNullOrBlank() && it.type != null }
            .associateBy { it.type }
    }

    fun encodeLines(lines: List<String>): String = gson.toJson(lines)

    fun decodeLines(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val type = object : TypeToken<List<String>>() {}.type
            gson.fromJson<List<String>>(raw, type).orEmpty()
        }.getOrDefault(emptyList())
    }

    /**
     * Справочник «остатки по складам» (1.11.0): тяжёлый, лежит в отдельном файле и читается только по запросу.
     * Схема, как и у снимка, проставляется при записи.
     */
    fun encodeDirectory(directory: StockDirectory): String = gson.toJson(
        directory.copy(schema = StockDirectory.SCHEMA, savedAt = now())
    )

    /** Строка с диска в справочник. Пусто, мусор и чужой формат дают пустой справочник, а не падение. */
    fun decodeDirectory(raw: String?): StockDirectory {
        if (raw.isNullOrBlank()) return StockDirectory()
        val parsed = runCatching { gson.fromJson(raw, StockDirectory::class.java) }.getOrNull()
            ?: return StockDirectory()
        // Старый формат (до иерархии складов) содержит лишние родительские склады — перекачаем.
        if (parsed.schema != StockDirectory.SCHEMA) return StockDirectory()
        return parsed.sanitizedDirectory()
    }

    /**
     * Что сделать с файлом 1.7.0 на этом запуске.
     *
     * Перенос выполняется один раз: отметка [Migration.markMigrated] ставится всегда, иначе
     * приложение будет пытаться перенести одно и то же на каждом старте. Новый снимок главнее
     * старого — если он уже записан, переносить нечего. Нечитаемый файл 1.7.0 не удаляем:
     * это данные клиента, и стереть их из-за ошибки разбора нельзя.
     */
    fun planMigration(alreadyMigrated: Boolean, legacy: String?, current: String?): Migration {
        if (alreadyMigrated) return Migration(markMigrated = false)
        if (legacy.isNullOrBlank()) return Migration(markMigrated = true)
        val migrated = decodeLegacy(legacy)
        val apply = migrated != null && current.isNullOrBlank()
        return Migration(
            markMigrated = true,
            snapshot = if (apply) gson.toJson(migrated) else null,
            dropLegacy = apply,
        )
    }

    /**
     * Разбор снимка 1.7.0: товары остатков и неотправленная очередь `pending`.
     *
     * Журнал отсканированного намеренно не импортируется: часть тех строк уже ушла на сервер,
     * и повторная отправка задвоила бы количество. `null` — файл не разобрать.
     */
    fun decodeLegacy(raw: String): OfflineSnapshot? = runCatching {
        val root = JsonParser.parseString(raw).asJsonObject
        val items = root.array("items").mapNotNull { element ->
            val obj = element.asJsonObject
            val href = obj.string("href")
            if (href.isBlank()) null else OfflineItem(
                href = href,
                name = obj.string("name"),
                code = obj.string("code"),
                article = obj.string("article"),
                barcode = obj.string("barcode"),
                uom = obj.string("uom"),
                sourceQty = obj.number("sourceQty"),
                targetQty = obj.number("targetQty"),
            )
        }
        var seq = 1L
        val entries = root.array("pending").mapNotNull { element ->
            val obj = element.asJsonObject
            val type = runCatching { DocumentType.valueOf(obj.string("type")) }.getOrNull()
                ?: return@mapNotNull null
            val href = obj.string("productHref")
            if (href.isBlank()) return@mapNotNull null
            JournalEntry(
                seq = seq++,
                code = obj.string("code"),
                name = obj.string("name"),
                productHref = href,
                quantity = obj.number("quantity"),
                docType = type,
                uom = obj.string("uom"),
                state = LineState.QUEUED,
                createdAt = now(),
            )
        }
        OfflineSnapshot(
            schema = OfflineSnapshot.SCHEMA,
            savedAt = now(),
            sourceName = root.string("sourceName"),
            targetName = root.string("targetName"),
            items = items,
            entries = entries,
            nextSeq = seq,
        )
    }.getOrNull()
}

/**
 * План переноса данных при запуске: [markMigrated] — поставить отметку «перенос выполнен»,
 * [snapshot] — записать перенесённый снимок, [dropLegacy] — убрать файл 1.7.0.
 */
data class Migration(
    val markMigrated: Boolean,
    val snapshot: String? = null,
    val dropLegacy: Boolean = false,
)

// ------------------------------------------------------------------ защита от null с диска

@Suppress("USELESS_CAST", "UNCHECKED_CAST")
private fun OfflineSnapshot.sanitized(): OfflineSnapshot {
    val safeItems = (items as List<OfflineItem>?).orEmpty().mapNotNull { item ->
        if (item === null) return@mapNotNull null
        val href = (item.href as String?).orEmpty()
        if (href.isBlank()) return@mapNotNull null
        OfflineItem(
            href = href,
            name = (item.name as String?).orEmpty(),
            code = (item.code as String?).orEmpty(),
            article = (item.article as String?).orEmpty(),
            barcode = (item.barcode as String?).orEmpty(),
            barcodes = (item.barcodes as List<String>?).orEmpty()
                .mapNotNull { barcode -> barcode as String? }
                .filter { it.isNotBlank() },
            uom = (item.uom as String?).orEmpty(),
            metaType = (item.metaType as String?)?.takeIf { it.isNotBlank() } ?: "product",
            sourceQty = (item.sourceQty as Double?) ?: 0.0,
            targetQty = (item.targetQty as Double?) ?: 0.0,
        )
    }
    val safeEntries = (entries as List<JournalEntry>?).orEmpty().mapNotNull { entry ->
        if (entry === null) return@mapNotNull null
        val type = (entry.docType as DocumentType?) ?: DocumentType.MOVE
        val state = (entry.state as LineState?) ?: LineState.QUEUED
        JournalEntry(
            seq = (entry.seq as Long?) ?: 0L,
            code = (entry.code as String?).orEmpty(),
            name = (entry.name as String?).orEmpty(),
            productHref = (entry.productHref as String?).orEmpty(),
            quantity = (entry.quantity as Double?) ?: 0.0,
            docType = type,
            uom = (entry.uom as String?).orEmpty(),
            state = state,
            error = (entry.error as String?).orEmpty(),
            createdAt = (entry.createdAt as Long?) ?: 0L,
            sentAt = (entry.sentAt as Long?) ?: 0L,
            // База появилась в 1.8.1. Пропустить её здесь — значит потерять точку отсчёта
            // при каждом чтении с диска и пересчитать количество заново на следующей отправке.
            baseline = entry.baseline as Double?,
        )
    }.filter { it.seq > 0L }
    val maxSeq = safeEntries.maxOfOrNull { it.seq } ?: 0L
    return copy(
        schema = OfflineSnapshot.SCHEMA,
        sourceName = (sourceName as String?).orEmpty(),
        targetName = (targetName as String?).orEmpty(),
        items = safeItems,
        entries = safeEntries.sortedBy { it.seq },
        nextSeq = maxOf((nextSeq as Long?) ?: 1L, maxSeq + 1),
    )
}

@Suppress("USELESS_CAST", "UNCHECKED_CAST")
private fun StockDirectory.sanitizedDirectory(): StockDirectory {
    val safeStores = (stores as List<StoreRef>?).orEmpty().mapNotNull { store ->
        if (store === null) return@mapNotNull null
        val href = (store.href as String?).orEmpty()
        if (href.isBlank()) return@mapNotNull null
        StoreRef(href, (store.name as String?).orEmpty())
    }
    val safeItems = (items as List<StockItem>?).orEmpty().mapNotNull { item ->
        if (item === null) return@mapNotNull null
        val href = (item.href as String?).orEmpty()
        if (href.isBlank()) return@mapNotNull null
        val quantities = LinkedHashMap<String, Double>()
        val rawStores: Map<*, *>? = item.stores as Map<*, *>?
        rawStores?.forEach { (key, value) ->
            val storeHref = key as? String
            val quantity = value as? Double
            if (!storeHref.isNullOrBlank() && quantity != null) quantities[storeHref] = quantity
        }
        StockItem(
            href = href,
            name = (item.name as String?).orEmpty(),
            code = (item.code as String?).orEmpty(),
            article = (item.article as String?).orEmpty(),
            barcodes = (item.barcodes as List<String>?).orEmpty()
                .mapNotNull { barcode -> barcode as String? }
                .filter { it.isNotBlank() },
            uom = (item.uom as String?).orEmpty(),
            metaType = (item.metaType as String?)?.takeIf { it.isNotBlank() } ?: "product",
            stores = quantities,
        )
    }
    return copy(
        schema = StockDirectory.SCHEMA,
        stores = safeStores,
        items = safeItems,
    )
}

private fun JsonObject.array(name: String): List<JsonElement> {
    val element = get(name) ?: return emptyList()
    if (!element.isJsonArray) return emptyList()
    return (element as JsonArray).filterNotNull()
}

private fun JsonObject.string(name: String): String {
    val element = get(name) ?: return ""
    return if (element.isJsonPrimitive) runCatching { element.asString }.getOrDefault("") else ""
}

private fun JsonObject.number(name: String): Double {
    val element = get(name) ?: return 0.0
    return if (element.isJsonPrimitive) runCatching { element.asDouble }.getOrDefault(0.0) else 0.0
}
