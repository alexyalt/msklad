package ru.msklad.scanner.ui.dialogs

import android.text.Editable
import android.text.TextWatcher
import android.view.View
import androidx.appcompat.app.AppCompatActivity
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
 */
object StoreItemsDialog {

    fun show(
        activity: AppCompatActivity,
        storeName: String,
        items: List<OfflineItem>,
        onTarget: Boolean,
        snapshot: OfflineSnapshot,
        onPick: (OfflineItem, Boolean) -> Unit,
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

        val adapter = StoreItemAdapter(
            onTarget = onTarget,
            snapshot = snapshot,
            onClick = { item ->
                dialog.dismiss()
                onPick(item, onTarget)
            },
            onLongClick = { item -> ItemDetailsDialog.showStoreItem(activity, snapshot, item, onTarget) },
        )
        dialogBinding.storeItemList.layoutManager = LinearLayoutManager(activity)
        dialogBinding.storeItemList.adapter = adapter
        adapter.submit(items)

        dialogBinding.storeSearchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val found = StorePicker.filter(items, s?.toString().orEmpty())
                adapter.submit(found)
                dialogBinding.storeEmptyHint.visibility =
                    if (found.isEmpty()) View.VISIBLE else View.GONE
                dialogBinding.storeItemList.visibility =
                    if (found.isEmpty()) View.GONE else View.VISIBLE
            }
        })
        dialog.show()
    }
}
