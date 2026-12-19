package ru.msklad.scanner.refactor

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.msklad.scanner.data.formatQuantity
import ru.msklad.scanner.data.withUom

/**
 * Контракт форматирования количеств (data/Format.kt).
 *
 * Эти строки видит кладовщик в журнале, в выгрузке и в журнале операций,
 * поэтому рефакторинг не имеет права менять ни разделитель, ни округление.
 */
class FormatContractTest {

    @Test
    fun `целое количество печатается без дробной части`() {
        assertEquals("1", formatQuantity(1.0))
        assertEquals("10", formatQuantity(10.0))
    }

    @Test
    fun `дробное количество печатается без хвостовых нулей`() {
        assertEquals("2.5", formatQuantity(2.5))
        assertEquals("0.125", formatQuantity(0.125))
        assertEquals("2.5", formatQuantity(2.500))
    }

    @Test
    fun `третий знак округляется по половине вверх`() {
        assertEquals("0.333", formatQuantity(1.0 / 3.0))
        assertEquals("0.667", formatQuantity(2.0 / 3.0))
    }

    @Test
    fun `ноль печатается как ноль`() {
        assertEquals("0", formatQuantity(0.0))
    }

    @Test
    fun `единица измерения добавляется через обычный пробел`() {
        assertEquals("2 шт", withUom(2.0, "шт"))
        assertEquals("1.5 кг", withUom(1.5, "кг"))
    }

    @Test
    fun `пустая единица измерения не добавляет пробел`() {
        assertEquals("2", withUom(2.0, ""))
        assertEquals("2", withUom(2.0, "   "))
    }
}
