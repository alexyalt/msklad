package ru.msklad.scanner.ui

/**
 * Живая лента запросов и ответов с сервером для блока результата (вынесено из MainViewModel, 1.13.0).
 *
 * Перехватчик OkHttp зовёт [add] из своего потока, поэтому буфер под замком; отрисовка —
 * в главном потоке. Длинная строка обрезается до [MAX_LINE] с многоточием, хранятся последние
 * [MAX_LINES] строк, показываются последние [VISIBLE].
 */
class NetworkFeed(
    private val maxLine: Int = MAX_LINE,
    private val maxLines: Int = MAX_LINES,
    private val visible: Int = VISIBLE,
) {
    private val lines = ArrayList<String>()
    private val lock = Any()

    @Volatile
    var task: String? = null
        private set

    fun start(title: String) {
        synchronized(lock) { lines.clear() }
        task = title
    }

    fun stop() {
        task = null
    }

    fun add(line: String) {
        val trimmed = if (line.length <= maxLine) line else line.take(maxLine - 1) + "\u2026"
        synchronized(lock) {
            lines.add(trimmed)
            while (lines.size > maxLines) lines.removeAt(0)
        }
    }

    /** Заголовок задачи и хвост ленты; null — задачи нет, показывать нечего. */
    fun progress(): Pair<String, String>? {
        val title = task ?: return null
        val tail = synchronized(lock) {
            lines.takeLast(visible).joinToString("\n")
        }
        return title to tail
    }

    companion object {
        const val MAX_LINE = 80
        const val MAX_LINES = 12
        const val VISIBLE = 5
    }
}
