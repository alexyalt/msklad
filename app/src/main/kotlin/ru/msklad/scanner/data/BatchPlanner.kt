package ru.msklad.scanner.data

/**
 * Пакетная отправка: сколько товаров и в каком количестве должно оказаться в документе.
 *
 * Логика вынесена из сетевого слоя, чтобы её можно было проверить unit-тестами без Android
 * и без МойСклад: ошибка в слиянии количеств — это испорченная накладная на реальном складе.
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

    /** Ожидаемое количество в документе: серверное + наше. */
    fun expected(server: Map<String, Double>, added: Map<String, Double>): Map<String, Double> {
        val result = HashMap<String, Double>(server.size + added.size)
        result.putAll(server)
        for ((href, quantity) in added) {
            result[href] = (result[href] ?: 0.0) + quantity
        }
        return result
    }

    /**
     * Товары, доставка которых подтверждена: на сервере лежит не меньше ожидаемого.
     * Сравнение с допуском — количества в документе дробные.
     */
    fun delivered(expected: Map<String, Double>, actual: Map<String, Double>): Set<String> =
        expected.entries
            .filter { (href, want) -> (actual[href] ?: 0.0) + EPSILON >= want }
            .map { it.key }
            .toSet()

    /** Разбивает товары на пачки для запросов: ключ — товар, значение — суммарное количество. */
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

    private const val EPSILON = 1e-6
}
