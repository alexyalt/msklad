package ru.msklad.scanner.ui.adapters

import android.content.Context
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import ru.msklad.scanner.R
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.JournalEntry
import ru.msklad.scanner.data.LineState
import ru.msklad.scanner.data.withUom
import ru.msklad.scanner.databinding.ItemJournalBinding

/** Строка журнала главного экрана: буква типа, название, код, состояние и количество. */
class JournalAdapter(
    private val context: Context,
    private val onMinus: (Long) -> Unit,
    private val onPlus: (Long) -> Unit,
    private val onDelete: (Long) -> Unit,
    private val onLongClick: (JournalEntry) -> Unit,
) : RecyclerView.Adapter<JournalAdapter.Holder>() {

    private var entries: List<JournalEntry> = emptyList()

    fun submit(list: List<JournalEntry>) {
        entries = list
        notifyDataSetChanged()
    }

    class Holder(val binding: ItemJournalBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemJournalBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = entries.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val entry = entries[position]
        val b = holder.binding

        b.letter.text = context.getString(letterOf(entry.docType))
        b.itemName.text = entry.name
        b.itemMeta.text = context.getString(
            R.string.item_meta,
            entry.code,
            stateText(entry),
        )
        b.itemQty.text = withUom(entry.quantity, entry.uom)

        val color = when (entry.state) {
            LineState.ERROR -> R.color.error_red
            LineState.SENT -> R.color.confirm_green
            else -> R.color.text_secondary
        }
        b.itemMeta.setTextColor(ContextCompat.getColor(context, color))

        b.minusButton.setOnClickListener { onMinus(entry.seq) }
        b.plusButton.setOnClickListener { onPlus(entry.seq) }
        b.deleteButton.setOnClickListener { onDelete(entry.seq) }
        // Длинное нажатие на строку: код в поле ввода для повторного ввода.
        b.root.setOnLongClickListener {
            it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLongClick(entry)
            true
        }
    }

    /** Ошибку сервера показываем в строке: иначе причина отказа теряется при перезапуске. */
    private fun stateText(entry: JournalEntry): String = when (entry.state) {
        LineState.QUEUED -> context.getString(R.string.state_queued)
        LineState.SENT -> context.getString(R.string.state_sent)
        LineState.ERROR -> context.getString(
            R.string.state_error,
            entry.error.ifBlank { "?" },
        )
        LineState.CONFIRMED -> context.getString(R.string.state_sent)
    }

    private fun letterOf(type: DocumentType) = when (type) {
        DocumentType.MOVE -> R.string.doc_move_short
        DocumentType.SUPPLY -> R.string.doc_supply_short
        DocumentType.LOSS -> R.string.doc_loss_short
    }
}
