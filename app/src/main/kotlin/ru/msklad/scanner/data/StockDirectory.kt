package ru.msklad.scanner.data

/**
 * Справочник «остатки по складам»: отчёт по всем складам плюс вся номенклатура.
 *
 * Это не снимок двух складов перемещения ([OfflineSnapshot], [DocumentRepository.loadBase]) — тот лёгкий и
 * грузится часто. Справочник тяжёлый: тысячи позиций и все склады, поэтому загружается только по запросу
 * из настроек (кнопка «Загрузить остатки по складам»), лежит отдельно от снимка и дальше читается из памяти.
 * Нужен для универсального поиска по всей номенклатуре и списка складов с количеством по выбранной позиции.
 */

/** Позиция номенклатуры в справочнике: реквизиты для поиска и остаток по каждому складу. */
data class StockItem(
    val href: String = "",
    val name: String = "",
    val code: String = "",
    val article: String = "",
    /** Все штрихкоды товара — в формате API 1.2 (объекты с полем формата, см. `DocumentRepository.cardBarcodes`). */
    val barcodes: List<String> = emptyList(),
    val uom: String = "",
    /** Тип сущности для meta-ссылки: product, variant, consignment. */
    val metaType: String = "product",
    /** Остаток по складам: href склада → количество. Склады с нулевым и отрицательным остатком не хранятся. */
    val stores: Map<String, Double> = emptyMap(),
    /**
     * Остаток по ячейкам: id ячейки → количество (только положительные). Ячейка принадлежит складу,
     * см. [StockDirectory.slots]. Пусто — товар лежит вне ячеек или у склада нет адресного хранения.
     */
    val cells: Map<String, Double> = emptyMap(),
) {
    val barcode: String get() = barcodes.firstOrNull().orEmpty()
    val allBarcodes: List<String> get() = barcodes
}

/**
 * Весь справочник разом: склады (для названий) и номенклатура с остатками.
 *
 * Поиск идёт по индексу, который строится один раз на объект (как в [OfflineSnapshot]). Поле с индексом
 * `@Transient`: Gson пишет в файл все поля объекта, а делегат `by lazy` уехал бы туда как `index$delegate`
 * и сломал обратное чтение.
 */
data class StockDirectory(
    val schema: Int = SCHEMA,
    val savedAt: Long = 0L,
    val stores: List<StoreRef> = emptyList(),
    val items: List<StockItem> = emptyList(),
    /** Ячейки складов (адресное хранение): id, склад, имя. Пусто — ячеек нет ни у одного склада. */
    val slots: List<SlotRef> = emptyList(),
) {
    val hasData: Boolean get() = items.isNotEmpty()

    fun storeName(href: String): String =
        stores.firstOrNull { it.href == href }?.name?.takeIf { it.isNotBlank() } ?: ""

    /** Имя ячейки по её id; пусто, если ячейки в справочнике нет. */
    fun slotName(id: String): String = slotsById[id]?.name.orEmpty()

    /**
     * Ячейки, где лежит позиция на складе: имя ячейки и количество, сначала большие остатки.
     * Пусто — на этом складе позиция лежит вне ячеек (или ячеек нет).
     */
    fun cellsFor(item: StockItem, storeHref: String): List<CellStock> =
        item.cells.mapNotNull { (slotId, quantity) ->
            val slot = slotsById[slotId] ?: return@mapNotNull null
            if (slot.storeHref != storeHref) return@mapNotNull null
            CellStock(name = slot.name.ifBlank { "—" }, quantity = quantity)
        }.sortedByDescending { it.quantity }

    @Transient
    private var cachedSlotsById: Map<String, SlotRef>? = null

    private val slotsById: Map<String, SlotRef>
        get() = cachedSlotsById ?: slots.filter { it.id.isNotBlank() }.associateBy { it.id }
            .also { cachedSlotsById = it }

    /**
     * Точное совпадение: штрихкод → код → артикул → часть названия. Так же ищет ручной ввод на главном экране.
     * Пустой запрос и пустой справочник дают `null`.
     */
    fun find(query: String): StockItem? {
        val key = normalizeCode(query)
        if (key.isEmpty()) return null
        val idx = index
        idx.byBarcode[key]?.let { return it }
        idx.byCode[key]?.let { return it }
        idx.byArticle[key]?.let { return it }
        return items.firstOrNull { normalizeCode(it.name) == key }
            ?: items.firstOrNull { normalizeCode(it.name).contains(key) }
    }

    /**
     * Универсальный поиск с автодополнением: штрихкод, код, артикул или любая часть названия.
     * Пробелы и регистр не важны. Сначала точные совпадения, затем начало кода/названия, затем вхождение.
     * Пустой запрос возвращает первые [limit] позиций — список для глаза.
     */
    fun search(query: String, limit: Int = MAX_SEARCH): List<StockItem> {
        val key = normalizeCode(query)
        if (key.isEmpty()) return items.take(limit)
        // Многословный запрос: слова в любом порядке и в любом поле.
        // «СИНИЙ карандаш» должно найти «Карандаш синий».
        val tokens = query.split(Regex("\\s+")).map(::normalizeCode).filter { it.isNotEmpty() }
        val scored = ArrayList<Pair<Int, StockItem>>()
        for (entry in index.entries) {
            val score = score(entry, key) ?: scoreTokens(entry, tokens) ?: continue
            scored += score to entry.item
        }
        return scored
            .sortedWith(
                compareBy<Pair<Int, StockItem>>(
                    { it.first },
                    { it.second.name.lowercase() },
                    { it.second.code },
                )
            )
            .take(limit)
            .map { it.second }
    }

    private fun score(entry: Entry, key: String): Int? = when {
        entry.barcodes.any { it == key } -> 0
        entry.code.isNotEmpty() && entry.code == key -> 0
        entry.article.isNotEmpty() && entry.article == key -> 0
        entry.name == key -> 1
        entry.code.startsWith(key) -> 1
        entry.name.startsWith(key) -> 2
        entry.article.startsWith(key) -> 2
        entry.barcodes.any { it.startsWith(key) } -> 2
        entry.name.contains(key) -> 3
        entry.code.contains(key) -> 3
        entry.article.contains(key) -> 3
        entry.barcodes.any { it.contains(key) } -> 3
        else -> null
    }

    /** Все слова запроса (каждое — часть какого-либо поля) встречаются в позиции. */
    private fun scoreTokens(entry: Entry, tokens: List<String>): Int? {
        if (tokens.size < 2) return null
        val all = listOf(entry.name, entry.code, entry.article) + entry.barcodes
        val found = tokens.all { token -> all.any { it.contains(token) } }
        return if (found) 4 else null
    }

    private class Entry(
        val item: StockItem,
        val name: String,
        val code: String,
        val article: String,
        val barcodes: List<String>,
    )

    private class SearchIndex(items: List<StockItem>) {
        val entries: List<Entry> = items.map { item ->
            Entry(
                item = item,
                name = normalizeCode(item.name),
                code = normalizeCode(item.code),
                article = normalizeCode(item.article),
                barcodes = item.allBarcodes.map(::normalizeCode).filter { it.isNotEmpty() },
            )
        }
        val byBarcode: HashMap<String, StockItem> = HashMap(entries.size * 2)
        val byCode: HashMap<String, StockItem> = HashMap(entries.size)
        val byArticle: HashMap<String, StockItem> = HashMap(entries.size / 4)

        init {
            for (entry in entries) {
                for (barcode in entry.barcodes) byBarcode.putIfAbsent(barcode, entry.item)
                if (entry.code.isNotEmpty()) byCode.putIfAbsent(entry.code, entry.item)
                if (entry.article.isNotEmpty()) byArticle.putIfAbsent(entry.article, entry.item)
            }
        }
    }

    @Transient
    private var cachedIndex: SearchIndex? = null

    private val index: SearchIndex
        get() = cachedIndex ?: SearchIndex(items).also { cachedIndex = it }

    companion object {
        /** 3 — у позиций появились остатки по ячейкам ([StockItem.cells]), у справочника — [slots]. */
        const val SCHEMA = 3
        const val MAX_SEARCH = 100
    }
}

