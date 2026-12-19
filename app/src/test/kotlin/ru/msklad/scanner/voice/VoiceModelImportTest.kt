package ru.msklad.scanner.voice

import org.junit.Assert.assertEquals
import org.junit.Test

/** Ручной импорт модели: роль файла по контрольной сумме и расширению, размеры для подписей. */
class VoiceModelImportTest {

    @Test
    fun `совпадение контрольной суммы важнее имени файла`() {
        assertEquals(VoiceModelRole.ASR, VoiceModelImport.role("что-угодно.bin", VoiceModels.ASR_SHA256))
        assertEquals(VoiceModelRole.VAD, VoiceModelImport.role("модель.tzf", VoiceModels.VAD_SHA256))
        assertEquals(
            VoiceModelRole.ASR,
            VoiceModelImport.role("en-ru-uk.tzf", VoiceModels.ASR_SHA256.uppercase()),
        )
    }

    @Test
    fun `без известной суммы роль определяется по расширению`() {
        assertEquals(VoiceModelRole.ASR, VoiceModelImport.role("en-ru-uk.tzf", null))
        assertEquals(VoiceModelRole.ASR, VoiceModelImport.role("новая-модель.TZF", "другая-сумма"))
        assertEquals(VoiceModelRole.VAD, VoiceModelImport.role("silero_vad.onnx", null))
        assertEquals(VoiceModelRole.VAD, VoiceModelImport.role(" Silero_Vad.ONNX ", ""))
    }

    @Test
    fun `неподходящий файл не получает роль`() {
        assertEquals(VoiceModelRole.UNKNOWN, VoiceModelImport.role("фото.jpg", null))
        assertEquals(VoiceModelRole.UNKNOWN, VoiceModelImport.role(null, null))
        assertEquals(VoiceModelRole.UNKNOWN, VoiceModelImport.role("", "другая-сумма"))
        assertEquals(VoiceModelRole.UNKNOWN, VoiceModelImport.role("архив.zip", "другая-сумма"))
    }

    @Test
    fun `размеры для подписей — мегабайты с запятой`() {
        assertEquals("1,0", VoiceModels.megabytes(1_048_576L))
        assertEquals("38,7", VoiceModels.totalMegabytes())
        assertEquals(VoiceModels.ASR_BYTES + VoiceModels.VAD_BYTES, VoiceModels.TOTAL_BYTES)
    }
}
