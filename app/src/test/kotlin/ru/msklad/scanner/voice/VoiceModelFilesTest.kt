package ru.msklad.scanner.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Перенос скачанной/импортированной модели на рабочее место. Здесь же — регрессия 1.14.0:
 * source с именем `<target>.part` (так скачивается `en-ru-uk.tzf.part`) не должен удаляться
 * при переносе на место `en-ru-uk.tzf`.
 */
class VoiceModelFilesTest {

    private val dir: File = Files.createTempDirectory("voice-model-files").toFile().apply {
        deleteOnExit()
    }

    private fun file(name: String, text: String): File =
        File(dir, name).apply {
            parentFile?.mkdirs()
            writeText(text, Charsets.UTF_8)
            deleteOnExit()
        }

    @Test
    fun `source рядом с target переносится на его место`() {
        val source = file("en-ru-uk.tzf.part", "модель")
        val target = File(dir, "en-ru-uk.tzf")
        target.delete()

        VoiceModelFiles.replace(source, target)

        assertTrue(target.isFile)
        assertEquals("модель", target.readText(Charsets.UTF_8))
        assertFalse(source.exists())
    }

    @Test
    fun `существующий target заменяется содержимым source`() {
        val source = file("silero_vad.onnx.part", "новый VAD")
        val target = file("silero_vad.onnx", "старый VAD")

        VoiceModelFiles.replace(source, target)

        assertEquals("новый VAD", target.readText(Charsets.UTF_8))
        assertFalse(source.exists())
    }

    @Test
    fun `source из другой папки переносится на место target`() {
        val staging = File(dir, ".import").apply { mkdirs(); deleteOnExit() }
        val source = File(staging, "file-0").apply { writeText("из импорта", Charsets.UTF_8); deleteOnExit() }
        val target = File(dir, "en-ru-uk.tzf")

        VoiceModelFiles.replace(source, target)

        assertEquals("из импорта", target.readText(Charsets.UTF_8))
        assertFalse(source.exists())
    }

    @Test
    fun `папка target создаётся, если её нет`() {
        val nested = File(dir, "voice/model") // папки voice/model ещё нет
        val source = file("tmp-asr", "бинарник")
        val target = File(nested, "en-ru-uk.tzf")

        VoiceModelFiles.replace(source, target)

        assertTrue(target.isFile)
        assertEquals("бинарник", target.readText(Charsets.UTF_8))
        assertFalse(source.exists())
    }

    @Test
    fun `не остаётся временных файлов после переноса`() {
        val source = file("en-ru-uk.tzf.part", "данные")
        val target = File(dir, "en-ru-uk.tzf")

        VoiceModelFiles.replace(source, target)

        val leftovers = dir.listFiles().orEmpty().map { it.name }.filter { it != target.name }
        assertEquals(emptyList<String>(), leftovers)
    }
}
