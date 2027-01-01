package ru.msklad.scanner.data

/**
 * Режимы работы приложения (1.17.0):
 *
 * INVENTORY — «Инвентаризация»: вся прежняя логика — один склад-источник и один склад-получатель
 *   (документ-заготовка «Перемещение», «Оприходование», «Списание»), один документ до синхронизации.
 * RELOCATION — «Перемещения»: несколько документов перемещения в одной оффлайн-сессии по разным
 *   парам складов (и по разным ячейкам одного склада), документы создаются в МойСклад при синхронизации.
 *
 * Значение хранится в настройках под ключом `work_mode` (см. [SettingsStore]).
 */
enum class WorkMode(val key: String) {
    INVENTORY("inventory"),
    RELOCATION("relocation");

    companion object {
        /** Разбор значения из настроек: неизвестное или пустое — прежний режим «Инвентаризация». */
        fun fromKey(raw: String?): WorkMode =
            entries.firstOrNull { it.key == raw } ?: INVENTORY
    }
}

/**
 * Кто отправил строку в МойСклад: ручной ввод, сканер или авто-подбор (1.17.0).
 *
 * Нужен только для авто-подбора в режиме «Перемещения»: строки, уже выбранные вручную или сканером,
 * авто-подбор не трогает. В старых записях журнала поле отсутствует — Gson подставит `null`,
 * поэтому читать через [of].
 */
enum class LineOrigin { MANUAL, SCAN, AUTO }

/**
 * Поля строки журнала для режима «Перемещения» (1.17.0). Живут в отдельных необязательных полях
 * [JournalEntry], чтобы формат снимка инвентаризации не менялся: у строк инвентаризации они пустые.
 *
 * [docKey] — какому документу перемещения принадлежит строка в оффлайн-сессии ([MoveDoc.key]).
 * [targetSlotHref] — ячейка склада-получателя (`…/entity/store/{склад}/slots/{ячейка}`): у перемещения
 *   ячейки две (sourceSlot и targetSlot), а `slotHref` строки — это прежняя ячейка списания/оприходования.
 */
data class MoveLine(
    val docKey: String = "",
    val targetSlotHref: String = "",
    val origin: LineOrigin? = null,
)

/** Производные поля строки для перемещения: пустые, если строку создала инвентаризация. */
val JournalEntry.moveLine: MoveLine
    get() = MoveLine(
        docKey = moveDocKey,
        targetSlotHref = moveTargetSlotHref,
        origin = moveOrigin,
    )

/** Строка принадлежит документу перемещения [docKey]? Строки инвентаризации не принадлежат никому. */
fun JournalEntry.belongsTo(docKey: String): Boolean =
    moveDocKey.isNotBlank() && moveDocKey == docKey

/** Происхождение строки: у старых записей журнала его нет — считаем ручным вводом. */
val JournalEntry.origin: LineOrigin
    get() = moveOrigin ?: LineOrigin.MANUAL

/**
 * Документ перемещения оффлайн-сессии (1.17.0): пара «склад-источник → склад-получатель» (или тот же
 * склад) плюс, при желании, ячейки источника и получателя.
 *
 * Один и тот же маршрут в сессии — один документ ([key]): строки по склад 1 → склад 2 копятся в один
 * документ, пока он не синхронизирован. [remoteId] и [remoteName] заполняются после синхронизации:
 * документ уже создан в МойСкладе, повторно его не создаём.
 */
data class MoveDoc(
    val key: String = "",
    val sourceStoreHref: String = "",
    val sourceStoreName: String = "",
    val targetStoreHref: String = "",
    val targetStoreName: String = "",
    val sourceSlotHref: String = "",
    val sourceSlotName: String = "",
    val targetSlotHref: String = "",
    val targetSlotName: String = "",
    val createdAt: Long = 0L,
    val remoteId: String = "",
    val remoteName: String = "",
    val remoteMoment: String = "",
) {
    /** Маршрут задан целиком: оба склада известны. */
    val isComplete: Boolean
        get() = sourceStoreHref.isNotBlank() && targetStoreHref.isNotBlank()

    val isSynced: Boolean
        get() = remoteId.isNotBlank()

    /** Подпись для списка документов: `Склад А [ячейка] → Склад Б [ячейка]`. */
    fun route(): String {
        val from = sourceStoreName.ifBlank { "?" } + sourceSlotLabel(sourceSlotName)
        val to = targetStoreName.ifBlank { "?" } + targetSlotLabel(targetSlotName)
        return "$from $ARROW $to"
    }
}

private const val ARROW = "→"

internal fun sourceSlotLabel(name: String): String =
    if (name.isBlank()) "" else " [$name]"

internal fun targetSlotLabel(name: String): String =
    if (name.isBlank()) "" else " [$name]"

/**
 * Ключ документа перемещения по маршруту: склад-источник, склад-получатель и обе ячейки.
 * Разные ячейки одного и того же склада (склад 2 → склад 2, ячейка A → ячейка B) — разные документы.
 */
object MoveDocKey {
    fun of(
        sourceStoreHref: String,
        targetStoreHref: String,
        sourceSlotId: String = "",
        targetSlotId: String = "",
    ): String = listOf(sourceStoreHref, targetStoreHref, sourceSlotId, targetSlotId)
        .map { uuidOf(it).orEmpty().ifBlank { it.substringBefore('?').substringAfterLast('/') } }
        .joinToString("|") { it.ifBlank { "-" } }

    /** Ключ документа по его маршруту. */
    fun of(doc: MoveDoc): String = of(doc.sourceStoreHref, doc.targetStoreHref, doc.sourceSlotHref, doc.targetSlotHref)

    /** Ключ по полям строки журнала: документ строки, если он указан, иначе — прежний маршрут-заглушка. */
    fun of(entry: JournalEntry): String = entry.moveDocKey.ifBlank { INVENTORY_KEY }

    /** Ключ строк инвентаризации: у них документа перемещения нет. */
    const val INVENTORY_KEY = ""
}
