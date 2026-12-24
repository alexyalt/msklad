package ru.msklad.scanner.data

import ru.msklad.scanner.R
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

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

/** Ячейка склада (адресное хранение): id, склад-владелец и имя, которое видит кладовщик. */
data class SlotRef(
    val id: String = "",
    val storeHref: String = "",
    val name: String = "",
) {
    /** Полная ссылка на ячейку в API: `…/entity/store/{склад}/slots/{ячейка}`; пусто, если склад или id не заданы. */
    val href: String
        get() = if (storeHref.isBlank() || id.isBlank()) "" else "${storeHref.substringBefore('?')}/slots/$id"
}

/** id склада из ссылки на ячейку `…/entity/store/{склад}/slots/{ячейка}`; пусто — ссылка не на ячейку. */
internal fun slotStoreIdOf(slotHref: String): String {
    if (slotHref.isBlank() || "/slots/" !in slotHref) return ""
    return uuidOf(slotHref.substringBefore('?').substringBefore("/slots/")).orEmpty()
}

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

/**
 * Момент документа для фильтра отчёта `report/stock/all` (`filter=store=...;moment=...`):
 * `2026-12-17T16:45:00.000+03:00` -> `2026-12-17 16:45:00`.
 *
 * Отчёт «Остатки» принимает дату-время в фильтре в формате `ГГГГ-ММ-ДД ЧЧ:мм:сс` по Москве
 * (МСК, UTC+3) — см. «Формат даты и времени» API 1.2. Поэтому пояс из ISO-строки документа
 * пересчитываем в МСК, а строку без пояса считаем уже московской.
 * Непонятный формат — null: тогда остатки запрашиваются на текущий момент, как раньше.
 */
fun reportMoment(raw: String?): String? {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return null
    val match = API_MOMENT_REGEX.matchEntire(text) ?: return null
    val (date, hourMinute, secondsPart, zone) = match.destructured
    val seconds = secondsPart.ifEmpty { "00" }
    val shiftMinutes = when {
        zone.isEmpty() -> 0
        zone == "Z" -> MSK_OFFSET_MINUTES
        else -> {
            val sign = if (zone[0] == '-') -1 else 1
            val digits = zone.substring(1).replace(":", "")
            val offset = digits.substring(0, 2).toInt() * 60 + digits.substring(2, 4).toInt()
            MSK_OFFSET_MINUTES - sign * offset
        }
    }
    return runCatching {
        val utc = TimeZone.getTimeZone("UTC")
        val parse = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            isLenient = false
            timeZone = utc
        }
        val calendar = Calendar.getInstance(utc)
        calendar.time = parse.parse("$date $hourMinute:$seconds") ?: return null
        calendar.add(Calendar.MINUTE, shiftMinutes)
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply { timeZone = utc }.format(calendar.time)
    }.getOrNull()
}

/** Пояс МСК: UTC+3, перевода на летнее время нет. */
private const val MSK_OFFSET_MINUTES = 3 * 60

private val API_MOMENT_REGEX =
    Regex("""^(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2})(?::(\d{2}))?(?:\.\d+)?\s*(Z|[+-]\d{2}:?\d{2})?$""")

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
