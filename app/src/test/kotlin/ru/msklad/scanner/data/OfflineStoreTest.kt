package ru.msklad.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.msklad.scanner.testing.MapPrefs

/**
 * Хранилище локальной базы целиком: снимок, документы, итог синхронизации, очистка
 * и перенос данных 1.7.0.
 *
 * Проверяется на [MapPrefs] вместо `SharedPreferences`: логика та же, но тест идёт на
 * обычной JVM. Здесь ловятся две дорогие ошибки — потеря базы после обновления и повторный
 * перенос старых данных поверх новых.
 */
class OfflineStoreTest {

    private val prefs = MapPrefs()
    private val legacyPrefs = MapPrefs()
    private val store = OfflineStore(prefs, legacyPrefs, OfflineCodec(now = { 1000L }))

    private val legacy17 = """
        {
          "sourceName": "Склад А",
          "targetName": "Склад Б",
          "items": [
            {"href": "P1", "name": "Товар", "code": "0001", "barcode": "2000000000001", "sourceQty": 4.0}
          ],
          "pending": [
            {"type": "MOVE", "productHref": "P1", "quantity": 2.0, "code": "0001", "name": "Товар", "uom": "шт"}
          ]
        }
    """.trimIndent()

    private fun item(href: String, source: Double = 0.0): OfflineItem =
        OfflineItem(href = href, name = "Товар $href", code = "000$href", sourceQty = source)

    private fun entry(seq: Long, href: String, baseline: Double? = null): JournalEntry =
        JournalEntry(seq = seq, productHref = href, name = "Товар $href", quantity = 1.0, baseline = baseline)

    private fun doc(type: DocumentType, id: String): DocInfo = DocInfo(
        type = type,
        id = id,
        name = "Документ $id",
        store = StoreRef("https://api.moysklad.ru/store/1", "Склад А"),
        target = if (type.hasTarget) StoreRef("https://api.moysklad.ru/store/2", "Склад Б") else null,
    )

    // ------------------------------------------------------------ снимок

    @Test
    fun `сохранённый снимок читается обратно`() {
        store.save(
            OfflineSnapshot(
                sourceName = "Склад А",
                items = listOf(item("P1", 4.0)),
                entries = listOf(entry(1, "P1")),
                nextSeq = 2,
            )
        )

        val loaded = store.load()

        assertEquals("Склад А", loaded.sourceName)
        assertEquals(listOf("P1"), loaded.items.map { it.href })
        assertEquals(listOf(1L), loaded.entries.map { it.seq })
        assertEquals(2L, loaded.nextSeq)
        assertEquals(1000L, loaded.savedAt)
    }

    @Test
    fun `снимок переживает пересоздание хранилища`() {
        // Так выглядит перезапуск приложения: тот же файл, новые объекты.
        store.save(
            OfflineSnapshot(
                items = listOf(item("P1", 4.0)),
                entries = listOf(entry(1, "P1", baseline = 10.0)),
            )
        )

        val reopened = OfflineStore(prefs, legacyPrefs, OfflineCodec(now = { 2000L }))
        val loaded = reopened.load()

        assertEquals(listOf("P1"), loaded.items.map { it.href })
        assertEquals(4.0, loaded.items.single().sourceQty, 1e-9)
        assertEquals(1, loaded.entries.size)
        // База — точка отсчёта для целевого количества. Потерять её при перезапуске значит
        // пересчитать количество от серверного и испортить накладную.
        assertEquals(10.0, loaded.entries.single().baseline!!, 1e-9)
    }

    @Test
    fun `пустое хранилище отдаёт пустую базу`() {
        assertTrue(store.load().items.isEmpty())
        assertTrue(store.load().entries.isEmpty())
        assertTrue(store.loadDocs().isEmpty())
        assertEquals(0L, store.lastSyncAt())
        assertTrue(store.lastSyncLines().isEmpty())
    }

    // ------------------------------------------------------------ документы и итог

    @Test
    fun `документы читаются обратно по типам`() {
        store.saveDocs(listOf(doc(DocumentType.MOVE, "doc-1"), doc(DocumentType.LOSS, "doc-2")))

        val docs = store.loadDocs()

        assertEquals(setOf(DocumentType.MOVE, DocumentType.LOSS), docs.keys)
        assertEquals("doc-1", docs.getValue(DocumentType.MOVE).id)
        assertEquals("Склад Б", docs.getValue(DocumentType.MOVE).target?.name)
    }

    @Test
    fun `итог синхронизации читается обратно`() {
        store.saveLastSync(42L, listOf("Отправлено 3 строки", "Ошибок нет"))

        assertEquals(42L, store.lastSyncAt())
        assertEquals(listOf("Отправлено 3 строки", "Ошибок нет"), store.lastSyncLines())
    }

