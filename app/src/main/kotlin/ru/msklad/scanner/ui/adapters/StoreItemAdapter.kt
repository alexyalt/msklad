package ru.msklad.scanner.ui.adapters

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import ru.msklad.scanner.R
import ru.msklad.scanner.data.OfflineItem
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.StockText
import ru.msklad.scanner.data.StorePicker
import ru.msklad.scanner.data.withUom
import ru.msklad.scanner.databinding.ItemStoreRowBinding

/**
 * Список позиций склада в окне выбора: название, код и остаток на этом складе.
 *
 * 1.16.0 — фильтр по ячейке: если выбран фильтр ([submit] с непустым cellId), в строке
 * показывается остаток выбранной ячейки, а не всего склада.
 */
class StoreItemAdapter(
    private val onTarget: Boolean,
    private val snapshot: OfflineSnapshot,
    private val onClick: (OfflineItem) -> Unit,
    private val onLongClick: (OfflineItem) -> Unit,
) : RecyclerView.Adapter<StoreItemAdapter.Holder>() {

    private var rows: List<OfflineItem> = emptyList()
    private var cellId: String = ""

    fun submit(list: List<OfflineItem>, cellId: String = "") {
        rows = list
        this.cellId = cellId
        notifyDataSetChanged()
    }

    class Holder(val binding: ItemStoreRowBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemStoreRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = rows.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val item = rows[position]
        val b = holder.binding
        b.rowName.text = item.name
        b.rowMeta.text = StockText.meta(item.code, item.article, item.allBarcodes)
        val cellQty = if (cellId.isBlank()) null else {
            (if (onTarget) item.targetCells else item.sourceCells)[cellId] ?: 0.0
        }
        b.rowQty.text = withUom(cellQty ?: StorePicker.quantity(item, onTarget), item.uom)
        val cells = snapshot.cellsFor(item, onTarget)
        if (cells.isEmpty()) {
            b.rowStores.visibility = View.GONE
        } else {
            b.rowStores.text = cells.joinToString("\n") { cell ->
                b.root.context.getString(R.string.item_details_cell, StockText.cellLine(cell, item.uom))
            }
            b.rowStores.visibility = View.VISIBLE
        }
        b.root.setOnClickListener { onClick(item) }
        b.root.setOnLongClickListener {
            onLongClick(item)
            true
        }
    }
}
