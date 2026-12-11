package ru.msklad.scanner.data

/**
 * Сведение трёх режимов работы к паре флагов в `SharedPreferences` — чистая логика без Android.
 *
 * Зачем отдельный файл: до 1.8.0 в настройках жил один флаг `offline_mode`. Гибрид добавляет
 * второй флаг `hybrid_mode`, но старые сборки о нём не знают. Поэтому храним **оба** флага
 * (`offline_mode` не удаляем) и восстанавливаем режим по правилу: `hybrid_mode` имеет приоритет.
 * Правило закреплено JVM-тестом (`ModeSettingsTest`), а не размазано по `SettingsStore`.
 */

/** Пара флагов, как она лежит в предпочтениях. `hybrid` приоритетнее `offline`. */
fun resolveMode(offline: Boolean, hybrid: Boolean): Mode = when {
    hybrid -> Mode.HYBRID
    offline -> Mode.OFFLINE
    else -> Mode.ONLINE
}

/** Флаги для записи в предпочтения по выбранному режиму. Пишутся оба — для совместимости со старыми сборками. */
fun flagsOf(mode: Mode): Pair<Boolean, Boolean> = when (mode) {
    Mode.ONLINE -> false to false
    Mode.OFFLINE -> true to false
    Mode.HYBRID -> true to true
}

/** Работает ли режим с локальной копией остатков (офлайн и гибрид). */
val Mode.usesLocalStock: Boolean get() = this != Mode.ONLINE

/** Идёт ли выгрузка очереди в фоне, без кнопки «Синхр.». */
val Mode.autoPush: Boolean get() = this == Mode.HYBRID

/** Границы лимита журнала: меньше 50 строк неудобно, больше 500 — долго читается из предпочтений. */
const val JOURNAL_LIMIT_MIN = 50
const val JOURNAL_LIMIT_MAX = 500
const val JOURNAL_LIMIT_DEFAULT = 200

/** Приводит пользовательский ввод к допустимому лимиту журнала. */
fun normalizeJournalLimit(value: Int?): Int = when {
    value == null -> JOURNAL_LIMIT_DEFAULT
    value < JOURNAL_LIMIT_MIN -> JOURNAL_LIMIT_MIN
    value > JOURNAL_LIMIT_MAX -> JOURNAL_LIMIT_MAX
    else -> value
}
