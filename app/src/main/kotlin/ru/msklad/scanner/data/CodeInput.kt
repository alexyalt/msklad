package ru.msklad.scanner.data

/**
 * Разбор того, что пришло со сканера или из поля ручного ввода.
 *
 * Сканер в режиме клавиатуры добавляет перевод строки и иногда пробелы, а человек,
 * который вводит код руками, может случайно вставить неразрывный пробел из буфера.
 * Поэтому любой код сначала приводится к «голому» виду, и только потом ищется в базе.
 */
object CodeInput {
    /** Максимальная длина кода: длиннее — это уже не штрихкод, а мусор из буфера. */
    const val MAX_LENGTH = 50

    private val SKIPPED = setOf(
        '\u00A0', // неразрывный пробел
        '\u200B', // нулевой ширины
        '\uFEFF', // BOM
        '"',
        '\'',
        '`',
    )

    /**
     * Приводит ввод к сравнимому виду: убирает пробелы, кавычки, управляющие символы
     * и обрезает по [MAX_LENGTH].
     */
    fun clean(raw: String): String {
        val builder = StringBuilder(raw.length)
        for (symbol in raw) {
            if (builder.length >= MAX_LENGTH) break
            if (symbol in SKIPPED) continue
            if (symbol.isWhitespace()) continue
            if (symbol.isISOControl()) continue
            builder.append(symbol)
        }
        return builder.toString()
    }

    /** Внутренний штрихкод МойСклад начинается с двойки. */
    fun isInternal(code: String): Boolean = clean(code).startsWith("2")

    /**
     * Пропускать ли код в режиме сканирования.
     *
     * [internalOnly] — настройка «только внутренние штрихкоды»: сканер пропускает коды,
     * начинающиеся с 2, и молча игнорирует остальные (внешние штрихкоды, QR и т.п.).
     * Ручной ввод эта настройка не ограничивает — иначе нельзя было бы ввести код товара.
     */
    fun allowedForScanner(raw: String, internalOnly: Boolean): Boolean {
        val code = clean(raw)
        if (code.isEmpty()) return false
        return !internalOnly || isInternal(code)
    }

    /**
     * Количество из поля ввода. Пустое поле — [fallback] (обычно 1).
     * Ноль, отрицательные значения и мусор — null: такую строку нельзя добавлять.
     */
    fun parseQuantity(raw: String, fallback: Double = 1.0): Double? {
        val text = clean(raw).replace(',', '.')
        if (text.isEmpty()) return fallback
        val value = text.toDoubleOrNull() ?: return null
        if (value <= 0.0 || value.isNaN() || value.isInfinite()) return null
        return value
    }
}
