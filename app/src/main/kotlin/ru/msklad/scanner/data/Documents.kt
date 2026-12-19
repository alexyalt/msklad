package ru.msklad.scanner.data

import ru.msklad.scanner.R

/**
 * Тип документа МойСклад, с которым работает приложение.
 *
 * [apiName] — путь в API 1.2, а не бытовое название: оприходование — это `enter`
 * (`supply` — это Приёмка, другой документ), списание — `loss`, перемещение — `move`.
 */
enum class DocumentType(val apiName: String, val hasTarget: Boolean) {
    MOVE("move", true),
    SUPPLY("enter", false),
    LOSS("loss", false),
}

/**
 * Буква операции для журнала сканирований: П — перемещение, О — оприходование, С — списание.
 * Нужна, чтобы в одной ленте различать операции разных типов.
 *
 * ВНИМАНИЕ: это формат файла operations.log и выгрузки, а не подпись интерфейса.
 * Буквы НЕ редактируются в strings.xml: по ним читаются уже записанные строки.
 */
val DocumentType.journalLetter: String
    get() = when (this) {
        DocumentType.MOVE -> "П"
        DocumentType.SUPPLY -> "О"
        DocumentType.LOSS -> "С"
    }

/**
 * Подпись типа документа для сообщений — из `res/values/strings.xml` (единый файл подписей).
 * Читается через [ru.msklad.scanner.AppText.get], поэтому тексты правятся в strings.xml.
 */
val DocumentType.titleRes: Int
    get() = when (this) {
        DocumentType.MOVE -> R.string.doc_move
        DocumentType.SUPPLY -> R.string.doc_supply
        DocumentType.LOSS -> R.string.doc_loss
    }

/** Название типа документа строчными буквами — для строк статуса («Отправляем перемещение: …»). */
val DocumentType.lowerTitleRes: Int
    get() = when (this) {
        DocumentType.MOVE -> R.string.doc_move_lower
        DocumentType.SUPPLY -> R.string.doc_supply_lower
        DocumentType.LOSS -> R.string.doc_loss_lower
    }

data class StoreRef(val href: String, val name: String)

/**
 * Резолвнутый документ. Для перемещения [store] — исходный склад, [target] — целевой.
 * Для оприходования и списания [store] — склад документа, [target] = null.
 */
data class DocInfo(
    val type: DocumentType,
    val id: String,
    val name: String,
    val store: StoreRef,
    val target: StoreRef? = null,
    /**
     * Момент документа так, как его отдал сервер (`2026-12-17T16:45:00.000+03:00`).
     * Грузим вместе с именем при проверке документа в настройках, чтобы кладовщик видел,
     * к какому документу привязан сканер, и чтобы данные пережили перезапуск без сети.
     */
    val moment: String? = null,
    /**
     * Что ввели в настройках (номер или ID), когда документ резолвили. Нужно, чтобы при
     * изменении поля без галочки старый документ не считался актуальным.
     */
    val input: String? = null,
)

/**
 * Момент документа в понятном виде: `2026-12-17T16:45:00.000+03:00` -> `17.12.2026 16:45`.
 * Другой формат возвращается как есть, пустая строка — пустая строка.
 */
fun formatDocMoment(raw: String?): String {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return ""
    val match = DOC_MOMENT_REGEX.find(text) ?: return text
    val (year, month, day, hour, minute) = match.destructured
    return "$day.$month.$year $hour:$minute"
}

private val DOC_MOMENT_REGEX = Regex("""^(\d{4})-(\d{2})-(\d{2})[T ](\d{2}):(\d{2})""")

data class AddResult(
    val docType: DocumentType,
    val productName: String,
    val productCode: String,
    val productHref: String,
    val quantity: Double,
    val uom: String,
    val sourceAfter: Double,
    val targetAfter: Double,
    val storeBefore: Double,
)

data class ProductInfo(val name: String, val code: String, val uom: String)
