package ru.msklad.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Формат локальной базы и смена версий.
 *
 * База переживает обновления приложения: снимок, записанный 1.7.0 или 1.8.0, обязан
 * читаться в 1.8.1 без потерь. Ошибка здесь — это не падение теста, а пустой склад
 * у кладовщика после обновления, поэтому проверяется каждый шаг: новые поля, отсутствующие
 * поля, `null` вместо строки и файл 1.7.0, который переносится один раз.
 */
class OfflineCodecTest {

    private val codec = OfflineCodec(now = { 1000L })

    private fun item(href: String, source: Double = 0.0): OfflineItem = OfflineItem(
        href = href,
        name = "Товар $href",
        code = "000$href",
        barcodes = listOf("20000000000$href"),
        uom = "шт",
        sourceQty = source,
    )

    private fun entry(seq: Long, href: String): JournalEntry = JournalEntry(
        seq = seq,
        code = "000$href",
        name = "Товар $href",
        productHref = href,
        quantity = 1.0,
        docType = DocumentType.MOVE,
        uom = "шт",
        baseline = 10.0,
    )

    // ------------------------------------------------------------ свой формат

    @Test
    fun `снимок переживает запись и чтение`() {
        val snapshot = OfflineSnapshot(
            sourceName = "Склад А",
            targetName = "Склад Б",
            items = listOf(item("P1", 4.0)),
            entries = listOf(entry(1, "P1")),
            nextSeq = 2,
        )

        val loaded = codec.decode(codec.encode(snapshot))

        assertEquals("Склад А", loaded.sourceName)
        assertEquals("Склад Б", loaded.targetName)
        assertEquals(listOf("P1"), loaded.items.map { it.href })
        assertEquals(4.0, loaded.items.single().sourceQty, 1e-9)
        assertEquals(listOf("20000000000P1"), loaded.items.single().allBarcodes)
        assertEquals(listOf(1L), loaded.entries.map { it.seq })
        assertEquals(10.0, loaded.entries.single().baseline!!, 1e-9)
        assertEquals(2L, loaded.nextSeq)
    }

    @Test
    fun `схема и время записи проставляются при сохранении`() {
        val stale = OfflineSnapshot(schema = 1, savedAt = 0L, items = listOf(item("P1")))

        val loaded = codec.decode(codec.encode(stale))

        assertEquals(OfflineSnapshot.SCHEMA, loaded.schema)
        assertEquals(1000L, loaded.savedAt)
    }

    @Test
    fun `мусор вместо снимка даёт пустую базу`() {
        assertEquals(0, codec.decode(null).items.size)
        assertEquals(0, codec.decode("").items.size)
        assertEquals(0, codec.decode("{это не json").items.size)
        assertEquals(0, codec.decode("[]").items.size)
    }

    // ------------------------------------------------------------ прошлые версии

    @Test
    fun `снимок 1_8_0 без новых полей читается`() {
        // Так выглядит база, записанная до 1.8.1: один штрихкод, нет metaType и baseline.
        val raw = """
            {
              "schema": 2,
              "savedAt": 5,
              "sourceName": "Склад А",
              "items": [
                {"href": "P1", "name": "Товар", "barcode": "2000000000001",
                 "sourceQty": 4.0, "targetQty": 1.0}
              ],
              "entries": [
                {"seq": 1, "productHref": "P1", "quantity": 2.0, "docType": "MOVE", "state": "QUEUED"}
              ],
              "nextSeq": 2
            }
        """.trimIndent()

        val loaded = codec.decode(raw)

        assertEquals(OfflineSnapshot.SCHEMA, loaded.schema)
        val loadedItem = loaded.items.single()
        assertEquals(emptyList<String>(), loadedItem.barcodes)
        assertEquals(listOf("2000000000001"), loadedItem.allBarcodes)
        assertEquals("product", loadedItem.metaType)
        assertEquals(1.0, loadedItem.targetQty, 1e-9)
        // Базы в старой записи нет — это «ещё не отправляли», а не «ноль в документе».
        assertNull(loaded.entries.single().baseline)
        assertEquals(0L, loaded.entries.single().sentAt)
    }

    @Test
    fun `null вместо строки в файле не роняет чтение`() {
        val raw = """
            {
              "sourceName": null,
              "targetName": null,
              "items": [{"href": "P1", "name": null, "barcodes": null, "sourceQty": null}],
              "entries": null,
              "nextSeq": null
            }
        """.trimIndent()

        val loaded = codec.decode(raw)

        assertEquals("", loaded.sourceName)
        assertEquals("", loaded.targetName)
        assertEquals("", loaded.items.single().name)
        assertEquals(emptyList<String>(), loaded.items.single().barcodes)
        assertEquals(0.0, loaded.items.single().sourceQty, 1e-9)
        assertTrue(loaded.entries.isEmpty())
        assertEquals(1L, loaded.nextSeq)
    }

