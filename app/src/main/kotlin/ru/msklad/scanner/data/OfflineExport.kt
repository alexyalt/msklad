package ru.msklad.scanner.data

/**
 * Текстовая выгрузка журнала для ручного переноса во внешний инструмент.
 *
 * Формат строки: `X;код;кол-во;;` — `;` разделитель полей, `;;` в конце строки.
 * X — буква документа: П (перемещение), О (оприходование), С (списание).
 */
object OfflineExport {

    fun text(entries: List<JournalEntry>): String = entries.joinToString("\n") { entry ->
        listOf(
            entry.docType.journalLetter,
            entry.code.ifBlank { entry.name },
            formatQuantity(entry.quantity),
            "",
            "",
        ).joinToString(";")
    }
}
