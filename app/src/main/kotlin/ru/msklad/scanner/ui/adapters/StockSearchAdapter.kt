package ru.msklad.scanner.ui.adapters

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import ru.msklad.scanner.R
import ru.msklad.scanner.data.StockDirectory
import ru.msklad.scanner.data.StockItem
import ru.msklad.scanner.data.StockText
import ru.msklad.scanner.data.withUom
import ru.msklad.scanner.databinding.ItemStoreRowBinding

/**
 * Строка окна универсального поиска: название, код · артикул · штрихкод, суммарный остаток
 * и остатки по складам (только нижний уровень иерархии).
 */
class StockSearchAdapter(
    private val directory: StockDirectory,
    private val onClick: (StockItem) -> Unit,
    private val onLongClick: (StockItem) -> Unit,
) : RecyclerView.Adapter<StockSearchAdapter.Holder>() {

    private var rows: List<StockItem> = emptyList()

    fun submit(list: List<StockItem>) {
        rows = list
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
        val total = item.stores.values.sum()
        b.rowQty.text = if (item.stores.isEmpty()) "" else withUom(total, item.uom)
        val stores = item.stores.entries
            .sortedByDescending { it.value }
            .map { (href, quantity) ->
                StockText.storeLine(
                    storeName = directory.storeName(href),
                    quantity = quantity,
                    uom = item.uom,
                    cells = directory.cellsFor(item, href),
                )
            }
        if (stores.isEmpty()) {
            b.rowStores.text = b.root.context.getString(R.string.stock_panel_empty)
            b.rowStores.visibility = View.VISIBLE
        } else {
            b.rowStores.text = stores.joinToString("\n")
            b.rowStores.visibility = View.VISIBLE
        }
        b.root.setOnClickListener { onClick(item) }
        b.root.setOnLongClickListener {
            onLongClick(item)
            true
        }
    }
}
