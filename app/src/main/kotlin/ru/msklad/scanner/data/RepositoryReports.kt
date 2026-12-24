package ru.msklad.scanner.data

/** Результат загрузки локальной базы: остатки двух складов перемещения. */
data class BaseLoad(
    val sourceName: String,
    val targetName: String,
    val items: List<OfflineItem>,
    /**
     * Момент, на который взяты остатки (дата перемещения), в понятном виде `17.12.2026 16:45`;
     * null — остатки на текущий момент (у перемещения нет/не распознан момент).
     */
    val moment: String? = null,
    /** Ячейки складов-источника и получателя: id, склад, имя. Пусто — ячеек нет. */
    val slots: List<SlotRef> = emptyList(),
)

/** Итог пакетной отправки одного документа. */
data class PushReport(
    val sent: Int = 0,
    val confirmed: Int = 0,
    val failed: List<FailedLine> = emptyList(),
    val unconfirmed: List<JournalEntry> = emptyList(),
)

/** Строка, которую сервер или проверка доставки отклонили, с причиной. */
data class FailedLine(val entry: JournalEntry, val reason: String)

/**
 * Итог записи пачки: что сервер не принял.
 *
 * [duplicates] — в документе несколько строк товара, и целевое количество меньше того, что уже
 * лежит в остальных; [failures] — отказ сервера по товару с причиной. В обоих случаях строки
 * журнала остаются открытыми, остальные товары пачки записываются дальше.
 */
data class WriteReport(
    val duplicates: Set<String> = emptySet(),
    val failures: Map<String, String> = emptyMap(),
) {
    /** Товары, которые сервер не записал. */
    val rejected: Set<String> get() = duplicates + failures.keys
}
