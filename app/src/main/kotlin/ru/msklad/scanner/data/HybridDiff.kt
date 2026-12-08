package ru.msklad.scanner.data

import kotlin.math.abs

/** Сторона склада в документе: источник («Откуда») и получатель («Куда»). */
enum class Side { SOURCE, TARGET }

/** Остаток пары складов: база снапшота или свежий остаток из отчёта. */
data class StockPair(val source: Double, val target: Double) {
    fun of(side: Side): Double = when (side) {
        Side.SOURCE -> source
        Side.TARGET -> target
    }
}

/**
 * Наше собственное движение по товару.
 *
 * [confirmed] = true — сервер строку принял (строка «запеклась» в базовый остаток снапшота,
 * отчёт мог её ещё не увидеть). [confirmed] = false — исход неизвестен: строка осталась в очереди
 * с меткой [PendingLine.delivery], сервер мог её уже применить.
 */
data class OwnMove(
    val productHref: String,
    val type: DocumentType,
    val quantity: Double,
    val at: Long,
    val confirmed: Boolean,
)

/** Вклад нашего движения в остаток стороны склада (знак учтён). */
fun OwnMove.effect(side: Side): Double = when (side) {
    Side.SOURCE -> when (type) {
        DocumentType.MOVE -> -quantity
        DocumentType.SUPPLY -> quantity
        DocumentType.LOSS -> -quantity
    }
    Side.TARGET -> if (type == DocumentType.MOVE) quantity else 0.0
}

fun PendingLine.asMove(at: Long, confirmed: Boolean): OwnMove =
    OwnMove(productHref = productHref, type = type, quantity = quantity, at = at, confirmed = confirmed)

/** Одно необъяснённое расхождение по конкретному товару и складу. */
data class DiffLine(
    val productHref: String,
    val name: String,
    val code: String,
    val side: Side,
    val storeName: String,
    val before: Double,
    val fresh: Double,
) {
    val delta: Double get() = fresh - before

    /** Отрицательное расхождение: товара стало меньше, чем мы рассчитывали. */
    val negative: Boolean get() = delta < 0
}

/**
 * Допустимые значения «свежего» остатка для одной стороны склада.
 *
 * Расхождение объяснимо, если отчёт показывает одно из:
 * - [before] − postedEffect — наше подтверждённое движение уже учтено в базе, но отчётом ещё не увидено;
 * - [before] + unknownEffect — строки с неизвестным исходом доставки: сервер мог их применить;
 * - [before] — ничего не менялось.
 *
 * [before] — базовый остаток снапшота (без очереди, но с уже «запечёнными» отправками).
 * Движения подтверждённые и старше [HybridTuning.OWN_GRACE_MS] в допуск не берём: если отчёт не увидел
 * строку за 3 минуты, это расхождение выгрузки, а не задержка отчёта.
 */
fun slackOf(
    before: Double,
    moves: List<OwnMove>,
    side: Side,
    now: Long,
    graceMs: Long = HybridTuning.OWN_GRACE_MS,
): List<Double> {
    var posted = 0.0
    var unknown = 0.0
    for (move in moves) {
        if (move.confirmed) {
            if (now - move.at <= graceMs) posted += move.effect(side)
        } else {
            // Неизвестный исход окном не ограничиваем: строка всё ещё в очереди и будет повторена.
            unknown += move.effect(side)
        }
    }
    return listOf(before - posted, before + unknown, before)
}

/** Значение [fresh] не объясняется ни одним вариантом [slack] — это действительное расхождение. */
fun isRisk(
    before: Double,
    fresh: Double,
    slack: List<Double>,
    eps: Double = HybridTuning.EPS,
): Boolean = slack.none { abs(fresh - it) <= eps }

/**
 * Сверка одного товара по двум сторонам склада. Чистая функция: ни сети, ни Android, ни состояния.
 *
 * Возвращает только **необъяснённые** расхождения, в порядке source → target.
 */
fun diffStock(
    href: String,
    name: String,
    code: String,
    base: StockPair,
    fresh: StockPair,
    moves: List<OwnMove>,
    now: Long,
    sourceStoreName: String,
    targetStoreName: String,
    eps: Double = HybridTuning.EPS,
    graceMs: Long = HybridTuning.OWN_GRACE_MS,
    calibrating: Boolean = false,
): List<DiffLine> {
    // Калибровка (первый цикл после включения гибрида и после восстановления режима): база молча
    // подтягивается к серверу. Снапшот мог быть снят раньше, и разница — устаревшая база,
    // а не чужая правка.
    if (calibrating) return emptyList()
    val result = mutableListOf<DiffLine>()
    for (side in Side.entries) {
        val before = base.of(side)
        val current = fresh.of(side)
        val slack = slackOf(before, moves, side, now, graceMs)
        if (isRisk(before, current, slack, eps)) {
            result.add(
                DiffLine(
                    productHref = href,
                    name = name,
                    code = code,
                    side = side,
                    storeName = if (side == Side.SOURCE) sourceStoreName else targetStoreName,
                    before = before,
                    fresh = current,
                )
            )
        }
    }
    return result
}

/**
 * Подтяжка базы к серверу. Делается всегда — пользователь должен видеть правду, — а предупреждение
 * поднимается только по необъяснённым значениям (см. [diffStock]).
 */
fun applyStock(items: List<OfflineItem>, href: String, fresh: StockPair): List<OfflineItem> {
    val index = items.indexOfFirst { it.href == href }
    if (index < 0) return items
    val updated = items.toMutableList()
    updated[index] = updated[index].copy(sourceQty = fresh.source, targetQty = fresh.target)
    return updated
}

/** Группа расхождений одного знака: [AlertLevel.WARN] со звуком или [AlertLevel.INFO] без звука. */
data class DriftGroup(val level: AlertLevel, val sound: Boolean, val lines: List<DiffLine>)

/**
 * Классификация расхождений (§4.5): «минус» — предупреждение со звуком, «плюс» — информация без звука.
 * Группы возвращаются в порядке WARN → INFO, внутри группы — в порядке обнаружения.
 */
fun groupDrift(changes: List<DiffLine>): List<DriftGroup> {
    if (changes.isEmpty()) return emptyList()
    val worse = changes.filter { it.negative }
    val better = changes.filterNot { it.negative }
    val result = mutableListOf<DriftGroup>()
    if (worse.isNotEmpty()) result.add(DriftGroup(AlertLevel.WARN, true, worse))
    if (better.isNotEmpty()) result.add(DriftGroup(AlertLevel.INFO, false, better))
    return result
}

/** Знак и величина расхождения для строки предупреждения: «−10», «+2.5». */
fun signText(delta: Double): String {
    val sign = if (delta < 0) "\u2212" else "+"
    return sign + formatQuantity(abs(delta))
}
