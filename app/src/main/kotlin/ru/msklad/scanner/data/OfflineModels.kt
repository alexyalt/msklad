package ru.msklad.scanner.data

/** Товар в локальной копии: справочные данные + остатки на исходном и целевом складе. */
data class OfflineItem(
    val href: String,
    val name: String,
    val code: String,
    val article: String,
    val barcode: String,
    val uom: String,
    val sourceQty: Double,
    val targetQty: Double,
)

/** Позиция, накопленная в офлайн-режиме и ожидающая отправки в документ. */
data class PendingLine(
    val type: DocumentType,
    val productHref: String,
    val code: String,
    val name: String,
    val quantity: Double,
    val uom: String,
    /**
     * Метка исхода доставки строки в МойСклад (1.8.0).
     *
     * `null` — строку ещё не отправляли или сервер её точно не принял.
     * Заполняется в момент отправки: [Delivery.before] — сколько товара было в документе до отправки,
     * [Delivery.expect] — сколько должно было стать. Нужна, чтобы отличить «сервер применил, но отчёт
     * ещё не показал» от настоящего расхождения остатков: пока метка стоит, сервер *мог* применить строку.
     */
    val delivery: Delivery? = null,
)

/** Метка исхода доставки строки: см. [PendingLine.delivery]. */
data class Delivery(val before: Double, val expect: Double)

/**
 * Локальный снимок остатков + очередь неотправленных позиций.
 *
 * `items` — базовый остаток, каким он был на сервере в момент последней загрузки (плюс уже
 * отправленные операции, см. [baked]). `pending` — операции, которых на сервере ещё нет.
 * Текущий («живой») остаток = `items` + вклад всех строк `pending`, см. [sourceQty] и [targetQty].
 *
 * Так сделано намеренно: офлайн-оприходование сразу увеличивает остаток для списания
 * и перемещения, офлайн-списание его уменьшает, офлайн-перемещение перекладывает товар
 * на целевой склад. Очистка очереди или удаление позиции из журнала автоматически
 * возвращает остаток к базовому, а успешная отправка на сервер «запекает» изменение в базовый.
 */
