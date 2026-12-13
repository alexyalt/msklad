package ru.msklad.scanner.data

/**
 * Окно «позиции склада»: список товаров, которые физически лежат на выбранном складе.
 *
 * Логика вынесена из экрана, чтобы её можно было проверить юнит-тестами без Android:
 * экран только рисует то, что вернули [items] и [filter].
 */
object StorePicker {

    /**
     * Позиции склада с положительным живым остатком (база плюс всё, что уже в журнале).
     *
     * [onTarget] — смотрим склад-получатель вместо склада-источника. Порядок — по названию:
     * список открывают, чтобы найти товар глазами, а не чтобы увидеть его в порядке базы.
     */
    fun items(snapshot: OfflineSnapshot, onTarget: Boolean): List<OfflineItem> =
        snapshot.liveItems()
            .asSequence()
            .filter { quantity(it, onTarget) > StockGuard.EPSILON }
            .sortedWith(compareBy({ it.name.lowercase() }, { it.code }))
            .toList()

    /** Живой остаток позиции на выбранной стороне перемещения. */
    fun quantity(item: OfflineItem, onTarget: Boolean): Double =
        if (onTarget) item.targetQty else item.sourceQty

    /**
     * Универсальный поиск по вводу: код, артикул, любой штрихкод или любая часть названия.
     *
     * Пробелы и регистр не важны — «синий карандаш» и «синийкарандаш» ищут одно и то же.
     * Пустой запрос возвращает список как есть.
     */
    fun filter(items: List<OfflineItem>, query: String): List<OfflineItem> {
        val key = normalizeCode(query)
        if (key.isEmpty()) return items
        return items.filter { item -> matches(item, key) }
    }

    private fun matches(item: OfflineItem, key: String): Boolean =
        normalizeCode(item.name).contains(key) ||
            normalizeCode(item.code).contains(key) ||
            normalizeCode(item.article).contains(key) ||
            item.allBarcodes.any { normalizeCode(it).contains(key) }
}

/**
 * Ограничение остатка склада-источника: нельзя увести больше, чем там есть.
 *
 * Проверка локальная и живёт рядом с живым остатком: строка журнала сама уменьшает остаток,
 * поэтому десять сканов по одному штуке при остатке пять упираются в предел на шестом,
 * ещё до отправки на сервер.
 */
object StockGuard {

    const val EPSILON = 1e-9

    /** Сколько товара доступно к списанию с источника прямо сейчас. */
    fun available(snapshot: OfflineSnapshot, href: String): Double =
        snapshot.liveSourceQty(href).coerceAtLeast(0.0)

    /** Превышает ли запрошенное количество остаток источника. */
    fun exceeds(snapshot: OfflineSnapshot, href: String, quantity: Double): Boolean =
        quantity > available(snapshot, href) + EPSILON

    /**
     * Предел для уже существующей строки журнала: её собственное количество возвращается
     * в остаток, поэтому увеличить строку можно до «живой остаток + то, что в ней уже стоит».
     */
    fun limit(snapshot: OfflineSnapshot, href: String, ownQuantity: Double): Double =
        (snapshot.liveSourceQty(href) + ownQuantity).coerceAtLeast(0.0)
}
