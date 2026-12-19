package ru.msklad.scanner.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.msklad.scanner.R
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.FailedLine
import ru.msklad.scanner.data.JournalEntry
import ru.msklad.scanner.data.OfflineItem
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.SyncEngine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Тексты блока результата главного экрана (вынесены из MainViewModel, 1.13.0):
 * простой экран, сводка, заголовки документов и итог синхронизации.
 */
class ResultRendererTest {

    private val strings: Map<Int, String> = mapOf(
        R.string.result_no_base to "База не загружена",
        R.string.result_no_base_detail to "Нажмите «Загрузить базу»",
        R.string.result_idle to "Сканируйте или введите код товара",
        R.string.result_idle_detail to "В базе %1\$d товаров с положительным остатком.",
        R.string.doc_move to "Перемещение",
        R.string.doc_supply to "Оприходование",
        R.string.doc_loss to "Списание",
        R.string.base_summary to "База: %1\$d товаров, %2\$s → %3\$s",
        R.string.base_absent to "База не загружена",
        R.string.last_sync_at to "Последняя синхронизация: %1\$s",
        R.string.sync_confirmed to "Подтверждено и убрано из журнала: %1\$d",
        R.string.sync_batches to "Пачек отправлено: %1\$d",
        R.string.sync_skipped_type to "Пропущено «%1\$s»: %2\$d",
        R.string.sync_failed to "Отказов: %1\$d, первый: %2\$s",
        R.string.sync_aborted to "Отправка прервана: %1\$s",
        R.string.sync_nothing_done to "Ничего не отправлено",
        R.string.sync_unconfirmed_left to "Осталось неподтверждённых строк: %1\$d",
    )

    private val text = object : UiText {
        override fun get(resId: Int, vararg args: Any): String {
            val format = strings[resId] ?: error("нет строки для ресурса $resId")
            return if (args.isEmpty()) format else String.format(Locale.ROOT, format, *args)
        }
    }

    private val renderer = ResultRenderer(text)

    private fun entry(seq: Long = 1L) = JournalEntry(
        seq = seq,
        code = "0001",
        name = "Товар",
        productHref = "https://api.moysklad.ru/api/remap/1.2/entity/product/p1",
        quantity = 1.0,
        docType = DocumentType.MOVE,
    )

    private fun snapshot(items: Int = 0) = OfflineSnapshot(
        sourceName = "Склад А",
        targetName = "Склад Б",
        items = List(items) { OfflineItem(href = "p$it", name = "Товар $it") },
    )

    @Test
    fun `без базы простой экран подсказывает загрузить базу`() {
        val view = renderer.idle(snapshot(items = 0))

        assertEquals("База не загружена", view.title)
        assertEquals("Нажмите «Загрузить базу»", view.detail)
        assertEquals(Highlight.NONE, view.highlight)
    }

    @Test
    fun `с базой простой экран показывает число товаров`() {
        val view = renderer.idle(snapshot(items = 12))

        assertEquals("Сканируйте или введите код товара", view.title)
        assertEquals("В базе 12 товаров с положительным остатком.", view.detail)
    }

    @Test
    fun `заголовок документа по типу`() {
        assertEquals("Перемещение", renderer.documentTitle(DocumentType.MOVE))
        assertEquals("Оприходование", renderer.documentTitle(DocumentType.SUPPLY))
        assertEquals("Списание", renderer.documentTitle(DocumentType.LOSS))
    }

    @Test
    fun `сводка без базы начинается с отсутствия базы и добавляет строки прошлой синхронизации`() {
        val lines = renderer.summary(snapshot(items = 0), lastSyncAt = 0L, lastSyncLines = listOf("итог прошлой отправки"))

        assertEquals(listOf("База не загружена", "итог прошлой отправки"), lines)
    }

    @Test
    fun `сводка с базой и временем синхронизации`() {
        val at = 1_700_000_000_000L
        val time = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(at))

        val lines = renderer.summary(snapshot(items = 3), lastSyncAt = at, lastSyncLines = listOf("итог"))

        assertEquals(
            listOf(
                "База: 3 товаров, Склад А → Склад Б",
                "Последняя синхронизация: $time",
                "итог",
            ),
            lines,
        )
    }

    @Test
    fun `итог без замечаний зелёный, первая строка - заголовок, остальные через точку`() {
        val outcome = SyncEngine.Outcome(
            confirmed = listOf(entry(1), entry(2)),
            sentBatches = 1,
        )

        val view = renderer.outcome(outcome, alreadySent = 0)

        assertEquals(
            listOf(
                "Подтверждено и убрано из журнала: 2",
                "Пачек отправлено: 1",
            ),
            view.lines,
        )
        assertTrue(view.success)
        assertEquals("Подтверждено и убрано из журнала: 2", view.result.title)
        assertEquals("Пачек отправлено: 1", view.result.detail)
        assertEquals(Highlight.SUCCESS, view.result.highlight)
    }

    @Test
    fun `отказ делает итог красным и называет причину`() {
        val outcome = SyncEngine.Outcome(
            failed = listOf(FailedLine(entry(1), "Недостаточно товара")),
        )

        val view = renderer.outcome(outcome, alreadySent = 0)

        assertFalse(view.success)
        assertEquals(Highlight.ERROR, view.result.highlight)
        assertEquals("Отказов: 1, первый: Недостаточно товара", view.lines.first())
    }

    @Test
    fun `прерванная отправка красная и содержит причину`() {
        val outcome = SyncEngine.Outcome(abortedReason = "Нет связи с сервером")

        val view = renderer.outcome(outcome, alreadySent = 0)

        assertFalse(view.success)
        assertEquals("Отправка прервана: Нет связи с сервером", view.lines.single())
    }

    @Test
    fun `пустой итог сообщает, что ничего не сделано`() {
        val view = renderer.outcome(SyncEngine.Outcome(), alreadySent = 0)

        assertEquals(listOf("Ничего не отправлено"), view.lines)
        assertTrue(view.success)
    }

    @Test
    fun `пропущенные типы и оставшиеся неподтверждённые строки попадают в итог`() {
        val outcome = SyncEngine.Outcome(
            skipped = mapOf(DocumentType.LOSS to 3),
            sentBatches = 0,
        )

        val view = renderer.outcome(outcome, alreadySent = 2)

        assertEquals(
            listOf(
                "Пропущено «Списание»: 3",
                "Осталось неподтверждённых строк: 2",
            ),
            view.lines,
        )
    }
}