/** Ячейка позиции в окне поиска: имя ячейки и остаток в ней. */
data class CellStock(
    val name: String = "",
    val quantity: Double = 0.0,
)

/** Строка «сколько этого товара на складе» для окна под полем ввода. */
data class StoreStock(
    val href: String = "",
    val name: String = "",
    val quantity: Double = 0.0,
    val isSource: Boolean = false,
    val isTarget: Boolean = false,
)

/**
 * Логика окна «все склады позиции»: её можно проверить тестами без Android.
 *
 * Количество берётся из загруженного отчёта «остатки по складам», а для склада-источника и склада-получателя
 * перемещения — с учётом журнала (как живой остаток в [OfflineSnapshot.liveItems]): оприходование и списание
 * меняют остаток склада-источника, перемещение — ещё и остаток склада-получателя.
 */
object StockDirectoryQuery {

    /**
     * Склады, где хранится позиция: все с ненулевым остатком плюс исходный и целевой склады перемещения
     * (даже если после правок журнала остаток там стал нулевым — видно, что сканы его использовали).
     * Порядок: исходный, целевой, остальные — по убыванию количества.
     */
    fun storesFor(
        item: StockItem,
        directory: StockDirectory,
        snapshot: OfflineSnapshot,
        sourceHref: String? = null,
        targetHref: String? = null,
    ): List<StoreStock> {
        val journal = snapshot.entries.filter { it.productHref == item.href }
        val sourceDelta = journal.sumOf { it.sourceEffect() }
        val targetDelta = journal.sumOf { it.targetEffect() }

        val hrefs = LinkedHashSet<String>()
        hrefs += item.stores.keys
        sourceHref?.let { hrefs += it }
        targetHref?.let { hrefs += it }

        return hrefs.mapNotNull { href ->
            val isSource = sourceHref != null && href == sourceHref
            val isTarget = targetHref != null && href == targetHref
            var quantity = item.stores[href] ?: 0.0
            if (isSource) quantity += sourceDelta
            if (isTarget) quantity += targetDelta
            if (quantity <= StockGuard.EPSILON && !isSource && !isTarget) return@mapNotNull null
            StoreStock(
                href = href,
                name = directory.storeName(href),
                quantity = quantity,
                isSource = isSource,
                isTarget = isTarget,
            )
        }.sortedWith(
            compareBy<StoreStock>(
                { if (it.isSource) 0 else if (it.isTarget) 1 else 2 },
                { -it.quantity },
                { it.name.lowercase() },
            )
        )
    }

    /**
     * href склада в справочнике: по ссылке из документа (надёжно), иначе по имени из снимка
     * (снимок хранит только названия складов перемещения).
     */
    fun resolveStore(directory: StockDirectory, href: String?, name: String): String? {
        if (!href.isNullOrBlank() && directory.stores.any { it.href == href }) return href
        if (name.isBlank()) return null
        return directory.stores.firstOrNull { it.name.equals(name, ignoreCase = true) }?.href
    }
}
