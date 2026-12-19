package ru.msklad.scanner.data

import android.content.Context
import java.io.File
import java.text.ParseException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Локальная записная книжка голосовых заметок: текстовый файл UTF-8, по строке на заметку
 * «время<TAB>текст». Время — момент сохранения заметки, локальное.
 *
 * Формат строки нужен владельцу для дальнейшей обработки на его стороне: поля разделены
 * табуляцией, первая колонка — `dd.MM.yyyy HH:mm:ss`. Табуляции и переводы строк в самом
 * тексте заменяются пробелом, чтобы не ломать разбор. Битые строки при чтении пропускаются.
 */
class VoiceNotesStore(private val file: File) {

    /** Одна заметка: момент сохранения (epoch millis) и текст. */
    data class VoiceNote(val at: Long, val text: String)

    /** Заметки в порядке файла. */
    fun entries(): List<VoiceNote> {
        if (!file.exists()) return emptyList()
        val result = ArrayList<VoiceNote>()
        runCatching {
            file.forEachLine(Charsets.UTF_8) { line ->
                parseLine(line)?.let { result.add(it) }
            }
        }
        return result
    }

    fun count(): Int = entries().size

    /**
     * Дописать заметку. Текст очищается [cleanText]; пустой текст не сохраняется (false).
     * Исключение записи не выходит наружу: false — не удалось сохранить.
     */
    fun append(at: Long, text: String): Boolean {
        val clean = cleanText(text)
        if (clean.isEmpty()) return false
        return try {
            synchronized(LOCK) {
                file.parentFile?.mkdirs()
                file.appendText(formatTime(at) + SEP + clean + "\n", Charsets.UTF_8)
            }
            true
        } catch (e: Exception) {
            false
        }
    }

    /** Очистить записную книжку (файл остаётся пустым). */
    fun clear() {
        synchronized(LOCK) {
            runCatching {
                if (file.exists()) file.writeText("", Charsets.UTF_8)
            }
        }
    }

    /** Содержимое для отправки: те же строки, что в файле. */
    fun exportText(): String = buildString {
        for (note in entries()) {
            append(formatTime(note.at)).append(SEP).append(note.text).append('\n')
        }
    }

    /** Записать копию книжки в [target] (перезапись) — для отправки через FileProvider. */
    fun exportTo(target: File): Boolean = try {
        synchronized(LOCK) {
            target.parentFile?.mkdirs()
            target.writeText(exportText(), Charsets.UTF_8)
        }
        true
    } catch (e: Exception) {
        false
    }

    /** Имя txt-файла для отправки: `msklad-voice-notes-YYYYMMDD-HHmm.txt`. */
    fun exportFileName(at: Long = System.currentTimeMillis()): String =
        "msklad-voice-notes-${
            SimpleDateFormat("yyyyMMdd-HHmm", Locale.getDefault()).format(Date(at))
        }.txt"

    private fun parseLine(raw: String): VoiceNote? {
        val line = raw.trimEnd('\r')
        if (line.isBlank()) return null
        val sep = line.indexOf(SEP)
        if (sep <= 0 || sep == line.length - 1) return null
        val at = try {
            // Строгий разбор: иначе SimpleDateFormat «перекатывает» 99.99.9999 в другую дату.
            SimpleDateFormat(TIME_PATTERN, Locale.getDefault()).apply { isLenient = false }
                .parse(line.substring(0, sep))?.time
        } catch (e: ParseException) {
            null
        } ?: return null
        val text = cleanText(line.substring(sep + 1))
        if (text.isEmpty()) return null
        return VoiceNote(at, text)
    }

    companion object {
        const val SEP = "\t"
        private const val TIME_PATTERN = "dd.MM.yyyy HH:mm:ss"
        private val LOCK = Any()

        /** Текст заметки без табуляций и переводов строк, без крайних пробелов. */
        fun cleanText(raw: String): String = raw
            .replace('\t', ' ')
            .replace('\n', ' ')
            .replace('\r', ' ')
            .trim()

        fun formatTime(at: Long): String =
            SimpleDateFormat(TIME_PATTERN, Locale.getDefault()).format(Date(at))
    }
}

/** Записная книжка голосовых заметок в `filesDir/voice/notes.tsv`. */
fun voiceNotesStore(context: Context): VoiceNotesStore =
    VoiceNotesStore(File(context.applicationContext.filesDir, "voice/notes.tsv"))
