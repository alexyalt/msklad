package ru.msklad.scanner.ui.adapters

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import ru.msklad.scanner.data.OfflineItem
import ru.msklad.scanner.data.StorePicker
import ru.msklad.scanner.data.withUom
import ru.msklad.scanner.databinding.ItemStoreRowBinding

/** Список позиций склада в окне выбора: название, код и остаток на этом складе. */
class StoreItemAdapter(
    private val onTarget: Boolean,
    private val onClick: (OfflineItem) -> Unit,
) : RecyclerView.Adapter<StoreItemAdapter.Holder>() {

    private var rows: List<OfflineItem> = emptyList()

    fun submit(list: List<OfflineItem>) {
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
        b.rowMeta.text = item.code.ifBlank { "—" }
        b.rowQty.text = withUom(StorePicker.quantity(item, onTarget), item.uom)
        b.root.setOnClickListener { onClick(item) }
    }
}
