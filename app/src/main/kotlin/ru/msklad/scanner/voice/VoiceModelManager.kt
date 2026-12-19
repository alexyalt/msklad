package ru.msklad.scanner.voice

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import ru.msklad.scanner.R

/**
 * Одна на процесс точка состояния модели распознавания: снимок [status] для экранов
 * (главный — прогресс загрузки, настройки — статус и кнопки) и сама загрузка/импорт
 * в фоновом потоке. Клик по «Загрузить модель» на главном экране и в настройках ведёт
 * в один и тот же [download], повторный запуск во время загрузки игнорируется.
 */
class VoiceModelManager private constructor(appContext: Context) {

    private val appContext = appContext.applicationContext

    val store = VoiceModelStore(appContext)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _status = MutableStateFlow(store.status())
    val status: StateFlow<VoiceModelStatus> = _status

    /** Перечитать состояние с диска; во время загрузки/импорта не трогает прогресс. */
    fun refresh() {
        if (_status.value.state == VoiceModelState.DOWNLOADING) return
        _status.value = store.status()
    }

    /** Скачать модель и VAD. Ошибка остаётся в [VoiceModelStatus.error] до [refresh]. */
    fun download() {
        if (_status.value.state == VoiceModelState.DOWNLOADING) return
        _status.value = VoiceModelStatus(state = VoiceModelState.DOWNLOADING, progressBytes = 0L)
        scope.launch {
            try {
                store.download { done, total ->
                    _status.value = VoiceModelStatus(
                        state = VoiceModelState.DOWNLOADING,
                        progressBytes = done,
                        totalBytes = total,
                    )
                }
                _status.value = store.status()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _status.value = VoiceModelStatus(
                    state = VoiceModelState.ERROR,
                    error = appContext.getString(
                        R.string.voice_model_error_download,
                        e.message ?: e::class.java.simpleName,
                    ),
                )
            }
        }
    }

    /** Импорт файлов, выбранных пользователем через системный выбор документов. */
    fun importFiles(uris: List<Uri>, resolver: ContentResolver) {
        if (uris.isEmpty() || _status.value.state == VoiceModelState.DOWNLOADING) return
        _status.value = VoiceModelStatus(state = VoiceModelState.DOWNLOADING, importing = true)
        scope.launch {
            try {
                val ok = store.importFiles(uris, resolver)
                _status.value = if (ok) {
                    store.status()
                } else {
                    VoiceModelStatus(
                        state = VoiceModelState.ERROR,
                        error = appContext.getString(R.string.voice_model_import_incomplete),
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _status.value = VoiceModelStatus(
                    state = VoiceModelState.ERROR,
                    error = appContext.getString(
                        R.string.voice_model_error_import,
                        e.message ?: e::class.java.simpleName,
                    ),
                )
            }
        }
    }

    companion object {
        @Volatile
        private var instance: VoiceModelManager? = null

        fun get(context: Context): VoiceModelManager =
            instance ?: synchronized(this) {
                instance ?: VoiceModelManager(context.applicationContext).also { instance = it }
            }
    }
}
