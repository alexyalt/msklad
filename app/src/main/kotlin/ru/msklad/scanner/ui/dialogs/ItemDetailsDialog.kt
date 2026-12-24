package ru.msklad.scanner.ui.dialogs

import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.msklad.scanner.R
import ru.msklad.scanner.data.OfflineItem
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.StockDirectory
import ru.msklad.scanner.data.StockItem
import ru.msklad.scanner.data.StockText
import ru.msklad.scanner.data.StorePicker
import ru.msklad.scanner.databinding.DialogItemDetailsBinding

/**
 * Всплывающее окно по долгому нажатию на позицию (1.15.0): открывается поверх окна поиска и
 * показывает то, что не помещается в строку списка, — полное наименование, код, артикул, все
 * штрихкоды и все склады с ячейками. Нужно и в глобальном поиске ([showStock]), и в списке
 * склада-источника/получателя ([showStoreItem]).
 */
object ItemDetailsDialog {

    /** Карточка позиции из глобального поиска: все склады, где она лежит, с ячейками. */
    fun showStock(activity: AppCompatActivity, directory: StockDirectory, item: StockItem) {
        val lines = item.stores.entries
            .sortedByDescending { it.value }
            .flatMap { (href, quantity) ->
                StockText.storeDetails(
                    storeName = directory.storeName(href),
                    quantity = quantity,
                    uom = item.uom,
                    cells = directory.cellsFor(item, href),
                )
            }
        show(
            activity,
            StockText.details(item.name, item.code, item.article, item.allBarcodes, lines),
        )
    }

    /** Карточка позиции из склада-источника или получателя: этот склад и его ячейки. */
    fun showStoreItem(
        activity: AppCompatActivity,
        snapshot: OfflineSnapshot,
        item: OfflineItem,
        onTarget: Boolean,
    ) {
        val storeName = if (onTarget) snapshot.targetName else snapshot.sourceName
        val lines = StockText.storeDetails(
            storeName = storeName,
            quantity = StorePicker.quantity(item, onTarget),
            uom = item.uom,
            cells = snapshot.cellsFor(item, onTarget),
        )
        show(
            activity,
            StockText.details(item.name, item.code, item.article, item.allBarcodes, lines),
        )
    }

    private fun show(activity: AppCompatActivity, text: String) {
        val binding = DialogItemDetailsBinding.inflate(activity.layoutInflater)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(binding.root)
            .setPositiveButton(R.string.close, null)
            .create()
        binding.itemDetailsText.text = text
        binding.itemDetailsClose.setOnClickListener { dialog.dismiss() }
        dialog.show()
        // Длинный список складов не должен раздувать окно выше экрана: текст листается.
        binding.itemDetailsText.post {
            val maxHeight = (activity.resources.displayMetrics.heightPixels * 0.6).toInt()
            if (binding.itemDetailsText.height > maxHeight) {
                binding.itemDetailsScroll.layoutParams =
                    binding.itemDetailsScroll.layoutParams.apply { height = maxHeight }
            }
        }
    }
}
