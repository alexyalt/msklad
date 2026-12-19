package ru.msklad.scanner.voice

import java.util.Locale

/**
 * Модели распознавания речи для голосовых заметок (движок tinyasr, см. `tools/voicejni`):
 * русский с английским (`en-ru-uk.tzf` из пространства `LifeAi-dev/tinyasr`) и Silero VAD.
 *
 * Размеры и контрольные суммы зафиксированы на 2026-12-19: после скачивания или ручного выбора
 * файлы сверяются с ними, а модель дополнительно проверяет сам движок при загрузке.
 */
object VoiceModels {

    const val ASR_FILE = "en-ru-uk.tzf"
    const val VAD_FILE = "silero_vad.onnx"

    const val ASR_URL = "https://huggingface.co/LifeAi-dev/tinyasr/resolve/main/en-ru-uk.tzf"
    const val VAD_URL = "https://github.com/ampl0/tinyasr/releases/download/v2.1/silero_vad.onnx"

    const val ASR_SHA256 = "78ab8bfdf294829dcc804ec9403283bb9ce4e69483ea59812c49ea5934b7ee69"
    const val VAD_SHA256 = "1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3"

    const val ASR_BYTES = 38_257_705L
    const val VAD_BYTES = 2_327_524L
    const val TOTAL_BYTES = ASR_BYTES + VAD_BYTES

    /** Байты в мегабайты для подписей: один знак после запятой, десятичная запятая. */
    fun megabytes(bytes: Long): String =
        String.format(Locale.US, "%.1f", bytes / 1048576.0).replace('.', ',')

    /** Полный размер модели с VAD для подписей «~%1$s МБ». */
    fun totalMegabytes(): String = megabytes(TOTAL_BYTES)
}
