package ru.msklad.scanner.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import ru.msklad.scanner.api.abortsBatch

/**
 * Движок синхронизации: пакетная запись журнала в документы и проверка доставки.
 *
 * Порядок работы для каждого типа документа:
 * 1. взять открытые строки журнала (в очереди, отправленные ранее и с ошибкой);
 * 2. сложить количества по товарам — один товар из десяти сканов даёт одну позицию;
 * 3. прочитать позиции документа один раз (это и база для проверки доставки);
 * 4. записать пачки товаров, по одному PUT на пачку;
 * 5. перечитать документ и сверить: что реально доехало — подтверждаем, остальное
 *    оставляем в журнале с причиной.
 *
 * Ошибка одной пачки не мешает остальным; обрывают выгрузку только потеря связи,
 * отказ авторизации и перегрузка сервера — тогда повтор после восстановления продолжит
 * с неотправленного, потому что подтверждённые строки уже убраны из журнала.
 */
class SyncEngine(private val repository: DocumentRepository) {

    data class Outcome(
        val confirmed: List<JournalEntry> = emptyList(),
        val failed: List<FailedLine> = emptyList(),
        val sentBatches: Int = 0,
        val skipped: Map<DocumentType, Int> = emptyMap(),
        val abortedReason: String? = null,
    )

    suspend fun push(
        entries: List<JournalEntry>,
        docs: Map<DocumentType, DocInfo>,
        batchSize: Int,
        metaTypes: Map<String, String> = emptyMap(),
        onSent: (List<JournalEntry>) -> Unit = {},
        onStage: (String) -> Unit = {},
    ): Outcome {
        val confirmed = mutableListOf<JournalEntry>()
        val failed = mutableListOf<FailedLine>()
        val skipped = mutableMapOf<DocumentType, Int>()
        var batches = 0

        for (type in SYNC_ORDER) {
            val typeEntries = entries.filter { it.docType == type && it.isOpen }
            if (typeEntries.isEmpty()) continue

            val doc = docs[type]
            if (doc == null) {
                skipped[type] = typeEntries.size
                continue
            }

            val quantities = BatchPlanner.aggregate(typeEntries)
            if (quantities.isEmpty()) continue
            val byHref = typeEntries.filter { it.productHref.isNotBlank() }.groupBy { it.productHref }

            onStage(stageText(type, quantities.size))
            try {
                val positions = repository.positions(type, doc.id).toMutableList()
                val serverQuantities = repository.quantities(positions)
                val expected = BatchPlanner.expected(serverQuantities, quantities)

                for (batch in BatchPlanner.chunks(quantities, batchSize)) {
                    repository.withRateLimitRetry {
                        repository.putBatch(type, doc.id, positions, batch, metaTypes)
                    }
                    batches++
                    val sentEntries = batch.keys.flatMap { byHref[it].orEmpty() }
                    onSent(sentEntries)
                    delay(PAUSE_BETWEEN_BATCHES_MS)
                }

                val actual = repository.deliveredQuantities(type, doc.id)
                val delivered = BatchPlanner.delivered(expected, actual)
                for ((href, hrefEntries) in byHref) {
                    if (href in delivered) {
                        confirmed.addAll(hrefEntries)
                    } else {
                        val reason = "Сервер не подтвердил количество по товару ${hrefEntries.first().name}"
                        failed.addAll(hrefEntries.map { FailedLine(it, reason) })
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.abortsBatch) {
                    return Outcome(confirmed, failed, batches, skipped, reasonOf(e))
                }
                val reason = reasonOf(e)
                failed.addAll(byHref.values.flatten().map { FailedLine(it, reason) })
            }
        }
        return Outcome(confirmed, failed, batches, skipped, null)
    }

    /** Доставка уже отправленных строк: повторное чтение документов без записи. */
    suspend fun checkDelivery(
        entries: List<JournalEntry>,
        docs: Map<DocumentType, DocInfo>,
        onStage: (String) -> Unit = {},
    ): Outcome {
        val confirmed = mutableListOf<JournalEntry>()
        val failed = mutableListOf<FailedLine>()
        val skipped = mutableMapOf<DocumentType, Int>()

        for (type in SYNC_ORDER) {
            val typeEntries = entries.filter { it.docType == type && it.isOpen && it.productHref.isNotBlank() }
            if (typeEntries.isEmpty()) continue
            val doc = docs[type]
            if (doc == null) {
                skipped[type] = typeEntries.size
                continue
            }
            onStage("Проверяем доставку: ${title(type)}")
            try {
                val actual = repository.deliveredQuantities(type, doc.id)
                for (entry in typeEntries) {
                    // Строка считается доставленной, если в документе есть её количество.
                    // Для повторных сканов одного товара сверяем суммарное количество по товару.
                    val total = typeEntries.filter { it.productHref == entry.productHref }.sumOf { it.quantity }
                    val onServer = actual[entry.productHref] ?: 0.0
                    if (onServer + EPSILON >= total) {
                        confirmed.add(entry)
                    } else {
                        failed.add(FailedLine(entry, "В документе нет нужного количества"))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.abortsBatch) return Outcome(confirmed, failed, 0, skipped, reasonOf(e))
                failed.addAll(typeEntries.map { FailedLine(it, reasonOf(e)) })
            }
        }
        return Outcome(confirmed, failed, 0, skipped, null)
    }

    private fun stageText(type: DocumentType, products: Int): String =
        "Отправляем ${title(type)}: $products поз."

    private fun title(type: DocumentType): String = when (type) {
        DocumentType.MOVE -> "перемещение"
        DocumentType.SUPPLY -> "оприходование"
        DocumentType.LOSS -> "списание"
    }

    private fun reasonOf(e: Exception): String =
        (e as? ru.msklad.scanner.api.ApiException)?.message
            ?: e.message
            ?: e::class.java.simpleName

    private companion object {
        const val PAUSE_BETWEEN_BATCHES_MS = 120L
        const val EPSILON = 1e-6
        val SYNC_ORDER = listOf(DocumentType.SUPPLY, DocumentType.LOSS, DocumentType.MOVE)
    }
}
