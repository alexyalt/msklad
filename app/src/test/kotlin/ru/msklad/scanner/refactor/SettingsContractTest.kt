package ru.msklad.scanner.refactor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.Settings

/**
 * Контракт [Settings]: значения по умолчанию, признаки и номера документов.
 *
 * Рефакторинг планирует перевести `SettingsStore` на [ru.msklad.scanner.data.Prefs],
 * поэтому само поведение [Settings] закрепляется до переноса.
 */
class SettingsContractTest {

    @Test
    fun `значения по умолчанию`() {
        val s = Settings()

        assertEquals("", s.login)
        assertEquals("", s.password)
        assertEquals("", s.moveInput)
        assertEquals("", s.supplyInput)
        assertEquals("", s.lossInput)
        assertEquals("", s.printServer)
        assertFalse(s.internalBarcodesOnly)
        assertFalse(s.stockSearchEnabled)
        assertEquals(Settings.DEFAULT_BATCH, s.batchSize)
    }

    @Test
    fun `границы размера пачки`() {
        assertEquals(50, Settings.DEFAULT_BATCH)
        assertEquals(1, Settings.MIN_BATCH)
        assertEquals(500, Settings.MAX_BATCH)
    }

    @Test
    fun `учётные данные есть только когда заполнены логин и пароль`() {
        assertFalse(Settings().hasCredentials)
        assertFalse(Settings(login = "user").hasCredentials)
        assertFalse(Settings(password = "secret").hasCredentials)
        assertFalse(Settings(login = "user", password = "   ").hasCredentials)
        assertTrue(Settings(login = "user", password = "secret").hasCredentials)
    }

    @Test
    fun `номер документа берётся по типу`() {
        val s = Settings(moveInput = "П-1", supplyInput = "О-2", lossInput = "С-3")

        assertEquals("П-1", s.documentNumber(DocumentType.MOVE))
        assertEquals("О-2", s.documentNumber(DocumentType.SUPPLY))
        assertEquals("С-3", s.documentNumber(DocumentType.LOSS))
    }

    @Test
    fun `номера документов независимы друг от друга`() {
        val s = Settings(moveInput = "П-1")

        assertEquals("П-1", s.documentNumber(DocumentType.MOVE))
        assertEquals("", s.documentNumber(DocumentType.SUPPLY))
        assertEquals("", s.documentNumber(DocumentType.LOSS))
    }
}
