package ru.msklad.scanner.refactor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.journalLetter

/**
 * Контракт типов документов (data/Documents.kt).
 *
 * [DocumentType.apiName] уходит прямо в URL МойСклада (`entity/enter`, а не `supply`),
 * а буква журнала (`П`/`О`/`С`) попадает в журнал, выгрузку и журнал операций.
 */
class DocumentTypeContractTest {

    @Test
    fun `имя документа в API - enter для прихода и loss для списания`() {
        assertEquals("move", DocumentType.MOVE.apiName)
        assertEquals("enter", DocumentType.SUPPLY.apiName)
        assertEquals("loss", DocumentType.LOSS.apiName)
    }

    @Test
    fun `целевой склад есть только у перемещения`() {
        assertTrue(DocumentType.MOVE.hasTarget)
        assertFalse(DocumentType.SUPPLY.hasTarget)
        assertFalse(DocumentType.LOSS.hasTarget)
    }

    @Test
    fun `буква журнала - П, О, С`() {
        assertEquals("П", DocumentType.MOVE.journalLetter)
        assertEquals("О", DocumentType.SUPPLY.journalLetter)
        assertEquals("С", DocumentType.LOSS.journalLetter)
    }

    @Test
    fun `типов документов ровно три`() {
        assertEquals(3, DocumentType.values().size)
    }
}
