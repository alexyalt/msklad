package ru.msklad.scanner.voice

/**
 * JNI-мост к tinyasr (`tools/voicejni`, лицензия движка GPL-3.0-or-later).
 * Имена методов совпадают с экспортами Rust: `Java_ru_msklad_scanner_voice_TinyAsrNative_<метод>`.
 *
 * Нативная библиотека `libtinyasr_jni.so` собирается только под `arm64-v8a` (см. CI); на других
 * ABI [isAvailable] = false, и голосовой ввод показывает «недоступно» вместо падения.
 */
object TinyAsrNative {

    /** Загрузилась ли нативная библиотека в этом процессе. */
    val isAvailable: Boolean = runCatching { System.loadLibrary("tinyasr_jni") }.isSuccess

    /**
     * Загрузить модель `.tzf` и `silero_vad.onnx` с диска. Возвращает дескриптор или 0;
     * при ошибке бросает `IOException` с причиной от движка.
     */
    external fun nativeLoad(asrPath: String, vadPath: String, threads: Int): Long

    /** Распознать запись целиком (16 кГц, моно, float в [-1, 1]). Текст с пунктуацией или null. */
    external fun nativeTranscribe(handle: Long, samples: FloatArray, beam: Int): String?

    /** Освободить модель, загруженную [nativeLoad]. */
    external fun nativeFree(handle: Long)

    /** Версия библиотеки tinyasr (формат моделей, которые она читает). 0 — без нативной части. */
    external fun nativeVersion(): Int
}