    @Test
    fun `строка товара без href отбрасывается`() {
        val raw = """{"items": [{"href": ""}, {"href": "P2", "name": "Товар"}]}"""

        assertEquals(listOf("P2"), codec.decode(raw).items.map { it.href })
    }

    @Test
    fun `пустой элемент списка отбрасывается`() {
        val raw = """{"items": [null, {"href": "P2"}], "entries": [null, {"seq": 3, "productHref": "P2"}]}"""

        val loaded = codec.decode(raw)

        assertEquals(listOf("P2"), loaded.items.map { it.href })
        assertEquals(listOf(3L), loaded.entries.map { it.seq })
    }

    @Test
    fun `строки журнала упорядочиваются и nextSeq догоняет`() {
        // Порядок в файле мог быть нарушен прерванной записью: журнал обязан идти по seq,
        // иначе новая строка получит занятый номер и затрёт чужую.
        val raw = """
            {
              "entries": [
                {"seq": 7, "productHref": "P1", "quantity": 1.0},
                {"seq": 2, "productHref": "P2", "quantity": 1.0}
              ],
              "nextSeq": 1
            }
        """.trimIndent()

        val loaded = codec.decode(raw)

        assertEquals(listOf(2L, 7L), loaded.entries.map { it.seq })
        assertEquals(8L, loaded.nextSeq)
    }

    @Test
    fun `строка без seq отбрасывается`() {
        val raw = """{"entries": [{"productHref": "P1", "quantity": 1.0}, {"seq": 5, "productHref": "P2"}]}"""

        assertEquals(listOf(5L), codec.decode(raw).entries.map { it.seq })
    }

    @Test
    fun `неизвестный тип документа читается как перемещение`() {
        // Типов всего три; чужое значение может прийти только из испорченного файла.
        val raw = """{"entries": [{"seq": 1, "productHref": "P1", "docType": "RETURN", "state": "SENT"}]}"""

        val loaded = codec.decode(raw).entries.single()

        assertEquals(DocumentType.MOVE, loaded.docType)
        assertEquals(LineState.SENT, loaded.state)
    }

    // ------------------------------------------------------------ документы

    @Test
    fun `документы читаются по типам`() {
        val docs = listOf(
            DocInfo(DocumentType.MOVE, "doc-1", "Перемещение 1", StoreRef("s1", "Склад А"), StoreRef("s2", "Склад Б")),
            DocInfo(DocumentType.LOSS, "doc-2", "Списание 2", StoreRef("s1", "Склад А")),
        )

        val loaded = codec.decodeDocs(codec.encodeDocs(docs))

        assertEquals(setOf(DocumentType.MOVE, DocumentType.LOSS), loaded.keys)
        assertEquals("doc-1", loaded.getValue(DocumentType.MOVE).id)
        assertEquals("Склад Б", loaded.getValue(DocumentType.MOVE).target?.name)
        assertNull(loaded.getValue(DocumentType.LOSS).target)
    }

    @Test
    fun `имя время и введённый номер документа переживают пересохранение`() {
        val doc = DocInfo(
            DocumentType.MOVE,
            "doc-1",
            "Перемещение 1",
            StoreRef("s1", "Склад А"),
            moment = "2026-12-17T16:45:00.000+03:00",
            input = "123",
        )

        val loaded = codec.decodeDocs(codec.encodeDocs(listOf(doc))).getValue(DocumentType.MOVE)

        assertEquals("2026-12-17T16:45:00.000+03:00", loaded.moment)
        assertEquals("123", loaded.input)
    }

    @Test
    fun `документы без идентификатора не сохраняются`() {
        val docs = listOf(
            DocInfo(DocumentType.MOVE, "", "Пустой", StoreRef("s1", "Склад А")),
            DocInfo(DocumentType.LOSS, "doc-2", "Списание", StoreRef("s1", "Склад А")),
        )

        assertEquals(setOf(DocumentType.LOSS), codec.decodeDocs(codec.encodeDocs(docs)).keys)
    }

    @Test
    fun `повтор типа документа схлопывается в первый`() {
        val docs = listOf(
            DocInfo(DocumentType.MOVE, "doc-1", "Первый", StoreRef("s1", "Склад А")),
            DocInfo(DocumentType.MOVE, "doc-2", "Второй", StoreRef("s1", "Склад А")),
        )

        assertEquals("doc-1", codec.decodeDocs(codec.encodeDocs(docs)).getValue(DocumentType.MOVE).id)
    }

