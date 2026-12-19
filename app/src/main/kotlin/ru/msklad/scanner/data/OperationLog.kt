package ru.msklad.scanner.data

import java.io.File
import ru.msklad.scanner.AppText
import ru.msklad.scanner.R
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Событие журнала операций: что случилось со строкой сканирования. */
enum class OperationEvent(val code: String, val titleRes: Int) {
    SCAN("+", R.string.op_event_scan),
    ADJUST("~", R.string.op_event_adjust),
    REMOVE("-", R.string.op_event_remove),
    SENT(">", R.string.op_event_sent),
    FAIL("!", R.string.op_event_fail),
    ;

    /** Подпись события для выгрузки — из strings.xml (единый файл подписей). */
    val title: String get() = AppText.get(titleRes)
}

/**
 * Строка журнала операций. Хранит только то, что нужно для разбора сбоя и восстановления:
 * время, тип документа (П/О/С), склады, код товара, количество и событие. Ни названий товаров,
 * ни href, ни JSON — иначе лог за три дня раздувается до десятков мегабайт.
 */
data class OperationRecord(
    val at: Long,
    val type: DocumentType,
    val from: String,
    val to: String,
    val code: String,
    val quantity: Double,
    val event: OperationEvent,
) {
    /** Компактная строка файла: поля через `;`, время — epoch millis. */
    fun encode(): String = listOf(
        at.toString(),
        type.journalLetter,
        cleanField(from),
        cleanField(to),
        cleanField(code),
        formatQuantity(quantity),
        event.code,
    ).joinToString(SEP)

    companion object {
        const val SEP = ";"

        fun decode(line: String): OperationRecord? {
            val parts = line.split(SEP)
            if (parts.size != FIELD_COUNT) return null
            val at = parts[0].toLongOrNull() ?: return null
            val type = DocumentType.values().firstOrNull { it.journalLetter == parts[1] } ?: return null
            val quantity = parts[5].replace(',', '.').toDoubleOrNull() ?: return null
            val event = OperationEvent.values().firstOrNull { it.code == parts[6] } ?: return null
            return OperationRecord(at, type, parts[2], parts[3], parts[4], quantity, event)
        }

        private const val FIELD_COUNT = 7

        private fun cleanField(raw: String): String =
            raw.replace(';', ',').replace('\n', ' ').replace('\r', ' ').trim()
    }
}

/**
 * Файловый журнал операций с глубиной хранения 3 суток.
 *
 * Пишется в `filesDir/operations.log` (не в SharedPreferences: строк много, а файл можно отдать
 * пользователю как есть). Старые записи удаляются при добавлении новых и при выгрузке, поэтому
 * размер ограничен и глубиной, и числом строк ([MAX_RECORDS]).
 *
 * Каждое добавление — дозапись в конец без перечитывания файла; полная перезапись с чисткой
 * выполняется только при первом добавлении за запуск и раз в [PRUNE_EVERY] записей, чтобы скан
 * не тормозил на телефоне.
 */
class OperationLog(
    private val file: File,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private var sincePrune = 0
    private var initialized = false
    private var lastPruneAt = 0L

    fun append(record: OperationRecord) = appendAll(listOf(record))

    fun appendAll(records: List<OperationRecord>) {
        if (records.isEmpty()) return
        synchronized(LOCK) {
            file.parentFile?.mkdirs()
            val text = records.joinToString(separator = "") { it.encode() + "\n" }
            if (file.exists()) file.appendText(text) else file.writeText(text)
            sincePrune += records.size
            val at = now()
            if (!initialized || sincePrune >= PRUNE_EVERY || at - lastPruneAt >= PRUNE_INTERVAL_MS) {
                initialized = true
                sincePrune = 0
                lastPruneAt = at
                rewrite(pruned(at))
            }
        }
    }

    /** Записи не старше глубины хранения, от старых к новым. */
    fun records(): List<OperationRecord> = synchronized(LOCK) { pruned(now()) }

    /** Текст для сохранения пользователем: человекочитаемое время и названия событий. */
    fun exportText(): String {
        val format = SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault())
        val text = buildString {
            append(AppText.get(R.string.operation_log_export_header))
            append(AppText.get(R.string.operation_log_export_columns))
            for (record in records()) {
                append(format.format(Date(record.at))).append(';')
                append(record.type.journalLetter).append(';')
                append(record.from).append(';')
                append(record.to).append(';')
                append(record.code).append(';')
                append(formatQuantity(record.quantity)).append(';')
                append(record.event.title).append('\n')
            }
        }
        return text
    }

    private fun pruned(at: Long): List<OperationRecord> {
        val cutoff = at - DEPTH_MS
        return readLocked()
            .filter { it.at >= cutoff }
            .takeLast(MAX_RECORDS)
    }

    private fun readLocked(): List<OperationRecord> {
        if (!file.exists()) return emptyList()
        return runCatching {
            file.readLines(Charsets.UTF_8).mapNotNull { OperationRecord.decode(it) }
        }.getOrDefault(emptyList())
            .sortedBy { it.at }
    }

    private fun rewrite(records: List<OperationRecord>) {
        val text = records.joinToString(separator = "") { it.encode() + "\n" }
        file.writeText(text, Charsets.UTF_8)
    }

    companion object {
        const val FILE_NAME = "operations.log"
        const val DEPTH_MS = 3L * 24 * 60 * 60 * 1000
        const val MAX_RECORDS = 20_000
        private const val PRUNE_EVERY = 200
        private const val PRUNE_INTERVAL_MS = 10L * 60 * 1000
        private val LOCK = Any()
    }
}
