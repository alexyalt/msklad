package ru.msklad.scanner.refactor

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.msklad.scanner.data.normalizeCode

/**
 * Контракт нормализации кода товара (data/OfflineModels.kt): по нормализованному
 * коду ищут и офлайн-база, и справочник складов, поэтому неразрывные/нулевые
 * пробелы и регистр обязаны убираться одинаково.
 */
class NormalizeCodeContractTest {

    @Test
    fun `регистр приводится к нижнему`() {
        assertEquals("abc123", normalizeCode("ABC123"))
    }

    @Test
    fun `обычные и неразрывные пробелы удаляются`() {
        assertEquals("2000001", normalizeCode(" 2000\u00A0001 "))
        assertEquals("2000000000001", normalizeCode("2000 0000 00001"))
    }

    @Test
    fun `нулевой пробел удаляется`() {
        assertEquals("123", normalizeCode("1\u200B23"))
    }

    @Test
    fun `пустая строка остаётся пустой`() {
        assertEquals("", normalizeCode("   "))
    }
}
