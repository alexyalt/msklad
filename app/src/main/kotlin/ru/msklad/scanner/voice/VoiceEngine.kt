package ru.msklad.scanner.voice

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * Распознавание одной записи через tinyasr: ленивая загрузка модели с диска, один вызов
 * за раз (мьютекс: движок не потокобезопасен на дескриптор), работа в IO-потоке.
 * Один экземпляр на процесс: [get].
 *
 * Если модель на диске появилась/заменилась после неудачной загрузки — следующая попытка
 * загрузит её заново (дескриптор открывается только после успешной загрузки).
 */
class VoiceEngine(private val store: VoiceModelStore) {

    private val mutex = Mutex()
    private var handle: Long = 0L

    /** Распознать запись целиком. Успех с пустым текстом — речи (или знакомой модели) нет. */
    suspend fun transcribe(samples: FloatArray): Result<String> = mutex.withLock {
        withContext(Dispatchers.IO) {
            runCatching {
                if (!TinyAsrNative.isAvailable) throw IOException("нативный движок недоступен")
                ensureLoaded()
                TinyAsrNative.nativeTranscribe(handle, samples, BEAM)?.trim().orEmpty()
            }
        }
    }

    /** Освободить модель (держит память, пока открыта). Следующий вызов загрузит её снова. */
    fun release() {
        if (handle != 0L) {
            runCatching { TinyAsrNative.nativeFree(handle) }
            handle = 0L
        }
    }

    private fun ensureLoaded() {
        if (handle != 0L) return
        val asr = store.asrFile
        val vad = store.vadFile
        if (!asr.isFile || !vad.isFile) throw IOException("модель не загружена")
        val loaded = TinyAsrNative.nativeLoad(asr.absolutePath, vad.absolutePath, threads())
        if (loaded == 0L) throw IOException("не удалось загрузить модель")
        handle = loaded
    }

    companion object {
        /** Ширина beam search полного прохода (как в референсе движка). */
        const val BEAM = 4

        /** Потоки: большие ядра, но не больше четырёх (совет из документации tinyasr). */
        fun threads(): Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4)

        @Volatile
        private var instance: VoiceEngine? = null

        fun get(store: VoiceModelStore): VoiceEngine =
            instance ?: synchronized(this) {
                instance ?: VoiceEngine(store).also { instance = it }
            }
    }
}
