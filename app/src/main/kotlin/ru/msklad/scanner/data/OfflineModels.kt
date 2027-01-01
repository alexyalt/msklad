package ru.msklad.scanner.data

/**
 * Товар локальной офлайн-базы: справочные данные и остатки на исходном и целевом складах.
 *
 * `barcodes` — все штрихкоды товара (внутренние и внешние). Поле `barcode` оставлено ради
 * совместимости со снапшотами версий до 1.8.0, где хранился только первый штрихкод.
 */
data class OfflineItem(
    val href: String = "",
    val name: String = "",
    val code: String = "",
    val article: String = "",
    val barcode: String = "",
    val barcodes: List<String> = emptyList(),
    val uom: String = "",
    /** Тип сущности для meta-ссылки: product или variant. */
    val metaType: String = "product",
    val sourceQty: Double = 0.0,
    val targetQty: Double = 0.0,
    /** Остаток по ячейкам склада-источника: id ячейки → количество (только положительные). */
    val sourceCells: Map<String, Double> = emptyMap(),
    /** Остаток по ячейкам склада-получателя: id ячейки → количество (только положительные). */
    val targetCells: Map<String, Double> = emptyMap(),
) {
    /** Все известные штрихкоды товара, включая единственный из старых снапшотов. */
    val allBarcodes: List<String>
        get() = when {
            barcodes.isNotEmpty() -> barcodes
            barcode.isNotBlank() -> listOf(barcode)
            else -> emptyList()
        }
}

/**
 * Состояние строки журнала.
 *
 * QUEUED    — накопили локально, на сервер ещё не отправляли;
 * SENT      — отправлено в документ пакетом, доставка ещё не проверена;
 * ERROR     — сервер отказал в строке (недостаточно товара, товар удалён и т.п.),
 *             строка остаётся в журнале до ручного удаления или повторной отправки;
 * CONFIRMED — доставка подтверждена чтением документа. Такие строки «запекаются» в базовый
 *             остаток и удаляются из журнала автоматически.
 */
enum class LineState { QUEUED, SENT, CONFIRMED, ERROR }

/**
 * Строка журнала операций: одно сканирование или один ручной ввод.
 *
 * Товар может встречаться несколько раз, поэтому суммировать всё в одну строку нельзя —
 * иначе не видно, что и когда было отсканировано.
 */
data class JournalEntry(
    val seq: Long = 0L,
    val code: String = "",
    val name: String = "",
    val productHref: String = "",
    val quantity: Double = 0.0,
    val docType: DocumentType = DocumentType.MOVE,
    val uom: String = "",
    val state: LineState = LineState.QUEUED,
    val error: String = "",
    val createdAt: Long = 0L,
    val sentAt: Long = 0L,
    /**
     * Количество товара в документе до наших правок («база»). Запоминается при первой отправке
     * товара и дальше не меняется: целевое количество = база + весь журнал по товару, поэтому
     * повторная отправка после сбоя сети или гибели процесса не удваивает количество.
     * `null` — товар ещё ни разу не отправляли.
     */
    val baseline: Double? = null,
    /**
     * Ячейка хранения для документов списания и оприходования: полная ссылка
     * `…/entity/store/{склад}/slots/{ячейка}` (её ждёт поле `slot` позиции в API). Пусто — перемещение
     * (ячейки позиций перемещения не задаём) или у товара на складе-источнике ячеек нет.
     */
    val slotHref: String = "",
    /**
     * Документ перемещения оффлайн-сессии (1.17.0): ключ маршрута [MoveDoc.key], которому принадлежит строка.
     * Пусто — строка инвентаризации (прежняя логика, один документ на тип). См. [WorkModes.kt].
     */
    val moveDocKey: String = "",
    /** Ячейка склада-получателя у строки перемещения (`…/entity/store/{склад}/slots/{ячейка}`); пусто — без ячейки. */
    val moveTargetSlotHref: String = "",
    /** Кто отправил строку: ручной ввод, сканер или авто-подбор; `null` у старых записей — ручной ввод. */
    val moveOrigin: LineOrigin? = null,
) {
    /** id ячейки из [slotHref]; пусто, если ячейки нет. */
    val slotId: String
        get() = if (slotHref.isBlank()) "" else slotHref.substringBefore('?').substringAfterLast('/')

    val isOpen: Boolean
        get() = state == LineState.QUEUED || state == LineState.SENT || state == LineState.ERROR

    /** Вклад строки в остаток склада-источника (для списания и перемещения — вычитание). */
    fun sourceEffect(): Double = when (docType) {
        DocumentType.MOVE, DocumentType.LOSS -> -quantity
        DocumentType.SUPPLY -> quantity
    }

    /** Вклад строки в остаток склада-получателя (есть только у перемещения). */
    fun targetEffect(): Double = if (docType == DocumentType.MOVE) quantity else 0.0
}

