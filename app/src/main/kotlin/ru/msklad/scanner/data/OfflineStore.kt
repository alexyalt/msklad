package ru.msklad.scanner.data

import android.content.Context
import com.google.gson.Gson
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken

/**
 * Хранилище локальной базы: снапшот остатков, журнал операций, разрешённые документы
 * и итог последней синхронизации.
 *
 * Всё лежит в одном SharedPreferences-файле: база и журнал меняются вместе, и держать их
 * в разных файлах — гарантированный рассинхрон при сбое между записями.
 *
 * С версии 1.8.0 схема снапшота — [OfflineSnapshot.SCHEMA]. Данные 1.7.0 переносятся один раз
 * в [migrateLegacy]: товары и неотправленная очередь остаются, а журнал сканов намеренно
 * не импортируется — часть тех строк уже ушла на сервер, и повторная отправка их бы задвоила.
 */
class OfflineStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val legacyPrefs = appContext.getSharedPreferences(LEGACY_PREFS, Context.MODE_PRIVATE)
    private val gson = Gson()

    fun load(): OfflineSnapshot {
        migrateLegacy()
        val raw = prefs.getString(KEY_SNAPSHOT, null) ?: return OfflineSnapshot()
        val parsed = runCatching { gson.fromJson(raw, OfflineSnapshot::class.java) }.getOrNull()
            ?: return OfflineSnapshot()
        return parsed.sanitized()
    }

    fun save(snapshot: OfflineSnapshot) {
        val normalized = snapshot.copy(
            schema = OfflineSnapshot.SCHEMA,
            savedAt = System.currentTimeMillis(),
        )
        prefs.edit().putString(KEY_SNAPSHOT, gson.toJson(normalized)).apply()
    }

    /** Разрешённые документы: нужны, чтобы экран работал без сети и после перезапуска. */
    fun loadDocs(): Map<DocumentType, DocInfo> {
        val raw = prefs.getString(KEY_DOCS, null) ?: return emptyMap()
        val type = object : TypeToken<List<DocInfo>>() {}.type
        val list = runCatching { gson.fromJson<List<DocInfo>>(raw, type) }.getOrNull().orEmpty()
        return list
            .filter { it != null && !it.id.isNullOrBlank() && it.type != null }
            .associateBy { it.type }
    }

    fun saveDocs(docs: Collection<DocInfo>) {
        val unique = docs.filter { it.id.isNotBlank() }.distinctBy { it.type }
        prefs.edit().putString(KEY_DOCS, gson.toJson(unique)).apply()
    }

    fun lastSyncAt(): Long = prefs.getLong(KEY_LAST_SYNC_AT, 0L)

    fun lastSyncLines(): List<String> = runCatching {
        val raw = prefs.getString(KEY_LAST_SYNC_LINES, null) ?: return@runCatching emptyList<String>()
        val type = object : TypeToken<List<String>>() {}.type
        gson.fromJson<List<String>>(raw, type).orEmpty()
    }.getOrDefault(emptyList())

    fun saveLastSync(at: Long, lines: List<String>) {
        prefs.edit()
            .putLong(KEY_LAST_SYNC_AT, at)
            .putString(KEY_LAST_SYNC_LINES, gson.toJson(lines))
            .apply()
    }

    /** Полная очистка: база, журнал, документы, итог синхронизации. */
    fun clear() {
        prefs.edit().remove(KEY_SNAPSHOT).remove(KEY_DOCS)
            .remove(KEY_LAST_SYNC_AT).remove(KEY_LAST_SYNC_LINES).apply()
    }

    /** Очистка базы и журнала: разрешённые документы и итог синхронизации остаются. */
    fun clearBase() {
        prefs.edit().remove(KEY_SNAPSHOT).apply()
    }

    /** Перенос данных из 1.7.0 (файл `offline`, ключ `snapshot` с полями items/pending). */
    private fun migrateLegacy() {
        if (prefs.getBoolean(KEY_MIGRATED, false)) return
        val legacy = legacyPrefs.getString(LEGACY_SNAPSHOT_KEY, null)
        if (legacy.isNullOrBlank()) {
            prefs.edit().putBoolean(KEY_MIGRATED, true).apply()
            return
        }
        val migrated = runCatching { parseLegacy(legacy) }.getOrNull()
        val editor = prefs.edit().putBoolean(KEY_MIGRATED, true)
        if (migrated != null && prefs.getString(KEY_SNAPSHOT, null).isNullOrBlank()) {
            editor.putString(KEY_SNAPSHOT, gson.toJson(migrated))
            legacyPrefs.edit().remove(LEGACY_SNAPSHOT_KEY).apply()
        }
        editor.apply()
    }

    private fun parseLegacy(raw: String): OfflineSnapshot {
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
                createdAt = System.currentTimeMillis(),
            )
        }
        return OfflineSnapshot(
            schema = OfflineSnapshot.SCHEMA,
            savedAt = System.currentTimeMillis(),
            sourceName = root.string("sourceName"),
            targetName = root.string("targetName"),
            items = items,
            entries = entries,
            nextSeq = seq,
        )
    }

    private companion object {
        const val PREFS = "offline_v3"
        const val KEY_SNAPSHOT = "snapshot"
        const val KEY_DOCS = "docs"
        const val KEY_LAST_SYNC_AT = "last_sync_at"
        const val KEY_LAST_SYNC_LINES = "last_sync_lines"
        const val KEY_MIGRATED = "legacy_migrated"

        const val LEGACY_PREFS = "offline"
        const val LEGACY_SNAPSHOT_KEY = "snapshot"

        val SUPPORTED = DocumentType.entries.toSet()
    }
}

// ------------------------------------------------------------------ Gson и защита от null

/**
 * Gson не пользуется конструктором Kotlin: отсутствующие в JSON поля приходят как null,
 * даже если в модели объявлен не-null тип. Поэтому всё, что читаем с диска, прогоняем
 * через явные проверки — иначе приложение падает на первом же старом снапшоте.
 */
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
