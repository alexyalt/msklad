package ru.msklad.scanner.data

/**
 * Планировщик фонового цикла гибрида — чистая логика, без корутин и Android.
 *
 * Правила (ТЗ, §4.6):
 * - один цикл = одна порция выгрузки (≤ [HybridTuning.CHUNK] строк) + одна порция сверки
 *   (≤ [HybridTuning.REFRESH_LIMIT] товаров);
 * - серия сканов склеивается в одну порцию: выгружаем не раньше [HybridTuning.DEBOUNCE_MS] после
 *   последнего скана;
 * - после серии отказов сервера — пауза [HybridTuning.BACKOFF_MS], чтобы не долбить сервер каждые
 *   20 секунд;
 * - товары под сверку обходятся курсором по кругу, чтобы за несколько циклов обойти всех.
 */
class HybridScheduler(
    private val debounceMs: Long = HybridTuning.DEBOUNCE_MS,
    private val chunk: Int = HybridTuning.CHUNK,
    private val refreshLimit: Int = HybridTuning.REFRESH_LIMIT,
    private val backoffMs: Long = HybridTuning.BACKOFF_MS,
    private val failureThreshold: Int = 2,
) {
    private var lastScanAt: Long? = null
    private var backoffUntil = 0L
    private var cursor = 0

    /** Сколько отказов сервера подряд было с последнего успеха. */
    var failures: Int = 0
        private set

    fun onScan(now: Long) {
        lastScanAt = now
    }

    /** Пауза после последнего скана выдержана (или сканов ещё не было). */
    fun quiet(now: Long): Boolean = lastScanAt?.let { now - it >= debounceMs } ?: true

    /** Сколько строк можно взять в порцию выгрузки. */
    fun chunkOf(available: Int): Int = minOf(maxOf(available, 0), chunk)

    /**
     * Сколько товаров сверять за цикл, начиная с курсора. Курсор сдвигается на длину результата,
     * поэтому следующий цикл начнёт с тех, кого давно не проверяли.
     */
    fun pickForRefresh(candidates: List<String>, limit: Int = refreshLimit): List<String> {
        val unique = candidates.filter { it.isNotBlank() }.distinct()
        if (unique.isEmpty()) return emptyList()
        val size = minOf(maxOf(limit, 0), unique.size)
        if (size == 0) return emptyList()
        val start = cursor % unique.size
        val picked = (0 until size).map { unique[(start + it) % unique.size] }
        cursor = (start + size) % unique.size
        return picked
    }

    fun backoffActive(now: Long): Boolean = now < backoffUntil

    /** Сервер отказывает (429/5xx/нет сети). После [failureThreshold] отказов подряд — пауза. */
    fun onServerRejects(now: Long) {
        failures++
        if (failures >= failureThreshold) backoffUntil = now + backoffMs
    }

    fun onSuccess() {
        failures = 0
        backoffUntil = 0L
    }

    fun reset() {
        lastScanAt = null
        backoffUntil = 0L
        cursor = 0
        failures = 0
    }
}
