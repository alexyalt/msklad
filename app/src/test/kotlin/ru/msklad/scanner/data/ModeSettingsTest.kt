package ru.msklad.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Восстановление режима работы из двух флагов предпочтений (1.8.0).
 *
 * Проверяем именно то, на чём легко сломаться: старый снапшот настроек писал только `offline_mode`,
 * а гибрид добавляет второй флаг. Приоритет `hybrid` и запись обоих флагов — требование ТЗ (§3.4).
 */
class ModeSettingsTest {

    @Test
    fun `нет флагов — онлайн`() {
        assertEquals(Mode.ONLINE, resolveMode(offline = false, hybrid = false))
    }

    @Test
    fun `старый флаг offline_mode без гибрида даёт офлайн`() {
        // Так выглядит настройки после обновления с 1.7.0: ключа hybrid_mode в файле нет вовсе.
        assertEquals(Mode.OFFLINE, resolveMode(offline = true, hybrid = false))
    }

    @Test
    fun `гибрид имеет приоритет над офлайном`() {
        // Промежуточное состояние после включения гибрида: старый флаг ещё не переписан.
        assertEquals(Mode.HYBRID, resolveMode(offline = true, hybrid = true))
        assertEquals(Mode.HYBRID, resolveMode(offline = false, hybrid = true))
    }

    @Test
    fun `флаги пишутся парой и читаются обратно тем же режимом`() {
        for (mode in Mode.entries) {
            val (offline, hybrid) = flagsOf(mode)
            assertEquals("режим $mode не восстановился", mode, resolveMode(offline, hybrid))
        }
    }

    @Test
    fun `в гибриде и офлайне есть локальные остатки, в онлайне нет`() {
        assertFalse(Mode.ONLINE.usesLocalStock)
        assertTrue(Mode.OFFLINE.usesLocalStock)
        assertTrue(Mode.HYBRID.usesLocalStock)
    }

    @Test
    fun `выгрузка в фоне только в гибриде`() {
        assertTrue(Mode.HYBRID.autoPush)
        assertFalse(Mode.OFFLINE.autoPush)
        assertFalse(Mode.ONLINE.autoPush)
    }

    @Test
    fun `лимит журнала приводится к границам 50 до 500`() {
        assertEquals(JOURNAL_LIMIT_DEFAULT, normalizeJournalLimit(null))
        assertEquals(JOURNAL_LIMIT_MIN, normalizeJournalLimit(0))
        assertEquals(JOURNAL_LIMIT_MIN, normalizeJournalLimit(-100))
        assertEquals(JOURNAL_LIMIT_MIN, normalizeJournalLimit(49))
        assertEquals(50, normalizeJournalLimit(50))
        assertEquals(321, normalizeJournalLimit(321))
        assertEquals(JOURNAL_LIMIT_MAX, normalizeJournalLimit(500))
        assertEquals(JOURNAL_LIMIT_MAX, normalizeJournalLimit(9_999))
    }
}
