package ru.msklad.scanner.data

import java.io.File
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Записная книжка голосовых заметок: формат «время<TAB>текст», очистка текста,
 * устойчивость чтения к битым строкам, выгрузка и очистка.
 */
class VoiceNotesStoreTest {

    private val file: File = Files.createTempFile("voice-notes", ".tsv").toFile().apply {
        deleteOnExit()
        delete()
    }
    private val store = VoiceNotesStore(file)

    private fun time(text: String): Long =
        SimpleDateFormat("dd.MM.yyyy HH:mm:ss", Locale.getDefault()).parse(text)!!.time

    @Test
    fun `заметка пишется строкой время табуляция текст`() {
        val at = time("19.12.2026 10:15:30")

        val saved = store.append(at, "Товар 6 поставить к 14:00")

        assertTrue(saved)
        assertEquals("19.12.2026 10:15:30\tТовар 6 поставить к 14:00\n", file.readText(Charsets.UTF_8))
    }

    @Test
    fun `заметки дописываются по строке и читаются в том же порядке`() {
        store.append(time("19.12.2026 10:15:30"), "Первая")
        store.append(time("19.12.2026 10:17:02"), "Вторая")

        val entries = store.entries()

        assertEquals(2, entries.size)
        assertEquals(2, store.count())
        assertEquals("Первая", entries[0].text)
        assertEquals("Вторая", entries[1].text)
        assertEquals(time("19.12.2026 10:15:30"), entries[0].at)
        assertEquals(time("19.12.2026 10:17:02"), entries[1].at)
    }

    @Test
    fun `табуляции и переводы строк в тексте заменяются пробелом`() {
        store.append(time("19.12.2026 10:15:30"), "  счёт\t4521\nпозвонить\r\nв офис  ")

        val line = file.readText(Charsets.UTF_8).trimEnd('\n')

        assertEquals("19.12.2026 10:15:30\tсчёт 4521 позвонить  в офис", line)
        assertEquals(1, store.count())
        assertEquals("счёт 4521 позвонить  в офис", store.entries().single().text)
    }

    @Test
    fun `пустой текст не сохраняется`() {
        assertFalse(store.append(time("19.12.2026 10:15:30"), ""))
        assertFalse(store.append(time("19.12.2026 10:15:30"), " \n\t\r "))
        assertEquals(0, store.count())
        assertFalse(file.exists())
    }

    @Test
    fun `битые строки при чтении пропускаются`() {
        file.parentFile?.mkdirs()
        file.writeText(
            listOf(
                "мусор без табуляции",
                "19.12.2026 10:15:30\tХорошая заметка",
                "19.12.2026 10:16:00\t",
                "99.99.9999 99:99:99\tВремя не разобрать",
                "\tТекст без времени",
                "19.12.2026 10:17:02\tЕщё одна",
            ).joinToString("\n", postfix = "\n"),
            Charsets.UTF_8,
        )

        val entries = store.entries()

        assertEquals(listOf("Хорошая заметка", "Ещё одна"), entries.map { it.text })
    }

    @Test
    fun `выгрузка совпадает с содержимым файла`() {
        store.append(time("19.12.2026 10:15:30"), "Первая")
        store.append(time("19.12.2026 10:17:02"), "Вторая, с запятой")

        assertEquals(file.readText(Charsets.UTF_8), store.exportText())
    }

    @Test
    fun `копия для отправки пишется в отдельный файл`() {
        store.append(time("19.12.2026 10:15:30"), "Первая")
        val target = File(file.parentFile, "share-${System.nanoTime()}.txt").apply { deleteOnExit() }

        assertTrue(store.exportTo(target))

        assertEquals(store.exportText(), target.readText(Charsets.UTF_8))
    }

    @Test
    fun `очистка опустошает записную книжку`() {
        store.append(time("19.12.2026 10:15:30"), "Первая")
        store.append(time("19.12.2026 10:17:02"), "Вторая")

        store.clear()

        assertEquals(0, store.count())
        assertEquals("", store.exportText())
        assertTrue(store.entries().isEmpty())
    }

    @Test
    fun `имя файла для отправки — дата и время без секунд`() {
        assertEquals(
            "msklad-voice-notes-20261219-1015.txt",
            store.exportFileName(time("19.12.2026 10:15:30")),
        )
    }

    @Test
    fun `без файла книжка пустая`() {
        assertFalse(file.exists())
        assertTrue(store.entries().isEmpty())
        assertEquals(0, store.count())
        assertEquals("", store.exportText())
    }
}
