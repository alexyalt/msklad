package ru.msklad.scanner.data

/**
 * Хранилище локальной базы: снимок остатков, журнал операций, разрешённые документы
 * и итог последней синхронизации.
 *
 * Всё лежит в одном файле настроек: база и журнал меняются вместе, и держать их в разных
 * файлах — гарантированный рассинхрон при сбое между записями.
 *
 * Формат, перенос данных 1.7.0 и защита от мусора — в [OfflineCodec]. Здесь только обвязка
 * над [Prefs], поэтому хранилище проверяется тестами без Android и без устройства.
 */
class OfflineStore(
    private val prefs: Prefs,
    private val legacyPrefs: Prefs,
    private val codec: OfflineCodec = OfflineCodec(),
) {

    fun load(): OfflineSnapshot {
        migrateLegacy()
        return codec.decode(prefs.getString(KEY_SNAPSHOT))
    }

    fun save(snapshot: OfflineSnapshot) {
        prefs.putString(KEY_SNAPSHOT, codec.encode(snapshot))
    }

    /** Разрешённые документы: нужны, чтобы экран работал без сети и после перезапуска. */
    fun loadDocs(): Map<DocumentType, DocInfo> = codec.decodeDocs(prefs.getString(KEY_DOCS))

    fun saveDocs(docs: Collection<DocInfo>) {
        prefs.putString(KEY_DOCS, codec.encodeDocs(docs))
    }

    fun lastSyncAt(): Long = prefs.getLong(KEY_LAST_SYNC_AT, 0L)

    fun lastSyncLines(): List<String> = codec.decodeLines(prefs.getString(KEY_LAST_SYNC_LINES))

    fun saveLastSync(at: Long, lines: List<String>) {
        prefs.putLong(KEY_LAST_SYNC_AT, at)
        prefs.putString(KEY_LAST_SYNC_LINES, codec.encodeLines(lines))
    }

    /** Полная очистка: база, журнал, документы, итог синхронизации. */
    fun clear() {
        prefs.remove(KEY_SNAPSHOT, KEY_DOCS, KEY_LAST_SYNC_AT, KEY_LAST_SYNC_LINES)
    }

    /** Очистка базы и журнала: разрешённые документы и итог синхронизации остаются. */
    fun clearBase() {
        prefs.remove(KEY_SNAPSHOT)
    }

    /**
     * Перенос данных 1.7.0. Отметка ставится на первом запуске и дальше закрывает перенос:
     * иначе старое перезаписывало бы уже накопленное при каждом старте.
     */
    private fun migrateLegacy() {
        val plan = codec.planMigration(
            alreadyMigrated = prefs.getBoolean(KEY_MIGRATED, false),
            legacy = legacyPrefs.getString(LEGACY_SNAPSHOT_KEY),
            current = prefs.getString(KEY_SNAPSHOT),
        )
        if (plan.markMigrated) prefs.putBoolean(KEY_MIGRATED, true)
        plan.snapshot?.let { prefs.putString(KEY_SNAPSHOT, it) }
        if (plan.dropLegacy) legacyPrefs.remove(LEGACY_SNAPSHOT_KEY)
    }

    companion object {
        /** Файл настроек приложения. */
        const val PREFS = "offline_v3"

        /** Файл данных 1.7.0 — читается только переносом. */
        const val LEGACY_PREFS = "offline"

        private const val KEY_SNAPSHOT = "snapshot"
        private const val KEY_DOCS = "docs"
        private const val KEY_LAST_SYNC_AT = "last_sync_at"
        private const val KEY_LAST_SYNC_LINES = "last_sync_lines"
        private const val KEY_MIGRATED = "legacy_migrated"
        private const val LEGACY_SNAPSHOT_KEY = "snapshot"
    }
}
