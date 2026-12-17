package ru.msklad.scanner.refactor

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.JournalEntry
import ru.msklad.scanner.data.OfflineExport

/**
 * Контракт текстовой выгрузки журнала (data/OfflineExport.kt).
 *
 * Формат `X;код;кол-во;;` описан в ARCHITECTURE.md; его читают внешние
 * инструменты, поэтому при переносе кода он должен остаться байт-в-байт.
 */
class OfflineExportContractTest {

    private fun entry(
        code: String = "00123",
        name: String = "Товар",
        quantity: Double = 2.0,
        type: DocumentType = DocumentType.MOVE,
    ) = JournalEntry(
        seq = 1L,
        code = code,
        name = name,
        productHref = "https://api.moysklad.ru/api/remap/1.2/entity/product/p1",
        quantity = quantity,
        docType = type,
    )

    @Test
    fun `строка выгрузки это буква документа, код, количество и два пустых поля`() {
        assertEquals("П;00123;2;;", OfflineExport.text(listOf(entry())))
    }

    @Test
    fun `пустой код заменяется названием товара`() {
        assertEquals("П;Товар;2;;", OfflineExport.text(listOf(entry(code = "", name = "Товар"))))
    }

    @Test
    fun `буква зависит от типа документа`() {
        val text = OfflineExport.text(
            listOf(
                entry(code = "1", type = DocumentType.MOVE),
                entry(code = "1", type = DocumentType.SUPPLY),
                entry(code = "1", type = DocumentType.LOSS),
            )
        )

        assertEquals(listOf("П;1;2;;", "О;1;2;;", "С;1;2;;"), text.lines())
    }

    @Test
    fun `несколько строк разделены переводом строки, дробное количество без хвостовых нулей`() {
        val text = OfflineExport.text(
            listOf(
                entry(code = "a", quantity = 1.5),
                entry(code = "b", quantity = 3.0),
            )
        )

        assertEquals("П;a;1.5;;\nП;b;3;;", text)
    }

    @Test
    fun `пустой журнал даёт пустую строку`() {
        assertEquals("", OfflineExport.text(emptyList()))
    }
}
