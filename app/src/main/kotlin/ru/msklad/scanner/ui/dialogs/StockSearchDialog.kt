package ru.msklad.scanner.ui.dialogs

import android.text.Editable
import android.text.TextWatcher
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import ru.msklad.scanner.R
import ru.msklad.scanner.data.StockDirectory
import ru.msklad.scanner.data.StockItem
import ru.msklad.scanner.databinding.DialogStockSearchBinding
import ru.msklad.scanner.ui.adapters.StockSearchAdapter

/**
 * Лупа в строке П·О·С: окно универсального поиска по всей номенклатуре из тяжёлого справочника.
 * Поиск с автодополнением по коду, штрихкоду, артикулу и названию; нажатие на позицию отдаёт её
 * код в поле ввода и закрывает окно. Вынесено из MainActivity (1.13.0) без изменения поведения.
 */
object StockSearchDialog {

    fun show(
        activity: AppCompatActivity,
        directory: StockDirectory,
        onPick: (StockItem) -> Unit,
    ) {
        val dialogBinding = DialogStockSearchBinding.inflate(activity.layoutInflater)
        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.close, null)
            .create()
        dialogBinding.stockSearchDialogClose.setOnClickListener { dialog.dismiss() }

        val maxHeight = (activity.resources.displayMetrics.heightPixels * 0.45).toInt()
        dialogBinding.stockSearchList.layoutParams =
            dialogBinding.stockSearchList.layoutParams.apply { height = minOf(height, maxHeight) }

        val adapter = StockSearchAdapter(
            directory = directory,
            onClick = { item ->
                dialog.dismiss()
                onPick(item)
            },
            onLongClick = { item -> ItemDetailsDialog.showStock(activity, directory, item) },
        )
        dialogBinding.stockSearchList.layoutManager = LinearLayoutManager(activity)
        dialogBinding.stockSearchList.adapter = adapter
        adapter.submit(directory.search(""))

        dialogBinding.stockSearchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val found = directory.search(s?.toString().orEmpty())
                adapter.submit(found)
                dialogBinding.stockSearchEmptyHint.visibility =
                    if (found.isEmpty()) View.VISIBLE else View.GONE
                dialogBinding.stockSearchList.visibility =
                    if (found.isEmpty()) View.GONE else View.VISIBLE
            }
        })
        dialog.show()
    }
}
