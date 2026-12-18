package ru.msklad.scanner.ui

import android.content.Context
import ru.msklad.scanner.R
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.SyncEngine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Строки интерфейса для [ResultRenderer]: в приложении — из ресурсов, в тестах — подстановка. */
interface UiText {
    fun get(resId: Int, vararg args: Any): String
}

/** [UiText] поверх ресурсов Android: строки берутся из `getString` приложения. */
class AndroidUiText(private val context: Context) : UiText {
    override fun get(resId: Int, vararg args: Any): String = context.getString(resId, *args)
}

/** Итог синхронизации для блока результата: что показать и каким цветом. */
data class OutcomeView(
    val result: ResultView,
    val lines: List<String>,
    val success: Boolean,
)

/**
 * Тексты блока результата главного экрана (вынесено из MainViewModel, 1.13.0):
 * простой экран, сводка настроек, заголовки документов и итог синхронизации.
 * Тексты и порядок строк не менялись.
 */
class ResultRenderer(private val text: UiText) {

    fun idle(snapshot: OfflineSnapshot): ResultView = when {
        !snapshot.hasBase -> ResultView(
            title = text.get(R.string.result_no_base),
            detail = text.get(R.string.result_no_base_detail),
            highlight = Highlight.NONE,
        )
        else -> ResultView(
            title = text.get(R.string.result_idle),
            detail = text.get(R.string.result_idle_detail, snapshot.items.size),
            highlight = Highlight.NONE,
        )
    }

    fun documentTitle(type: DocumentType): String = text.get(
        when (type) {
            DocumentType.MOVE -> R.string.doc_move
            DocumentType.SUPPLY -> R.string.doc_supply
            DocumentType.LOSS -> R.string.doc_loss
        }
    )

    fun summary(snapshot: OfflineSnapshot, lastSyncAt: Long, lastSyncLines: List<String>): List<String> {
        val lines = mutableListOf<String>()
        if (snapshot.hasBase) {
            lines.add(text.get(R.string.base_summary, snapshot.items.size, snapshot.sourceName, snapshot.targetName))
        } else {
            lines.add(text.get(R.string.base_absent))
        }
        if (lastSyncAt > 0) {
            val time = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(lastSyncAt))
            lines.add(text.get(R.string.last_sync_at, time))
        }
        lines.addAll(lastSyncLines)
        return lines
    }

    fun outcome(outcome: SyncEngine.Outcome, alreadySent: Int): OutcomeView {
        val lines = mutableListOf<String>()
        if (outcome.confirmed.isNotEmpty()) {
            lines.add(text.get(R.string.sync_confirmed, outcome.confirmed.size))
        }
        if (outcome.sentBatches > 0) {
            lines.add(text.get(R.string.sync_batches, outcome.sentBatches))
        }
        for ((type, count) in outcome.skipped) {
            lines.add(text.get(R.string.sync_skipped_type, documentTitle(type), count))
        }
        if (outcome.failed.isNotEmpty()) {
            val first = outcome.failed.first()
            lines.add(text.get(R.string.sync_failed, outcome.failed.size, first.reason))
        }
        outcome.abortedReason?.let { lines.add(text.get(R.string.sync_aborted, it)) }
        if (lines.isEmpty()) lines.add(text.get(R.string.sync_nothing_done))
        if (alreadySent > 0) lines.add(text.get(R.string.sync_unconfirmed_left, alreadySent))

        val success = outcome.failed.isEmpty() && outcome.abortedReason == null
        val result = ResultView(
            title = lines.first(),
            detail = lines.drop(1).joinToString(" \u00b7 "),
            highlight = if (success) Highlight.SUCCESS else Highlight.ERROR,
        )
        return OutcomeView(result, lines, success)
    }
}