data class OfflineSnapshot(
    val moveId: String = "",
    val moveName: String = "",
    val savedAt: Long = 0L,
    val sourceName: String = "",
    val targetName: String = "",
    val sourceCount: Int = 0,
    val sourceTotal: Double = 0.0,
    val targetCount: Int = 0,
    val targetTotal: Double = 0.0,
    val items: List<OfflineItem> = emptyList(),
    val pending: List<PendingLine> = emptyList(),
    /**
     * Момент, на который сняты остатки (1.8.0). Пустая строка — снапшот снят старой версией
     * приложения: для сверки такой снапшот считается устаревшим (см. [HybridTuning.STOCK_TRUST_MS]).
     *
     * Тип `String?`, а не `String = ""`, намеренно: Gson не вызывает конструктор Kotlin и кладёт в
     * отсутствующий ключ `null`. Нормализацию делает [SnapshotCodec.decode].
     */
    val stockMoment: String? = null,
    /** Строки очереди без href товара: они не отправляются и не теряются молча (1.8.0). */
    val unreadable: Int = 0,
    /** Склад-источник документа: нужен фоновому циклу сверки (1.8.0). `null` у старых снапшотов. */
    val sourceHref: String? = null,
    /** Склад-получатель документа (только для перемещения). `null` у старых снапшотов. */
    val targetHref: String? = null,
) {
    val hasData: Boolean get() = items.isNotEmpty()

    fun pendingQuantity(type: DocumentType, href: String): Double =
        pending.filter { it.type == type && it.productHref == href }.sumOf { it.quantity }

    fun find(code: String): OfflineItem? {
        val key = code.trim()
        if (key.isEmpty()) return null
        return items.firstOrNull { it.barcode.isNotEmpty() && it.barcode == key }
            ?: items.firstOrNull { it.code.isNotEmpty() && it.code == key }
            ?: items.firstOrNull { it.article.isNotEmpty() && it.article == key }
    }

    /** Вклад офлайн-операции в остаток склада, с которого работаем (Источник «ИЗ»). */
    private fun PendingLine.sourceEffect(): Double = when (type) {
        DocumentType.SUPPLY -> quantity
        DocumentType.LOSS, DocumentType.MOVE -> -quantity
    }

    /** Вклад офлайн-операции в остаток целевого склада («В»); влияет только перемещение. */
    private fun PendingLine.targetEffect(): Double =
        if (type == DocumentType.MOVE) quantity else 0.0

    /** Суммарное изменение остатка склада-источника от всех неотправленных операций. */
    fun sourceDelta(href: String): Double =
        pending.filter { it.productHref == href }.sumOf { it.sourceEffect() }

    /** Суммарное изменение остатка целевого склада от всех неотправленных операций. */
    fun targetDelta(href: String): Double =
        pending.filter { it.productHref == href }.sumOf { it.targetEffect() }

    /** Живой остаток склада-источника: базовый + неотправленные офлайн-операции. */
    fun sourceQty(href: String): Double =
        (items.firstOrNull { it.href == href }?.sourceQty ?: 0.0) + sourceDelta(href)

    /** Живой остаток целевого склада: базовый + неотправленные перемещения. */
    fun targetQty(href: String): Double =
        (items.firstOrNull { it.href == href }?.targetQty ?: 0.0) + targetDelta(href)

    /** Доступно к списанию/перемещению в офлайне с учётом всех неотправленных операций. */
    fun available(href: String): Double = sourceQty(href)

    /**
     * Живой остаток склада-источника без вклада одной строки очереди (1.8.0).
     *
     * Столько товара было в документе до того, как эта строка была учтена. Нужен метке исхода
     * доставки ([Delivery.before]) и предварительной проверке остатка перед отправкой: иначе
     * строка сравнивалась бы сама с собой.
     */
    fun availableExcluding(line: PendingLine): Double {
        // Вычитаем ровно то, что эта строка внесла в живые остатки, — вклад строки в очереди
        // (строки одного типа и товара там уже свёрнуты). Строки нет в очереди — вычитать нечего.
        // Сначала ищем ту же самую строку (равенство data class): если очередь по какой-то причине не свёрнута,
        // вычитается именно она, а не первая попавшаяся того же типа и товара.
        val own = pending.firstOrNull { it == line }
            ?: pending.firstOrNull { it.type == line.type && it.productHref == line.productHref }
        return sourceQty(line.productHref) - (own?.sourceEffect() ?: 0.0)
    }

    /**
     * Подтягивает базовый остаток товара к серверу (1.8.0, сверка). Очередь при этом остаётся
     * сверху: непринятые строки по-прежнему видны в живом остатке ([sourceQty], [targetQty]).
     */
    fun withStock(href: String, fresh: StockPair): OfflineSnapshot =
        copy(items = applyStock(items, href, fresh))

    /** Снимок с «живыми» остатками — для показа сводок, пока очередь не отправлена. */
    fun effective(): OfflineSnapshot = if (pending.isEmpty()) this else recomputed(
        items.map { item ->
            item.copy(
                sourceQty = item.sourceQty + sourceDelta(item.href),
                targetQty = item.targetQty + targetDelta(item.href),
            )
        }
    )

    fun withPending(line: PendingLine): OfflineSnapshot {
        val index = pending.indexOfFirst { it.type == line.type && it.productHref == line.productHref }
        val updated = pending.toMutableList()
        if (index >= 0) {
            val old = updated[index]
            updated[index] = old.copy(quantity = old.quantity + line.quantity)
        } else {
            updated.add(line)
        }
        return copy(pending = updated)
    }

    /** Проставляет (или сбрасывает) метку исхода доставки строки очереди. */
    fun withDelivery(line: PendingLine, delivery: Delivery?): OfflineSnapshot {
        var changed = false
        val updated = pending.map { old ->
            if (old.type == line.type && old.productHref == line.productHref) {
                changed = true
                old.copy(delivery = delivery)
            } else {
                old
            }
        }
        return if (changed) copy(pending = updated) else this
    }

    /** Строки, которые вообще можно отправлять: без href товара они не уходят (см. [unreadable]). */
    val sendable: List<PendingLine> get() = pending.filter { it.productHref.isNotBlank() }

    fun withoutPending(type: DocumentType, href: String): OfflineSnapshot =
        copy(pending = pending.filterNot { it.type == type && it.productHref == href })

    fun withoutPendingType(type: DocumentType, href: String, quantity: Double): OfflineSnapshot {
        val updated = pending.toMutableList()
        val index = updated.indexOfFirst { it.type == type && it.productHref == href }
        if (index < 0) return this
        val old = updated[index]
        val left = old.quantity - quantity
        if (left > EPSILON) updated[index] = old.copy(quantity = left) else updated.removeAt(index)
        return copy(pending = updated)
    }

    /**
     * Переносит операцию из очереди в базовый остаток: сервер её уже принял,
     * поэтому она больше не должна учитываться как «неотправленная».
     */
    fun baked(line: PendingLine): OfflineSnapshot {
        val updated = items.map { item ->
            if (item.href != line.productHref) item else item.copy(
                sourceQty = item.sourceQty + line.sourceEffect(),
                targetQty = item.targetQty + line.targetEffect(),
            )
        }
        return recomputed(updated).withoutPendingType(line.type, line.productHref, line.quantity)
    }

    private fun recomputed(items: List<OfflineItem>): OfflineSnapshot = copy(
        items = items,
        sourceCount = items.count { it.sourceQty > EPSILON },
        sourceTotal = items.sumOf { it.sourceQty },
        targetCount = items.count { it.targetQty > EPSILON },
        targetTotal = items.sumOf { it.targetQty },
    )

    companion object {
        private const val EPSILON = 1e-9
    }
}
