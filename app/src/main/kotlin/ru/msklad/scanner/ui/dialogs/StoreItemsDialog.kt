package ru.msklad.scanner.ui.dialogs

import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.PopupMenu
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.msklad.scanner.R
import ru.msklad.scanner.data.OfflineItem
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.StorePicker
import ru.msklad.scanner.databinding.DialogStoreItemsBinding
import ru.msklad.scanner.ui.adapters.StoreItemAdapter

/**
 * Окно «позиции склада»: список того, что лежит на складе, с поиском по коду и названию.
 *
 * Нужно, когда код товара неизвестен: нашли глазами, нажали — код ушёл в поле ручного ввода,
 * осталось набрать количество. Вынесено из MainActivity (1.13.0) без изменения поведения.
 *
 * 1.16.0 — фильтр по ячейке: если у склада есть ячейки с остатком, в заголовке появляется
 * воронка. По нажатию — список ячеек («Все ячейки» + названия); выбранная ячейка фильтрует
 * список и остаток в строке, а её id уходит в [onPick] — из него строка списания/оприходования
 * берёт ячейку документа.
 */
object StoreItemsDialog {

    fun show(
        activity: AppCompatActivity,
        storeName: String,
        items: List<OfflineItem>,
        onTarget: Boolean,
        snapshot: OfflineSnapshot,
        onPick: (OfflineItem, Boolean, String) -> Unit,
    ) {
        val dialogBinding = DialogStoreItemsBinding.inflate(activity.layoutInflater)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.close, null)
            .create()
        dialogBinding.storeDialogTitle.text =
            activity.getString(R.string.store_items_title, storeName)
        dialogBinding.storeDialogClose.setOnClickListener { dialog.dismiss() }

        if (items.isEmpty()) {
            dialogBinding.storeSearchLayout.visibility = View.GONE
            dialogBinding.storeItemList.visibility = View.GONE
            dialogBinding.storeEmptyHint.setText(R.string.store_empty)
            dialogBinding.storeEmptyHint.visibility = View.VISIBLE
            dialog.show()
            return
        }

        // Список не выше половины экрана: поле поиска должно оставаться на виду.
        val maxHeight = (activity.resources.displayMetrics.heightPixels * 0.45).toInt()
        dialogBinding.storeItemList.layoutParams =
            dialogBinding.storeItemList.layoutParams.apply { height = minOf(height, maxHeight) }

        val cells = StorePicker.cells(snapshot, onTarget)
        var selectedCell = ""

        val adapter = StoreItemAdapter(
            onTarget = onTarget,
            snapshot = snapshot,
            onClick = { item ->
                dialog.dismiss()
                onPick(item, onTarget, selectedCell)
            },
            onLongClick = { item -> ItemDetailsDialog.showStoreItem(activity, snapshot, item, onTarget) },
        )
        dialogBinding.storeItemList.layoutManager = LinearLayoutManager(activity)
        dialogBinding.storeItemList.adapter = adapter

        // Текст поиска + выбранная ячейка: оба условия складываются.
        fun refresh() {
            val byCell = StorePicker.filterByCell(items, onTarget, selectedCell)
            val found = StorePicker.filter(byCell, dialogBinding.storeSearchEdit.text?.toString().orEmpty())
            adapter.submit(found, selectedCell)
            dialogBinding.storeEmptyHint.setText(
                if (selectedCell.isNotBlank()) R.string.store_cells_nothing else R.string.store_nothing_found
            )
            dialogBinding.storeEmptyHint.visibility =
                if (found.isEmpty()) View.VISIBLE else View.GONE
            dialogBinding.storeItemList.visibility =
                if (found.isEmpty()) View.GONE else View.VISIBLE
            dialogBinding.storeFilterText.text =
                if (selectedCell.isBlank()) "" else activity.getString(
                    R.string.store_cell_filter_active,
                    snapshot.slotName(selectedCell),
                )
            dialogBinding.storeFilterText.visibility =
                if (selectedCell.isBlank()) View.GONE else View.VISIBLE
            dialogBinding.storeFilterButton.setColorFilter(
                ContextCompat.getColor(
                    activity,
                    if (selectedCell.isBlank()) R.color.text_secondary else R.color.confirm_green,
                )
            )
        }

        if (cells.isNotEmpty()) {
            dialogBinding.storeFilterButton.visibility = View.VISIBLE
            dialogBinding.storeFilterButton.setOnClickListener { anchor ->
                val popup = PopupMenu(activity, anchor)
                popup.menu.add(0, ALL_CELLS, 0, activity.getString(R.string.store_cells_all))
                cells.forEachIndexed { index, cell ->
                    popup.menu.add(0, index + 1, index + 1, cell.name.ifBlank { "—" })
                }
                popup.setOnMenuItemClickListener { menuItem ->
                    selectedCell = if (menuItem.itemId == ALL_CELLS) "" else cells[menuItem.itemId - 1].id
                    refresh()
                    true
                }
                popup.show()
            }
        }

        dialogBinding.storeSearchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) = refresh()
        })
        refresh()
        dialog.show()
    }

    /** id пункта «Все ячейки» во всплывающем списке; ячейки идут с id 1..N. */
    private const val ALL_CELLS = 0
}
