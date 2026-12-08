package ru.msklad.scanner.data

/**
 * Режим работы приложения (1.8.0). Режимы взаимоисключающие: ровно один активен в любой момент.
 *
 * - [ONLINE] — каждая позиция сразу уходит в МойСклад;
 * - [OFFLINE] — позиция попадает в локальную очередь, сеть только по кнопке «Синхр.»;
 * - [HYBRID] — сканирование как в офлайне, но выгрузка очереди и сверка остатков идут в фоне.
 */
enum class Mode { ONLINE, OFFLINE, HYBRID }

/** Уровень предупреждения гибрида: влияет на цвет и на звук. */
enum class AlertLevel { ERROR, WARN, INFO }

/** Источник предупреждения: выгрузка, расхождение остатков, сверка, переключение режима. */
enum class AlertKind { PUSH, DRIFT, SYNC, MODE }

/**
 * Одно предупреждение для карточки и шторки. Живёт только в памяти: после перезапуска
 * восстанавливается лишь сводка последней синхронизации (как и до 1.8.0).
 */
data class HybridAlert(
    val id: Long,
    val at: Long,
    val level: AlertLevel,
    val kind: AlertKind,
    val title: String,
    val lines: List<String> = emptyList(),
    val sound: Boolean = false,
)

/** Состояние гибрида для строки статуса и селектора режима. */
data class HybridState(
    val mode: Mode = Mode.ONLINE,
    val busy: Boolean = false,
    val at: Long = 0L,
    val pushed: Int = 0,
    val refreshed: Int = 0,
    val changes: Int = 0,
    val pending: Int = 0,
    val error: String = "",
)

/**
 * Тайминги гибрида. Значения из ТЗ (`docs/TZ.md`, раздел про гибрид) — менять только вместе с ним.
 */
object HybridTuning {
    /** Цикл фонового воркера, когда очередь пуста. */
    const val INTERVAL_MS = 20_000L

    /** Пауза после скана: серия сканов уходит одной порцией. */
    const val DEBOUNCE_MS = 1_200L

    /** Строк очереди за один заход. */
    const val CHUNK = 3

    /** Товаров сверяем за цикл. */
    const val REFRESH_LIMIT = 6

    /** Последних записей журнала под наблюдением. */
    const val WATCH_JOURNAL = 40

    /** 5 мин: снапшоту можно доверять для проверки остатка при выгрузке. */
    const val STOCK_TRUST_MS = 300_000L

    /** 3 мин: окно «отчёт ещё не увидел нашу строку». */
    const val OWN_GRACE_MS = 180_000L

    /** Пауза после серии отказов сервера. */
    const val BACKOFF_MS = 60_000L

    /** Сколько предупреждений держим в памяти. */
    const val MAX_ALERTS = 50

    /** Сколько предупреждений отдаём на экран. */
    const val SCREEN_ALERTS = 20

    /** Допуск сравнения остатков. */
    const val EPS = 1e-6

    /** Одинаковое расхождение по одному товару не поднимаем повторно в течение 10 минут. */
    const val ALERT_DEDUP_MS = 600_000L

    /** Строк в предупреждении: WARN и INFO. */
    const val WARN_LINES = 5
    const val INFO_LINES = 3
}