    @Test
    fun `полная очистка стирает базу, документы и итог`() {
        store.save(OfflineSnapshot(items = listOf(item("P1", 4.0))))
        store.saveDocs(listOf(doc(DocumentType.MOVE, "doc-1")))
        store.saveLastSync(42L, listOf("Отправлено"))

        store.clear()

        assertTrue(store.load().items.isEmpty())
        assertTrue(store.loadDocs().isEmpty())
        assertEquals(0L, store.lastSyncAt())
        assertTrue(store.lastSyncLines().isEmpty())
    }

    @Test
    fun `очистка базы оставляет документы и итог`() {
        store.save(OfflineSnapshot(items = listOf(item("P1", 4.0))))
        store.saveDocs(listOf(doc(DocumentType.MOVE, "doc-1")))
        store.saveLastSync(42L, listOf("Отправлено"))

        store.clearBase()

        assertTrue(store.load().items.isEmpty())
        assertEquals(setOf(DocumentType.MOVE), store.loadDocs().keys)
        assertEquals(42L, store.lastSyncAt())
    }

    // ------------------------------------------------------------ перенос 1.7.0

    @Test
    fun `первый запуск переносит данные 1_7_0 и убирает старый файл`() {
        legacyPrefs.putRaw("snapshot", legacy17)

        val loaded = store.load()

        assertEquals(listOf("P1"), loaded.items.map { it.href })
        assertEquals(4.0, loaded.items.single().sourceQty, 1e-9)
        assertEquals(1, loaded.entries.size)
        assertEquals(2.0, loaded.entries.single().quantity, 1e-9)
        assertFalse(legacyPrefs.has("snapshot"))
    }

    @Test
    fun `перенос выполняется только один раз`() {
        legacyPrefs.putRaw("snapshot", legacy17)
        store.load()
        store.save(OfflineSnapshot(items = listOf(item("NEW", 1.0))))

        // Приложение откатили на 1.7.0 и обратно: старый файл снова на месте.
        legacyPrefs.putRaw("snapshot", legacy17.replace("\"P1\"", "\"OLD\""))

        assertEquals(listOf("NEW"), store.load().items.map { it.href })
    }

    @Test
    fun `новый снимок не затирается переносом`() {
        store.save(OfflineSnapshot(items = listOf(item("NEW", 1.0))))
        legacyPrefs.putRaw("snapshot", legacy17)

        assertEquals(listOf("NEW"), store.load().items.map { it.href })
    }

    @Test
    fun `битый файл 1_7_0 не мешает запуску`() {
        legacyPrefs.putRaw("snapshot", "{битый")

        assertTrue(store.load().items.isEmpty())
        // Испорченный файл не удаляем: это данные клиента, их может починить поддержка.
        assertTrue(legacyPrefs.has("snapshot"))
    }

    // ------------------------------------------------------------ отказ сервера

    @Test
    fun `отказ сервера переживает перезапуск приложения`() {
        // Красная строка журнала — это LineState.ERROR с причиной отказа. Причина нужна после
        // перезапуска: иначе кладовщик видит жирную строку без объяснения, почему она не ушла.
        store.save(
            OfflineSnapshot(
                items = listOf(item("P1", 4.0)),
                entries = listOf(
                    entry(1, "P1").copy(
                        state = LineState.ERROR,
                        error = "Остаток товара не может быть отрицательным",
                        createdAt = 500L,
                    ),
                ),
            )
        )

        val reopened = OfflineStore(prefs, legacyPrefs, OfflineCodec(now = { 2000L }))
        val line = reopened.load().entries.single()

        assertEquals(LineState.ERROR, line.state)
        assertEquals("Остаток товара не может быть отрицательным", line.error)
        assertEquals(500L, line.createdAt)
        assertEquals(listOf(1L), reopened.load().errorEntries.map { it.seq })
    }

    @Test
    fun `состояние отправленных строк не путается с отказом`() {
        store.save(
            OfflineSnapshot(
                entries = listOf(
                    entry(1, "P1").copy(state = LineState.SENT, sentAt = 700L),
                    entry(2, "P2").copy(state = LineState.QUEUED),
                ),
            )
        )

        val loaded = store.load().entries.associateBy { it.seq }

        assertEquals(LineState.SENT, loaded.getValue(1L).state)
        assertEquals(700L, loaded.getValue(1L).sentAt)
        assertEquals(LineState.QUEUED, loaded.getValue(2L).state)
        assertTrue(loaded.values.none { it.state == LineState.ERROR })
    }
}
