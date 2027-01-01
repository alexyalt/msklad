package ru.msklad.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.msklad.scanner.testing.MapPrefs

/**
 * Режим «Перемещения» (1.17.0): формат снимка и настроек.
 * Старые снимки без [OfflineSnapshot.moveDocs] и полей строки обязаны читаться как инвентаризация:
 * иначе после обновления приложения склад потеряет журнал.
 */
class WorkModesTest {

    private val codec = OfflineCodec(now = { 1000L })

    private fun doc(key: String, source: String = "S1", target: String = "S2"): MoveDoc = MoveDoc(
        key = key,
        sourceStoreHref = source,
        sourceStoreName = "Склад А",
        targetStoreHref = target,
        targetStoreName = "Склад Б",
        sourceSlotHref = "S1/slots/A1",
        sourceSlotName = "A-1",
        targetSlotHref = "S2/slots/B1",
        targetSlotName = "B-1",
        createdAt = 5L,
    )

    private fun line(seq: Long, href: String, docKey: String, origin: LineOrigin? = LineOrigin.SCAN): JournalEntry =
        JournalEntry(
            seq = seq,
            code = "000$href",
            name = "Товар $href",
            productHref = href,
            quantity = 2.0,
            docType = DocumentType.MOVE,
            uom = "шт",
            moveDocKey = docKey,
            moveTargetSlotHref = "S2/slots/B1",
            moveOrigin = origin,
        )

    // ------------------------------------------------------------ модель

    @Test
    fun `ключ маршрута различает склады и ячейки`() {
        assertEquals(
            MoveDocKey.of("…/entity/store/S1", "…/entity/store/S2", "…/slots/A1", "…/slots/B1"),
            MoveDocKey.of("S1", "S2", "A1", "B1"),
        )
        assertFalse(
            MoveDocKey.of("S1", "S2", "A1", "B1") == MoveDocKey.of("S1", "S2", "A2", "B1"),
        )
    }

    @Test
    fun `строка инвентаризации не принадлежит ни одному документу перемещения`() {
        val entry = JournalEntry(seq = 1, productHref = "P1", quantity = 1.0)

        assertFalse(entry.belongsTo(""))
        assertFalse(entry.belongsTo("S1|S2|-|-"))
        assertEquals(LineOrigin.MANUAL, entry.origin)
        assertEquals("", entry.moveLine.docKey)
    }

    @Test
    fun `строка перемещения принадлежит своему документу`() {
        val entry = line(1, "P1", "S1|S2|A1|B1")

        assertTrue(entry.belongsTo("S1|S2|A1|B1"))
        assertFalse(entry.belongsTo("S1|S2|A2|B1"))
        assertEquals("S2/slots/B1", entry.moveLine.targetSlotHref)
        assertEquals(LineOrigin.SCAN, entry.origin)
    }

    @Test
    fun `маршрут документа печатается со складами и ячейками`() {
        assertEquals("Склад А [A-1] → Склад Б [B-1]", doc("k").route())
        assertEquals("Склад А → Склад Б", MoveDoc(sourceStoreName = "Склад А", targetStoreName = "Склад Б").route())
    }

    @Test
    fun `снимок отдаёт строки и документ по ключу маршрута`() {
        val snapshot = OfflineSnapshot(
            moveDocs = listOf(doc("k1"), doc("k2", source = "S3")),
            entries = listOf(
                line(1, "P1", "k1"),
                line(2, "P2", "k2"),
                JournalEntry(seq = 3, productHref = "P3", quantity = 1.0),
            ),
        )

        assertEquals("Склад А", snapshot.moveDoc("k1")?.sourceStoreName)
        assertNull(snapshot.moveDoc("нет"))
        assertEquals(listOf(1L), snapshot.entriesOf("k1").map { it.seq })
        assertEquals(listOf(2L), snapshot.entriesOf("k2").map { it.seq })
        assertTrue(snapshot.entriesOf("").isEmpty())
    }

    // ------------------------------------------------------------ формат на диске

    @Test
    fun `снимок с перемещениями переживает запись и чтение`() {
        val snapshot = OfflineSnapshot(
            moveDocs = listOf(doc("k1")),
            entries = listOf(line(1, "P1", "k1", LineOrigin.AUTO)),
        )

        val loaded = codec.decode(codec.encode(snapshot))

        assertEquals(listOf("k1"), loaded.moveDocs.map { it.key })
        assertEquals("Склад Б", loaded.moveDocs.single().targetStoreName)
        assertEquals("B-1", loaded.moveDocs.single().targetSlotName)
        val entry = loaded.entries.single()
        assertEquals("k1", entry.moveDocKey)
        assertEquals("S2/slots/B1", entry.moveTargetSlotHref)
        assertEquals(LineOrigin.AUTO, entry.moveOrigin)
    }

    @Test
    fun `старый снимок без перемещений читается как инвентаризация`() {
        val legacy = """
            {"schema":3,"savedAt":1,"sourceName":"Склад А","targetName":"Склад Б",
             "items":[{"href":"P1","name":"Товар","code":"1","sourceQty":5.0,"targetQty":0.0}],
             "entries":[{"seq":1,"code":"1","name":"Товар","productHref":"P1","quantity":2.0,
               "docType":"MOVE","uom":"шт","state":"QUEUED"}],
             "nextSeq":2,"slots":[]}
        """.trimIndent()

        val loaded = codec.decode(legacy)

        assertTrue(loaded.moveDocs.isEmpty())
        assertEquals("", loaded.entries.single().moveDocKey)
        assertEquals("", loaded.entries.single().moveTargetSlotHref)
        assertNull(loaded.entries.single().moveOrigin)
        assertEquals(LineOrigin.MANUAL, loaded.entries.single().origin)
    }

    @Test
    fun `битые документы перемещения отбрасываются, строки остаются`() {
        val broken = """
            {"schema":3,"savedAt":1,"items":[],"nextSeq":2,"slots":[],
             "moveDocs":[{"key":""},{"key":"k1","sourceStoreHref":"S1","targetStoreHref":"S2"}],
             "entries":[{"seq":1,"productHref":"P1","quantity":1.0,"docType":"MOVE","moveDocKey":"k1"}]}
        """.trimIndent()

        val loaded = codec.decode(broken)

        assertEquals(listOf("k1"), loaded.moveDocs.map { it.key })
        assertEquals("k1", loaded.entries.single().moveDocKey)
    }

    // ------------------------------------------------------------ настройки

    @Test
    fun `режим работы по умолчанию — инвентаризация`() {
        val store = SettingsStore(MapPrefs())

        assertEquals(WorkMode.INVENTORY, store.load().workMode)
        assertEquals(WorkMode.INVENTORY, WorkMode.fromKey(null))
        assertEquals(WorkMode.INVENTORY, WorkMode.fromKey("неизвестно"))
        assertEquals(WorkMode.RELOCATION, WorkMode.fromKey("relocation"))
    }

    @Test
    fun `режим работы сохраняется под ключом work_mode`() {
        val prefs = MapPrefs()
        val store = SettingsStore(prefs)
        val original = Settings(workMode = WorkMode.RELOCATION)

        store.save(original)

        assertEquals("relocation", prefs.getString("work_mode"))
        assertEquals(WorkMode.RELOCATION, store.load().workMode)
        assertEquals(original, store.load())
    }
}
