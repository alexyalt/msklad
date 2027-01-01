package ru.msklad.scanner.data

import ru.msklad.scanner.AppText
import ru.msklad.scanner.R

/**
 * Тексты окон поиска по складам (1.15.0): подпись позиции, склады с ячейками и полная карточка
 * позиции по долгому нажатию. Вынесено из адаптеров, чтобы проверяться тестами без Android.
 */
object StockText {

    /**
     * Подпись позиции: «код · артикул · штрихкод» — одинаково в глобальном поиске и в списке
     * склада-источника/получателя. Пустые поля пропускаются, всё пустое — «—».
     */
    fun meta(code: String, article: String, barcodes: List<String>): String =
        listOfNotNull(
            code.takeIf { it.isNotBlank() },
            article.takeIf { it.isNotBlank() },
            barcodes.firstOrNull { it.isNotBlank() },
        ).joinToString(" · ").ifBlank { "—" }

    /** Ячейка строкой: «A-1 — 3 шт». */
    fun cellLine(cell: CellStock, uom: String): String =
        "${cell.name.ifBlank { "—" }} — ${withUom(cell.quantity, uom)}"

    /**
     * Строка склада в глобальном поиске: «Склад — 5 шт (A-1 — 3 шт, A-2 — 2 шт)».
     * Ячейки — в скобках после остатка склада; если их нет, только склад и остаток.
     */
    fun storeLine(storeName: String, quantity: Double, uom: String, cells: List<CellStock>): String {
        val head = "${storeName.ifBlank { "—" }} — ${withUom(quantity, uom)}"
        if (cells.isEmpty()) return head
        return "$head (${cells.joinToString(", ") { cellLine(it, uom) }})"
    }

    /**
     * Склад с ячейками для полной карточки: строка склада и под ней — по строке на ячейку.
     * Нужно, когда длинные названия не помещаются в строку списка.
     */
    fun storeDetails(storeName: String, quantity: Double, uom: String, cells: List<CellStock>): List<String> {
        val lines = ArrayList<String>(cells.size + 1)
        lines += "${storeName.ifBlank { "—" }} — ${withUom(quantity, uom)}"
        for (cell in cells) {
            lines += "    " + AppText.get(R.string.item_details_cell, cellLine(cell, uom))
        }
        return lines
    }

    /**
     * Полная карточка позиции для всплывающего окна по долгому нажатию: полное наименование
     * (без обрезки), код, артикул, все штрихкоды и все склады с ячейками.
     */
    fun details(
        name: String,
        code: String,
        article: String,
        barcodes: List<String>,
        stores: List<String>,
    ): String {
        val out = StringBuilder()
        out.append(name.ifBlank { "—" })
        if (code.isNotBlank()) out.append('\n').append(AppText.get(R.string.item_details_code, code))
        if (article.isNotBlank()) out.append('\n').append(AppText.get(R.string.item_details_article, article))
        val all = barcodes.filter { it.isNotBlank() }
        if (all.isNotEmpty()) {
            out.append('\n').append(AppText.get(R.string.item_details_barcodes, all.joinToString(", ")))
        }
        out.append("\n\n")
        if (stores.isEmpty()) {
            out.append(AppText.get(R.string.item_details_no_stores))
        } else {
            out.append(AppText.get(R.string.item_details_stores)).append('\n')
            out.append(stores.joinToString("\n"))
        }
        return out.toString()
    }
}
