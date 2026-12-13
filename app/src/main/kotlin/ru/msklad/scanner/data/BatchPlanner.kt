package ru.msklad.scanner.data

/**
 * Пакетная отправка: сколько товаров и в каком количестве должно оказаться в документе.
 *
 * Логика вынесена из сетевого слоя, чтобы её можно было проверить unit-тестами без Android
 * и без МойСклад: ошибка в слиянии количеств — это испорченная накладная на реальном складе.
 *
 * Главное правило — **целевое количество считается от базовой величины, а не приращением**.
 * База (сколько товара лежало в документе до наших правок) запоминается в строке журнала при
 * первой отправке, поэтому повторная отправка того же товара даёт то же самое число: сеть и
 * ретраи не могут удвоить количество. Приращение («серверное + наше») таким свойством не
 * обладает и после частичного сбоя портит документ.
 */
object BatchPlanner {

    /** Суммирует количества строк журнала по товару (порядок — как в журнале). */
    fun aggregate(entries: List<JournalEntry>): LinkedHashMap<String, Double> {
        val result = LinkedHashMap<String, Double>()
        for (entry in entries) {
            if (entry.productHref.isBlank() || entry.quantity <= 0.0) continue
            result[entry.productHref] = (result[entry.productHref] ?: 0.0) + entry.quantity
        }
        return result
    }

    /** База по товару из строк журнала: первая сохранённая величина, иначе `null` (ещё не отправляли). */
    fun baselineOf(entries: List<JournalEntry>, href: String): Double? =
        entries.firstOrNull { it.productHref == href && it.baseline != null }?.baseline

    /**
     * Целевое количество по товару: база плюс весь журнал. Значение абсолютное, поэтому его
     * можно отправлять повторно без риска накопить лишнее.
     */
    fun targets(
        baseline: Map<String, Double>,
        journal: Map<String, Double>,
    ): Map<String, Double> {
        val result = HashMap<String, Double>(baseline.size + journal.size)
        result.putAll(baseline)
        for ((href, quantity) in journal) {
            result[href] = (result[href] ?: 0.0) + quantity
        }
        return result
    }

    /**
     * Товары, доставка которых подтверждена: на сервере лежит не меньше ожидаемого.
     * Сравнение с допуском — количества в документе дробные и округляются на стороне сервера.
     */
    fun delivered(expected: Map<String, Double>, actual: Map<String, Double>): Set<String> =
        expected.entries
            .filter { (href, want) -> reached(actual[href] ?: 0.0, want) }
            .map { it.key }
            .toSet()

    /** Товары, которым ещё нужна запись: всего из [wanted] минус уже доехавшее. */
    fun pending(wanted: Map<String, Double>, actual: Map<String, Double>): Map<String, Double> =
        wanted.filter { (href, want) -> !reached(actual[href] ?: 0.0, want) }

    /** Достигнуто ли целевое количество с учётом допуска. */
    fun reached(onServer: Double, want: Double): Boolean =
        onServer + TOLERANCE >= want

    /** Разбивает товары на пачки для запросов: ключ — товар, значение — целевое количество. */
    fun chunks(quantities: Map<String, Double>, batchSize: Int): List<Map<String, Double>> {
        val size = batchSize.coerceAtLeast(1)
        val result = mutableListOf<Map<String, Double>>()
        var current = LinkedHashMap<String, Double>()
        for ((href, quantity) in quantities) {
            current[href] = quantity
            if (current.size >= size) {
                result.add(current)
                current = LinkedHashMap()
            }
        }
        if (current.isNotEmpty()) result.add(current)
        return result
    }

    /**
     * Допуск сверки. `quantity` в МойСклад хранится с точностью до тысячных, и сервер округляет
     * присланное значение; при строгом сравнении весовой товар навсегда остаётся «не доставлен».
     */
    const val TOLERANCE = 1e-3
}
