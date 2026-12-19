package ru.msklad.scanner.ui

enum class Highlight { NONE, SUCCESS, WARNING, ERROR }

/** Строка результата на главном экране: что произошло и как это подсветить. */
data class ResultView(
    val title: String = "",
    val detail: String = "",
    val extra: String = "",
    val highlight: Highlight = Highlight.NONE,
)

enum class Sound { SCAN, SUCCESS, ERROR }
