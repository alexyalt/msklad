package ru.msklad.scanner.data

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.msklad.scanner.testing.TestStrings

/** Журнал операций: компактный формат, глубина 3 суток и читаемая выгрузка. */
class OperationLogTest {

    private val file: File = Files.createTempFile("operations", ".log").toFile().apply { deleteOnExit() }
    private var now = 1_000_000_000_000L
    private val log = OperationLog(file) { now }

    private fun record(
        at: Long = now,
        code: String = "2000000000001",
        quantity: Double = 1.0,
        event: OperationEvent = OperationEvent.SCAN,
        type: DocumentType = DocumentType.MOVE,
        from: String = "Склад А",
        to: String = "Склад Б",
    ) = OperationRecord(at, type, from, to, code, quantity, event)

    @Before
    fun setUp() {
        TestStrings.install()
    }

    @Test
    fun `строка кодируется и читается обратно со всеми полями`() {
        val record = record(code = "00123", quantity = 2.5, type = DocumentType.LOSS, from = "Склад А", to = "")

        val decoded = OperationRecord.decode(record.encode())

        assertEquals(now, decoded!!.at)
        assertEquals(DocumentType.LOSS, decoded.type)
        assertEquals("Склад А", decoded.from)
        assertEquals("", decoded.to)
        assertEquals("00123", decoded.code)
        assertEquals(2.5, decoded.quantity, 1e-9)
        assertEquals(OperationEvent.SCAN, decoded.event)
    }

    @Test
    fun `точка с запятой и перевод строки в поле не ломают формат`() {
        val record = record(from = "Склад; А\nвторой", code = "001;23")

        val decoded = OperationRecord.decode(record.encode())!!

        assertEquals("Склад, А второй", decoded.from)
        assertEquals("001,23", decoded.code)
    }

    @Test
    fun `записи старше трёх суток исчезают при добавлении новых`() {
        val old = now
        log.append(record(at = old, code = "СТАРЫЙ"))
        assertTrue(log.records().any { it.code == "СТАРЫЙ" })

        now = old + OperationLog.DEPTH_MS + 1_000L
        log.append(record(at = now, code = "НОВЫЙ"))

        val records = log.records()
        assertEquals(listOf("НОВЫЙ"), records.map { it.code })
        assertFalse(log.exportText().contains("СТАРЫЙ"))
        // Чистка должна быть и на диске, а не только при чтении.
        assertFalse(file.readText().contains("СТАРЫЙ"))
    }

    @Test
    fun `запись ровно на границе трёх суток ещё хранится`() {
        val at = now
        log.append(record(at = at, code = "ГРАНИЦА"))

        now = at + OperationLog.DEPTH_MS
        log.append(record(at = now, code = "НОВЫЙ"))

        assertTrue(log.records().any { it.code == "ГРАНИЦА" })
    }

    @Test
    fun `объём файла ограничен числом записей`() {
        val records = (1..(OperationLog.MAX_RECORDS + 5)).map {
            record(at = now, code = "K$it")
        }
        log.appendAll(records)

        val kept = log.records()
        assertEquals(OperationLog.MAX_RECORDS, kept.size)
        assertEquals("K6", kept.first().code)
    }

    @Test
    fun `выгрузка содержит время, тип, склады, код, количество и событие`() {
        log.append(record(type = DocumentType.SUPPLY, from = "", to = "Склад А", code = "0042", quantity = 3.0))

        val text = log.exportText()

        assertTrue(text.contains("# Время;Тип;Склад откуда;Склад куда;Код товара;Количество;Событие"))
        assertTrue(text.contains(";О;;Склад А;0042;3;скан"))
    }

    @Test
    fun `события изменения и удаления хранят знак количества`() {
        log.append(record(quantity = -2.0, event = OperationEvent.REMOVE))

        assertEquals(-2.0, log.records().single().quantity, 1e-9)
        assertEquals(OperationEvent.REMOVE, log.records().single().event)
    }

    @Test
    fun `битые строки файла игнорируются`() {
        file.writeText("мусор\n\n${record(code = "GOOD").encode()}\n")

        assertEquals(listOf("GOOD"), log.records().map { it.code })
    }
}
