package ru.msklad.scanner.ui

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import ru.msklad.scanner.api.ApiException

/**
 * Состояние экрана, которое нужно обвязке сетевых сценариев (вынесено из MainViewModel, 1.13.0).
 */
interface NetworkHost {
    val isBusy: Boolean
    fun setBusy(busy: Boolean)
    fun setStatus(text: String)
    fun setResult(view: ResultView)
    fun fail(message: String)
}

/**
 * Общая обвязка сетевых действий главного экрана: не запускаемся, пока экран занят; на время
 * работы поднимаем busy и живую ленту запросов, по окончании гасим статус и ленту, ошибку
 * показываем в блоке результата. Сюда же переехала живая лента [NetworkFeed]: её наполняет
 * перехватчик OkHttp из своего потока, а отрисовка идёт в главном. Порядок действий и текст
 * ошибки — прежние (1.13.0).
 */
class NetworkRunner(
    private val scope: CoroutineScope,
    private val host: NetworkHost,
    private val text: UiText,
    private val feed: NetworkFeed = NetworkFeed(),
) {

    fun run(titleRes: Int, block: suspend () -> Unit) {
        if (host.isBusy) return
        scope.launch {
            host.setBusy(true)
            feed.start(text.get(titleRes))
            renderProgress()
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                host.fail(errorMessage(e))
            } finally {
                feed.stop()
                host.setStatus("")
                host.setBusy(false)
            }
        }
    }

    /** Строка ленты от перехватчика запросов; зовётся из потока OkHttp. */
    fun onLine(line: String) {
        feed.add(line)
        scope.launch(Dispatchers.Main.immediate) { renderProgress() }
    }

    private fun renderProgress() {
        val progress = feed.progress() ?: return
        host.setResult(ResultView(title = progress.first, detail = progress.second, highlight = Highlight.NONE))
    }

    private fun errorMessage(e: Exception): String =
        (e as? ApiException)?.message
            ?: e.message
            ?: e::class.java.simpleName
}
