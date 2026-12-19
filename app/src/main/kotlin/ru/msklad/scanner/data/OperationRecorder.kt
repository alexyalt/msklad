package ru.msklad.scanner.data

/**
 * Запись операции в файловый журнал за 3 суток: время, тип П/О/С, склады, код и количество.
 * Для перемещения склады берутся из маршрута снимка, для прихода/списания — склад-источник
 * (так же, как приложение считает офлайн-остатки). Вынесено из MainViewModel (1.13.0);
 * формат записи не менялся.
 */
class OperationRecorder(
    private val opLog: OperationLog,
    private val snapshot: () -> OfflineSnapshot,
) {

    fun append(entry: JournalEntry, event: OperationEvent, quantity: Double = entry.quantity) {
        val current = snapshot()
        val from = when (entry.docType) {
            DocumentType.MOVE, DocumentType.LOSS -> current.sourceName
            DocumentType.SUPPLY -> ""
        }
        val to = when (entry.docType) {
            DocumentType.MOVE -> current.targetName
            DocumentType.SUPPLY -> current.sourceName
            DocumentType.LOSS -> ""
        }
        opLog.append(
            OperationRecord(
                at = System.currentTimeMillis(),
                type = entry.docType,
                from = from,
                to = to,
                code = entry.code,
                quantity = quantity,
                event = event,
            )
        )
    }
}