    @Test
    fun `битый список документов читается как пустой`() {
        assertTrue(codec.decodeDocs("{не json").isEmpty())
        assertTrue(codec.decodeDocs(null).isEmpty())
        assertTrue(codec.decodeDocs("""[{"type": null, "id": "doc-1"}]""").isEmpty())
    }

    // ------------------------------------------------------------ перенос 1.7.0

    private val legacy17 = """
        {
          "sourceName": "Склад А",
          "targetName": "Склад Б",
          "items": [
            {"href": "P1", "name": "Товар", "code": "0001", "barcode": "2000000000001",
             "sourceQty": 4.0, "targetQty": 0.0}
          ],
          "pending": [
            {"type": "MOVE", "productHref": "P1", "quantity": 2.0,
             "code": "0001", "name": "Товар", "uom": "шт"}
          ],
          "journal": [{"type": "MOVE", "productHref": "P1", "quantity": 9.0}]
        }
    """.trimIndent()

    @Test
    fun `из 1_7_0 переносятся товары и очередь, журнал сканов нет`() {
        val migrated = codec.decodeLegacy(legacy17)!!

        assertEquals("Склад А", migrated.sourceName)
        assertEquals(OfflineSnapshot.SCHEMA, migrated.schema)
        assertEquals(listOf("P1"), migrated.items.map { it.href })
        assertEquals(4.0, migrated.items.single().sourceQty, 1e-9)
        // В очереди 2.0, а не 9.0 из журнала: те сканы могли уже уйти на сервер,
        // и повторная отправка задвоила бы количество в накладной.
        assertEquals(1, migrated.entries.size)
        assertEquals(2.0, migrated.entries.single().quantity, 1e-9)
        assertEquals(1L, migrated.entries.single().seq)
        assertEquals(LineState.QUEUED, migrated.entries.single().state)
        assertEquals(2L, migrated.nextSeq)
    }

    @Test
    fun `из 1_7_0 пропускаются неизвестный тип и строка без товара`() {
        val raw = """
            {
              "pending": [
                {"type": "RETURN", "productHref": "P1", "quantity": 1.0},
                {"type": "MOVE", "productHref": "", "quantity": 1.0},
                {"type": "LOSS", "productHref": "P2", "quantity": 3.0}
              ]
            }
        """.trimIndent()

        val migrated = codec.decodeLegacy(raw)!!

        assertEquals(1, migrated.entries.size)
        assertEquals(DocumentType.LOSS, migrated.entries.single().docType)
        assertEquals("P2", migrated.entries.single().productHref)
        assertEquals(1L, migrated.entries.single().seq)
    }

    @Test
    fun `нечитаемый файл 1_7_0 даёт null`() {
        assertNull(codec.decodeLegacy("{это не json"))
        assertNull(codec.decodeLegacy("[]"))
    }

    // ------------------------------------------------------------ когда переносить

    @Test
    fun `на первом запуске перенос выполняется`() {
        val plan = codec.planMigration(alreadyMigrated = false, legacy = legacy17, current = null)

        assertTrue(plan.markMigrated)
        assertTrue(plan.dropLegacy)
        val written = codec.decode(plan.snapshot)
        assertEquals(listOf("P1"), written.items.map { it.href })
        assertEquals(1, written.entries.size)
    }

    @Test
    fun `повторно перенос не выполняется`() {
        val plan = codec.planMigration(alreadyMigrated = true, legacy = legacy17, current = null)

        assertFalse(plan.markMigrated)
        assertFalse(plan.dropLegacy)
        assertNull(plan.snapshot)
    }

    @Test
    fun `новый снимок главнее старого файла`() {
        // Отметки нет, но база уже накоплена: затирать её данными 1.7.0 нельзя.
        val plan = codec.planMigration(alreadyMigrated = false, legacy = legacy17, current = """{"items":[]}""")

        assertTrue(plan.markMigrated)
        assertNull(plan.snapshot)
        assertFalse(plan.dropLegacy)
    }

    @Test
    fun `нечитаемый файл не удаляется`() {
        // Это данные клиента: стереть их из-за ошибки разбора — значит потерять безвозвратно.
        val plan = codec.planMigration(alreadyMigrated = false, legacy = "{битый", current = null)

        assertTrue(plan.markMigrated)
        assertNull(plan.snapshot)
        assertFalse(plan.dropLegacy)
    }

    @Test
    fun `без файла 1_7_0 ставится только отметка`() {
        val plan = codec.planMigration(alreadyMigrated = false, legacy = null, current = null)

        assertTrue(plan.markMigrated)
        assertNull(plan.snapshot)
        assertFalse(plan.dropLegacy)
    }
}
