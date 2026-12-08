package ru.msklad.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Планировщик гибрида: debounce, размер порции, лимит сверки, backoff (§8.9). */
class HybridSchedulerTest {

    @Test
    fun `серия сканов склеивается в одну порцию`() {
        val scheduler = HybridScheduler()
        val start = 1_000_000L
        // Пять сканов подряд с интервалом 300 мс: цикл не должен срабатывать между ними.
        for (i in 0 until 5) {
            scheduler.onScan(start + i * 300)
            assertFalse("цикл не должен стартовать сразу после скана", scheduler.quiet(start + i * 300))
        }
        // Через 1.2 с после последнего скана — можно выгружать.
        assertTrue(scheduler.quiet(start + 5 * 300 + HybridTuning.DEBOUNCE_MS))
    }

    @Test
    fun `без сканов цикл не ждёт`() {
        assertTrue(HybridScheduler().quiet(0))
    }

    @Test
    fun `порция выгрузки не больше CHUNK`() {
        val scheduler = HybridScheduler()
        assertEquals(0, scheduler.chunkOf(0))
        assertEquals(2, scheduler.chunkOf(2))
        assertEquals(HybridTuning.CHUNK, scheduler.chunkOf(100))
    }

    @Test
    fun `за цикл сверяется не больше REFRESH_LIMIT товаров и курсор идёт по кругу`() {
        val scheduler = HybridScheduler()
        val candidates = (1..10).map { "href-$it" }

        val first = scheduler.pickForRefresh(candidates)
        assertEquals(HybridTuning.REFRESH_LIMIT, first.size)
        assertEquals("href-1", first.first())

        val second = scheduler.pickForRefresh(candidates)
        assertEquals(HybridTuning.REFRESH_LIMIT, second.size)
        // Курсор сдвинулся: второй цикл начинает с тех, кого давно не проверяли.
        assertFalse(first.toSet().containsAll(second))

        // За несколько циклов обходим весь список.
        val seen = (first + second).toMutableSet()
        repeat(2) { seen.addAll(scheduler.pickForRefresh(candidates)) }
        assertEquals(candidates.toSet(), seen)
    }

    @Test
    fun `в сверку не попадают пустые href и дубликаты`() {
        val scheduler = HybridScheduler()
        val picked = scheduler.pickForRefresh(listOf("", "a", "a", "b", " "))
        assertEquals(listOf("a", "b"), picked)
    }

    @Test
    fun `после серии отказов сервера включается пауза`() {
        val scheduler = HybridScheduler()
        val now = 5_000_000L
        scheduler.onServerRejects(now)
        assertFalse(scheduler.backoffActive(now))
        scheduler.onServerRejects(now)
        assertTrue(scheduler.backoffActive(now))
        assertTrue(scheduler.backoffActive(now + HybridTuning.BACKOFF_MS - 1))
        assertFalse(scheduler.backoffActive(now + HybridTuning.BACKOFF_MS))
    }

    @Test
    fun `успешный цикл снимает паузу`() {
        val scheduler = HybridScheduler()
        val now = 7_000_000L
        repeat(3) { scheduler.onServerRejects(now) }
        assertTrue(scheduler.backoffActive(now))
        scheduler.onSuccess()
        assertFalse(scheduler.backoffActive(now))
        assertEquals(0, scheduler.failures)
    }
}
