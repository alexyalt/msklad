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

/**
 * Значение с диска в нужном типе или запасное. Поля моделей объявлены не-null, но Gson мог
 * записать в них null (или чужой тип), поэтому значение читается как «что угодно» и проверяется
 * обычным проверяемым кастом — без ручных unchecked-приведений по всему разбору.
 */
private inline fun <reified T> Any?.orElse(fallback: T): T = this as? T ?: fallback

/** Список строк с диска: null, не-список и не-строки отбрасываются, пустые не нужны. */
private fun Any?.texts(): List<String> =
    (this as? List<*>)?.mapNotNull { it as? String }?.filter { it.isNotBlank() } ?: emptyList()

/** Список объектов нужного типа с диска: null и чужие элементы отбрасываются. */
private inline fun <reified T> Any?.objects(): List<T> =
    (this as? List<*>)?.mapNotNull { it as? T } ?: emptyList()

/** Необязательное число с диска: не число — значит «значения нет» (например, baseline). */
private fun Any?.numberOrNull(): Double? = this as? Double

/** Карта «склад → количество» с диска: не карта — разбирает вызывающий. */
private fun Any?.mapOrNull(): Map<*, *>? = this as? Map<*, *>

private fun OfflineSnapshot.sanitized(): OfflineSnapshot {
    val safeItems = items.objects<OfflineItem>().mapNotNull { item ->
        val href = item.href.orElse("")
        if (href.isBlank()) return@mapNotNull null
        OfflineItem(
            href = href,
            name = item.name.orElse(""),
            code = item.code.orElse(""),
            article = item.article.orElse(""),
            barcode = item.barcode.orElse(""),
            barcodes = item.barcodes.texts(),
            uom = item.uom.orElse(""),
            metaType = item.metaType.orElse("").takeIf { it.isNotBlank() } ?: "product",
            sourceQty = item.sourceQty.orElse(0.0),
            targetQty = item.targetQty.orElse(0.0),
            sourceCells = item.sourceCells.quantitiesOrEmpty(),
            targetCells = item.targetCells.quantitiesOrEmpty(),
        )
    }
    val safeSlots = slots.objects<SlotRef>().mapNotNull { slot ->
        val id = slot.id.orElse("")
        if (id.isBlank()) return@mapNotNull null
        SlotRef(id = id, storeHref = slot.storeHref.orElse(""), name = slot.name.orElse(""))
    }
    val safeEntries = entries.objects<JournalEntry>().mapNotNull { entry ->
        val type = entry.docType.orElse(DocumentType.MOVE)
        val state = entry.state.orElse(LineState.QUEUED)
        JournalEntry(
            seq = entry.seq.orElse(0L),
            code = entry.code.orElse(""),
            name = entry.name.orElse(""),
            productHref = entry.productHref.orElse(""),
            quantity = entry.quantity.orElse(0.0),
            docType = type,
            uom = entry.uom.orElse(""),
            state = state,
            error = entry.error.orElse(""),
            createdAt = entry.createdAt.orElse(0L),
            sentAt = entry.sentAt.orElse(0L),
            // База появилась в 1.8.1. Пропустить её здесь — значит потерять точку отсчёта
            // при каждом чтении с диска и пересчитать количество заново на следующей отправке.
            baseline = entry.baseline.numberOrNull(),
            // Ячейка хранения у строки списания/оприходования (1.16.0). Старые строки без неё читаются как раньше.
            slotHref = entry.slotHref.orElse(""),
            // Поля режима «Перемещения» (1.17.0). Старые строки без них читаются как инвентаризация.
            moveDocKey = entry.moveDocKey.orElse(""),
            moveTargetSlotHref = entry.moveTargetSlotHref.orElse(""),
            moveOrigin = entry.moveOrigin as? LineOrigin,
        )
    }.filter { it.seq > 0L }
    val safeMoves = moveDocs.objects<MoveDoc>().mapNotNull { doc ->
        val key = doc.key.orElse("")
        if (key.isBlank()) return@mapNotNull null
        MoveDoc(
            key = key,
            sourceStoreHref = doc.sourceStoreHref.orElse(""),
            sourceStoreName = doc.sourceStoreName.orElse(""),
            targetStoreHref = doc.targetStoreHref.orElse(""),
            targetStoreName = doc.targetStoreName.orElse(""),
            sourceSlotHref = doc.sourceSlotHref.orElse(""),
            sourceSlotName = doc.sourceSlotName.orElse(""),
            targetSlotHref = doc.targetSlotHref.orElse(""),
            targetSlotName = doc.targetSlotName.orElse(""),
            createdAt = doc.createdAt.orElse(0L),
            remoteId = doc.remoteId.orElse(""),
            remoteName = doc.remoteName.orElse(""),
            remoteMoment = doc.remoteMoment.orElse(""),
        )
    }
    val maxSeq = safeEntries.maxOfOrNull { it.seq } ?: 0L
    return copy(
        schema = OfflineSnapshot.SCHEMA,
        sourceName = sourceName.orElse(""),
        targetName = targetName.orElse(""),
        items = safeItems,
        entries = safeEntries.sortedBy { it.seq },
        nextSeq = maxOf(nextSeq.orElse(1L), maxSeq + 1),
        slots = safeSlots,
        moveDocs = safeMoves,
    )
}

private fun StockDirectory.sanitizedDirectory(): StockDirectory {
    val safeStores = stores.objects<StoreRef>().mapNotNull { store ->
        val href = store.href.orElse("")
        if (href.isBlank()) return@mapNotNull null
        StoreRef(href, store.name.orElse(""))
    }
    val safeItems = items.objects<StockItem>().mapNotNull { item ->
        val href = item.href.orElse("")
        if (href.isBlank()) return@mapNotNull null
        val quantities = LinkedHashMap<String, Double>()
        item.stores.mapOrNull()?.forEach { (key, value) ->
            val storeHref = key as? String
            val quantity = value as? Double
            if (!storeHref.isNullOrBlank() && quantity != null) quantities[storeHref] = quantity
        }
        StockItem(
            href = href,
            name = item.name.orElse(""),
            code = item.code.orElse(""),
            article = item.article.orElse(""),
            barcodes = item.barcodes.texts(),
            uom = item.uom.orElse(""),
            metaType = item.metaType.orElse("").takeIf { it.isNotBlank() } ?: "product",
            stores = quantities,
            cells = item.cells.quantitiesOrEmpty(),
        )
    }
    val safeSlots = slots.objects<SlotRef>().mapNotNull { slot ->
        val id = slot.id.orElse("")
        if (id.isBlank()) return@mapNotNull null
        SlotRef(id = id, storeHref = slot.storeHref.orElse(""), name = slot.name.orElse(""))
    }
    return copy(
        schema = StockDirectory.SCHEMA,
        stores = safeStores,
        items = safeItems,
        slots = safeSlots,
    )
}

/** Карта «id → количество» с диска: не карта — пусто; нечисловые и неположительные значения пропускаем. */
private fun Any?.quantitiesOrEmpty(): Map<String, Double> {
    val map = mapOrNull() ?: return emptyMap()
    val result = LinkedHashMap<String, Double>()
    map.forEach { (key, value) ->
        val id = key as? String
        val quantity = value as? Double
        if (!id.isNullOrBlank() && quantity != null && quantity > 0.0) result[id] = quantity
    }
    return result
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