/**
 * Локальная база приложения: товары с остатками, журнал операций и служебные отметки.
 *
 * Модель намеренно простая и единая для всех документов:
 * - [items] — остатки такими, какими их отдал сервер при последней загрузке базы
 *   (плюс уже подтверждённые операции, они «запекаются» в базу);
 * - [entries] — журнал: всё, что отсканировано и ещё не подтверждено сервером;
 * - живой остаток = [items] + вклад строк журнала, см. [liveItems].
 *
 * Такой подход даёт одну точку правды: удаление строки из журнала автоматически
 * возвращает остаток к базовому, а подтверждение доставки переносит изменение в базу.
 */
data class OfflineSnapshot(
    val schema: Int = SCHEMA,
    val savedAt: Long = 0L,
    val sourceName: String = "",
    val targetName: String = "",
    val items: List<OfflineItem> = emptyList(),
    val entries: List<JournalEntry> = emptyList(),
    val nextSeq: Long = 1L,
    /** Ячейки складов-источника и получателя: id, склад, имя. Пусто — ячеек нет. */
    val slots: List<SlotRef> = emptyList(),
    /**
     * Документы перемещения оффлайн-сессии (1.17.0): несколько маршрутов в одной сессии.
     * Пусто — режим «Инвентаризация» (один документ на тип из настроек, как раньше).
     */
    val moveDocs: List<MoveDoc> = emptyList(),
) {
    val hasBase: Boolean get() = items.isNotEmpty()

    /** Документ перемещения сессии по ключу маршрута; null — такого документа нет. */
    fun moveDoc(key: String): MoveDoc? = moveDocs.firstOrNull { it.key == key }

    /** Строки журнала, принадлежащие документу перемещения [docKey]; пусто — документ инвентаризации. */
    fun entriesOf(docKey: String): List<JournalEntry> = entries.filter { it.belongsTo(docKey) }

    /** Имя ячейки по её id; пусто, если ячейки в снимке нет. */
    fun slotName(id: String): String = slotsById[id]?.name.orEmpty()

    /** Ячейка по её id; null — ячейки в снимке нет. */
    fun slot(id: String): SlotRef? = slotsById[id]

    /** Полная ссылка на ячейку по её id (`…/entity/store/{склад}/slots/{ячейка}`); пусто — ячейки нет. */
    fun slotHref(id: String): String = slotsById[id]?.href.orEmpty()

    /**
     * Ячейка по умолчанию для строки списания/оприходования: где на складе-источнике лежит больше всего товара.
     * Пусто — товар лежит вне ячеек (или у склада ячеек нет).
     */
    fun defaultSlotId(item: OfflineItem): String =
        item.sourceCells.entries.maxByOrNull { it.value }?.key.orEmpty()

    /**
     * Ячейка для строки списания/оприходования: выбранная в фильтре [preferred], если в ней есть остаток товара,
     * иначе ячейка по умолчанию ([defaultSlotId]).
     */
    fun slotIdFor(item: OfflineItem, preferred: String = ""): String =
        preferred.takeIf { it.isNotBlank() && (item.sourceCells[it] ?: 0.0) > StockGuard.EPSILON }
            ?: defaultSlotId(item)

    /**
     * Ячейки позиции на складе-источнике ([onTarget] = false) или получателе (true): имя ячейки и
     * остаток, сначала большие. Пусто — позиция лежит вне ячеек или ячеек у склада нет.
     */
    fun cellsFor(item: OfflineItem, onTarget: Boolean): List<CellStock> {
        val cells = if (onTarget) item.targetCells else item.sourceCells
        if (cells.isEmpty()) return emptyList()
        return cells.mapNotNull { (slotId, quantity) ->
            val slot = slotsById[slotId] ?: return@mapNotNull null
            CellStock(name = slot.name.ifBlank { "—" }, quantity = quantity)
        }.sortedByDescending { it.quantity }
    }

    @Transient
    private var cachedSlotsById: Map<String, SlotRef>? = null

    private val slotsById: Map<String, SlotRef>
        get() = cachedSlotsById ?: slots.filter { it.id.isNotBlank() }.associateBy { it.id }
            .also { cachedSlotsById = it }

    /** Открытые (не подтверждённые) строки журнала. */
    val openEntries: List<JournalEntry> get() = entries.filter { it.isOpen }

    /** Строки, которые ещё ни разу не ушли на сервер. */
    val queuedEntries: List<JournalEntry> get() = entries.filter { it.state == LineState.QUEUED }

    /** Строки, отправленные, но без подтверждения доставки. */
    val sentEntries: List<JournalEntry> get() = entries.filter { it.state == LineState.SENT }

    val errorEntries: List<JournalEntry> get() = entries.filter { it.state == LineState.ERROR }

    fun entry(seq: Long): JournalEntry? = entries.firstOrNull { it.seq == seq }

    fun addEntry(entry: JournalEntry): OfflineSnapshot =
        copy(entries = entries + entry, nextSeq = maxOf(nextSeq, entry.seq + 1))

    fun replaceEntry(entry: JournalEntry): OfflineSnapshot =
        copy(entries = entries.map { if (it.seq == entry.seq) entry else it })

    fun withoutEntry(seq: Long): OfflineSnapshot =
        copy(entries = entries.filterNot { it.seq == seq })

    fun withEntries(list: List<JournalEntry>): OfflineSnapshot = copy(entries = list)

    /**
     * Запоминает базу по товару во всех открытых строках этого документа.
     * Уже записанную базу не трогаем: она — точка отсчёта для целевого количества.
     */
    fun withBaseline(docType: DocumentType, key: String, value: Double): OfflineSnapshot =
        copy(
            entries = entries.map { entry ->
                if (entry.docType == docType && BatchPlanner.keyOf(entry) == key && entry.baseline == null) {
                    entry.copy(baseline = value)
                } else {
                    entry
                }
            }
        )

    /**
     * Переносит подтверждённую строку в базовый остаток и убирает её из журнала.
     * После этого локальный остаток не меняется: строка перестала быть «висящей».
     */
    fun baked(entry: JournalEntry): OfflineSnapshot {
        val updated = items.map { item ->
            if (item.href != entry.productHref) item else item.copy(
                sourceQty = item.sourceQty + entry.sourceEffect(),
                targetQty = item.targetQty + entry.targetEffect(),
            )
        }
        return copy(items = updated).withoutEntry(entry.seq)
    }

    /** Остатки с учётом всех строк журнала. */
    fun liveItems(): List<OfflineItem> {
        if (entries.isEmpty()) return items
        val deltas = HashMap<String, DoubleArray>()
        for (entry in entries) {
            if (entry.productHref.isBlank()) continue
            val delta = deltas.getOrPut(entry.productHref) { DoubleArray(2) }
            delta[0] += entry.sourceEffect()
            delta[1] += entry.targetEffect()
        }
        return items.map { item ->
            val delta = deltas[item.href] ?: return@map item
            item.copy(sourceQty = item.sourceQty + delta[0], targetQty = item.targetQty + delta[1])
        }
    }

    /** Живой остаток товара на складе-источнике. */
    fun liveSourceQty(href: String): Double {
        val base = items.firstOrNull { it.href == href }?.sourceQty ?: 0.0
        return base + entries.filter { it.productHref == href }.sumOf { it.sourceEffect() }
    }

    /** Живой остаток товара на складе-получателе. */
    fun liveTargetQty(href: String): Double {
        val base = items.firstOrNull { it.href == href }?.targetQty ?: 0.0
        return base + entries.filter { it.productHref == href }.sumOf { it.targetEffect() }
    }

    /**
     * Сколько товаров осталось на складе-источнике с учётом всех сканов журнала (живой остаток).
     * Нужно для счётчика в шапке: он должен уменьшаться/увеличиваться прямо во время сканирования.
     */
    fun liveSourceCount(): Int = liveItems().count { it.sourceQty > StockGuard.EPSILON }

    fun totalQuantity(type: DocumentType): Double =
        entries.filter { it.docType == type }.sumOf { it.quantity }

    fun count(type: DocumentType): Int = entries.count { it.docType == type }

    /**
     * Поиск товара в локальной базе.
     *
     * Порядок: точный штрихкод → код → артикул → (только для ручного ввода) название.
     * Сканер не ищет по названию: случайное совпадение подстроки на складе дороже,
     * чем понять, что код не найден.
     */
    fun find(query: String, allowName: Boolean = true): OfflineItem? {
        val key = normalizeCode(query)
        if (key.isEmpty()) return null
        val index = index
        index.byBarcode[key]?.let { return it }
        index.byCode[key]?.let { return it }
        index.byArticle[key]?.let { return it }
        if (!allowName) return null
        return items.firstOrNull { normalizeCode(it.name).contains(key) }
    }

    /**
     * Индекс поиска строится один раз на снимок.
     *
     * Поле обязано быть transient: Gson пишет в файл все поля объекта, и делегат `by lazy`
     * уезжал туда как `index$delegate`. После этого снимок не читался обратно ни разу —
     * `fromJson` падал на разборе делегата, ошибка глушилась, и база возвращалась пустой.
     */
    @Transient
    private var cachedIndex: SearchIndex? = null

    private val index: SearchIndex
        get() = cachedIndex ?: SearchIndex(items).also { cachedIndex = it }

    private class SearchIndex(items: List<OfflineItem>) {
        val byBarcode = HashMap<String, OfflineItem>(items.size * 2)
        val byCode = HashMap<String, OfflineItem>(items.size)
        val byArticle = HashMap<String, OfflineItem>(items.size / 4)

        init {
            for (item in items) {
                for (barcode in item.allBarcodes) {
                    val key = normalizeCode(barcode)
                    if (key.isNotEmpty()) byBarcode.putIfAbsent(key, item)
                }
                val code = normalizeCode(item.code)
                if (code.isNotEmpty()) byCode.putIfAbsent(code, item)
                val article = normalizeCode(item.article)
                if (article.isNotEmpty()) byArticle.putIfAbsent(article, item)
            }
        }
    }

    companion object {
        const val SCHEMA = 3
    }
}

/** Приведение кода к сравнимому виду: без пробелов, регистр не важен. */
fun normalizeCode(raw: String): String = raw
    .replace("\u00A0", "")
    .replace("\u200B", "")
    .filterNot { it.isWhitespace() }
    .trim()
    .lowercase()
