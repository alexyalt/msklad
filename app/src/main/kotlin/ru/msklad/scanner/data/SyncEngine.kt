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
 * 3. прочитать позиции документа: это и серверное количество, и `meta` для записи; перед каждой
 *    следующей пачкой позиции перечитываются — документ могли изменить на компьютере;
 * 4. посчитать целевое количество по товару как «база + весь журнал» и записать адресно
 *    по каждой позиции пачки, пропуская то, что уже лежит в документе;
 * 5. перечитать документ и сверить: что реально доехало — подтверждаем, остальное оставляем
 *    в журнале с причиной.
 *
 * Почему от базы, а не приращением: приращение («серверное + наше») после сбоя посреди пачек
 * считает уже записанное второй раз и удваивает количество в накладной. База запоминается в
 * строке журнала при первой отправке товара, поэтому повтор всегда даёт то же самое число.
 *
 * Ошибка одной пачки не мешает остальным: негодный товар остаётся строкой с причиной, а его
 * товарищи по пачке не считаются виноватыми.
 *
 * Обрывают выгрузку только потеря связи, отказ авторизации и перегрузка сервера — тогда повтор
 * после восстановления продолжит с неотправленного, потому что подтверждённые строки уже убраны
 * из журнала.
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
        onBaseline: (DocumentType, String, Double) -> Unit = { _, _, _ -> },
        onStage: (String) -> Unit = {},
    ): Outcome {
        val confirmed = LinkedHashMap<Long, JournalEntry>()
        val failed = LinkedHashMap<Long, FailedLine>()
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

            val journal = BatchPlanner.aggregate(typeEntries)
            if (journal.isEmpty()) continue
            val byHref = typeEntries.filter { it.productHref.isNotBlank() }.groupBy { it.productHref }

            onStage(stageText(type, journal.size))
            try {
                val positions = repository.positions(type, doc.id)
                val onServer = repository.quantities(positions)

                // База по товару: сохранённая в журнале, а если её нет (данные 1.8.0) — текущее
                // серверное количество без уже отправленных строк: они там заведомо лежат.
                val baseline = HashMap<String, Double>(journal.size)
                for (href in journal.keys) {
                    val stored = BatchPlanner.baselineOf(typeEntries, href)
                    val value = stored ?: ((onServer[href] ?: 0.0) - sentAmount(byHref[href].orEmpty()))
                    baseline[href] = value.coerceAtLeast(0.0)
                    if (stored == null) onBaseline(type, href, baseline.getValue(href))
                }

                val targets = BatchPlanner.targets(baseline, journal)

                // Уже доехавшее не отправляем повторно: ни запроса, ни риска удвоить количество.
                for (href in BatchPlanner.delivered(targets, onServer)) {
                    for (entry in byHref[href].orEmpty()) {
                        confirmed[entry.seq] = entry
                        failed.remove(entry.seq)
                    }
                }

                val pending = BatchPlanner.pending(targets, onServer)
                // Строки для записи: первую пачку пишем по только что прочитанным позициям —
                // между чтением и записью нет ни одного запроса, только расчёт. Перед остальными
                // перечитываем: пока шла запись, документ могли править на компьютере, и по старому
                // составу строк вычет «остальных» посчитается неверно, а сумма разъедется.
                var rows = positions
                var firstBatch = true
                for (batch in BatchPlanner.chunks(pending, batchSize)) {
                    try {
                        if (!firstBatch) rows = repository.positions(type, doc.id)
                        firstBatch = false
                        val report = repository.withRateLimitRetry {
                            repository.putPositions(type, doc.id, rows, batch, metaTypes)
                        }
                        batches++
                        for (href in report.duplicates) {
                            for (entry in byHref[href].orEmpty()) {
                                failed[entry.seq] = FailedLine(entry, DUPLICATE_MESSAGE)
                            }
                        }
                        // Отказ сервера по товару: строка остаётся открытой со своей причиной,
                        // остальные товары пачки уже записаны и пойдут в «подтверждено» сверкой.
                        for ((href, reason) in report.failures) {
                            for (entry in byHref[href].orEmpty()) {
                                failed[entry.seq] = FailedLine(entry, reason)
                            }
                        }
                        val sentEntries = batch.keys
                            .filterNot { it in report.rejected }
                            .flatMap { byHref[it].orEmpty() }
                        onSent(sentEntries)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (e.abortsBatch) {
                            return Outcome(confirmed.values.toList(), failed.values.toList(), batches, skipped, reasonOf(e))
                        }
                        // Падает только эта пачка: остальные товары едут дальше.
                        val reason = reasonOf(e)
                        for (entry in batch.keys.flatMap { byHref[it].orEmpty() }) {
                            failed[entry.seq] = FailedLine(entry, reason)
                        }
                    }
                    delay(PAUSE_BETWEEN_BATCHES_MS)
                }

                val actual = repository.deliveredQuantities(type, doc.id)
                val delivered = BatchPlanner.delivered(targets, actual)
                for ((href, hrefEntries) in byHref) {
                    if (href in delivered) {
                        for (entry in hrefEntries) {
                            confirmed[entry.seq] = entry
                            failed.remove(entry.seq)
                        }
                    } else {
                        val reason = "Сервер не подтвердил количество по товару ${hrefEntries.first().name}"
                        for (entry in hrefEntries) {
                            failed.putIfAbsent(entry.seq, FailedLine(entry, reason))
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.abortsBatch) {
                    return Outcome(confirmed.values.toList(), failed.values.toList(), batches, skipped, reasonOf(e))
                }
                val reason = reasonOf(e)
                for (entry in byHref.values.flatten()) {
                    failed[entry.seq] = FailedLine(entry, reason)
                }
            }
        }
        return Outcome(confirmed.values.toList(), failed.values.toList(), batches, skipped, null)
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
                    // Для повторных сканов одного товара сверяем суммарное количество по товару,
                    // отсчитывая от базы: в документе лежит «база + журнал», а не только журнал.
                    val sameProduct = typeEntries.filter { it.productHref == entry.productHref }
                    val base = sameProduct.firstNotNullOfOrNull { it.baseline } ?: 0.0
                    val total = base + sameProduct.sumOf { it.quantity }
                    val onServer = actual[entry.productHref] ?: 0.0
                    if (BatchPlanner.reached(onServer, total)) {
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

    /** Сколько товара по строкам уже получило подтверждение записи (200 от сервера). */
    private fun sentAmount(entries: List<JournalEntry>): Double =
        entries.filter { it.state == LineState.SENT }.sumOf { it.quantity }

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
        const val DUPLICATE_MESSAGE = "В документе несколько строк товара, целевое количество меньше остальных — сведите строки вручную"
        val SYNC_ORDER = listOf(DocumentType.SUPPLY, DocumentType.LOSS, DocumentType.MOVE)
    }
}
