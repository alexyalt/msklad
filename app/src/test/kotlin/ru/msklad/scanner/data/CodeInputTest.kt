package ru.msklad.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Разбор того, что пришло со сканера: мусор из буфера не должен уходить в поиск товара. */
class CodeInputTest {

    @Test
    fun `пробелы вокруг кода убираются`() {
        assertEquals("4600000000001", CodeInput.clean(" 4600000000001 "))
    }

    @Test
    fun `неразрывный пробел и BOM убираются`() {
        assertEquals("123", CodeInput.clean("\u00A0123\uFEFF"))
    }

    @Test
    fun `кавычки убираются`() {
        assertEquals("123", CodeInput.clean("\"12'3\""))
    }

    @Test
    fun `перевод строки от сканера в режиме клавиатуры убирается`() {
        assertEquals("123", CodeInput.clean("123\r\n"))
    }

    @Test
    fun `слишком длинный код обрезается до предела`() {
        assertEquals(CodeInput.MAX_LENGTH, CodeInput.clean("1".repeat(500)).length)
    }

    @Test
    fun `внутренний штрихкод начинается с двойки`() {
        assertTrue(CodeInput.isInternal("2000000000001"))
    }

    @Test
    fun `внешний штрихкод не считается внутренним`() {
        assertFalse(CodeInput.isInternal("4600000000001"))
    }

    @Test
    fun `пустой код сканер не пропускает`() {
        assertFalse(CodeInput.allowedForScanner("   ", internalOnly = false))
    }

    @Test
    fun `режим только внутренних пропускает двойку`() {
        assertTrue(CodeInput.allowedForScanner("2000000000001", internalOnly = true))
    }

    @Test
    fun `режим только внутренних игнорирует внешний штрихкод`() {
        assertFalse(CodeInput.allowedForScanner("4600000000001", internalOnly = true))
    }

    @Test
    fun `ручной ввод настройка не ограничивает`() {
        assertTrue(CodeInput.allowedForScanner("4600000000001", internalOnly = false))
    }

    @Test
    fun `пустое поле количества означает одну единицу`() {
        assertEquals(1.0, CodeInput.parseQuantity("")!!, 1e-9)
    }

    @Test
    fun `запятая как разделитель дробной части`() {
        assertEquals(2.5, CodeInput.parseQuantity("2,5")!!, 1e-9)
    }

    @Test
    fun `точка как разделитель дробной части`() {
        assertEquals(2.5, CodeInput.parseQuantity("2.5")!!, 1e-9)
    }

    @Test
    fun `ноль нельзя добавить в документ`() {
        assertNull(CodeInput.parseQuantity("0"))
    }

    @Test
    fun `отрицательное количество нельзя добавить в документ`() {
        assertNull(CodeInput.parseQuantity("-3"))
    }

    @Test
    fun `текст вместо числа не превращается в количество`() {
        assertNull(CodeInput.parseQuantity("две"))
    }

    @Test
    fun `бесконечность не превращается в количество`() {
        assertNull(CodeInput.parseQuantity("1e999"))
    }

    @Test
    fun `пробелы внутри поля количества не мешают`() {
        assertEquals(3.0, CodeInput.parseQuantity(" 3 ")!!, 1e-9)
    }
}
