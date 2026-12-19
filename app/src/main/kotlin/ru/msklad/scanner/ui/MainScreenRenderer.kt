package ru.msklad.scanner.ui

import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import ru.msklad.scanner.R
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.databinding.ActivityMainBinding
import ru.msklad.scanner.ui.adapters.JournalAdapter

/**
 * Отрисовка главного экрана по состоянию: журнал, шапка складов, кнопки документов, статус,
 * занятость и блок результата. Вынесено из MainActivity (1.13.0); вид и тексты прежние.
 * Снимок читается лямбдой, чтобы экран и отрисовка видели одно и то же состояние.
 */
class MainScreenRenderer(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val adapter: JournalAdapter,
    private val viewModel: MainViewModel,
    private val snapshot: () -> OfflineSnapshot,
) {

    fun renderJournal() {
        val entries = snapshot().entries
        // Новые сканы — сверху: кладовщику нужно видеть последнюю позицию без прокрутки.
        adapter.submit(entries.sortedByDescending { it.seq })
        binding.journalTitle.text =
            if (entries.isEmpty()) activity.getString(R.string.journal_title_empty)
            else activity.getString(R.string.journal_title, entries.size)
        binding.emptyHint.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE

        binding.clearButton.isEnabled = entries.isNotEmpty()
        renderFillLossButton()
    }

    /**
     * «Загр. расх.» есть только на листе списания: на оприходовании она не нужна.
     * Пока базы нет, переносить нечего, поэтому кнопка неактивна.
     */
    fun renderFillLossButton() {
        val visible = viewModel.docType.value == DocumentType.LOSS
        binding.fillLossButton.visibility = if (visible) View.VISIBLE else View.GONE
        binding.fillLossButton.isEnabled = visible && snapshot().hasBase && !viewModel.busy.value
    }

    /**
     * Склады в шапке — две отдельные нажимаемые подписи: по нажатию открывается список позиций
     * этого склада. Пока базы нет, показывать нечего, поэтому остаётся «База не загружена».
     */
    fun renderSubtitle() {
        val snap = snapshot()
        val hasBase = snap.hasBase
        binding.sourceStoreText.text =
            if (hasBase) snap.sourceName else activity.getString(R.string.main_subtitle_empty)
        binding.storeArrow.visibility = if (hasBase) View.VISIBLE else View.GONE
        binding.targetStoreText.visibility = if (hasBase) View.VISIBLE else View.GONE
        binding.storeCountText.visibility = if (hasBase) View.VISIBLE else View.GONE
        if (hasBase) {
            binding.targetStoreText.text = snap.targetName
            binding.storeCountText.text =
                activity.getString(R.string.main_subtitle_count, snap.liveSourceCount())
        }
        binding.sourceStoreText.isClickable = hasBase
        binding.targetStoreText.isClickable = hasBase
    }

    /**
     * Оприходование и списание показываем, только если имена их документов загрузились:
     * кнопка без документа — это заведомый отказ сервера при отправке.
     */
    fun renderDocButtons() {
        val allowed = viewModel.selectableTypes()
        binding.docSupply.visibility = if (DocumentType.SUPPLY in allowed) View.VISIBLE else View.GONE
        binding.docLoss.visibility = if (DocumentType.LOSS in allowed) View.VISIBLE else View.GONE
        if (viewModel.docType.value !in allowed) viewModel.setDocType(DocumentType.MOVE)
    }

    fun renderStatus(text: String) {
        binding.statusText.text = text
        binding.statusText.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
    }

    fun renderBusy(busy: Boolean) {
        binding.progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        binding.checkButton.isEnabled = !busy
        binding.clearButton.isEnabled = !busy && snapshot().entries.isNotEmpty()
        renderFillLossButton()
    }

    fun renderResult(result: ResultView) {
        val visible = result.title.isNotBlank()
        binding.resultCard.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return

        binding.resultTitle.text = result.title
        binding.resultDetail.text = result.detail
        binding.resultDetail.visibility = if (result.detail.isBlank()) View.GONE else View.VISIBLE
        binding.resultExtra.text = result.extra
        binding.resultExtra.visibility = if (result.extra.isBlank()) View.GONE else View.VISIBLE

        val color = when (result.highlight) {
            Highlight.SUCCESS -> R.color.confirm_green
            Highlight.ERROR -> R.color.error_red
            Highlight.WARNING -> R.color.text_primary
            Highlight.NONE -> R.color.text_primary
        }
        binding.resultTitle.setTextColor(ContextCompat.getColor(activity, color))
    }

    /** Лупа поиска по складам видна, только когда переключатель в настройках включён. */
    fun renderStockButtons() {
        val on = viewModel.stockSearchEnabled.value
        binding.stockSearchButton.visibility = if (on) View.VISIBLE else View.GONE
    }
}
