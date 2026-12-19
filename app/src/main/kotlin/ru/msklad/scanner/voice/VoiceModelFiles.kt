package ru.msklad.scanner.voice

import java.io.File

/**
 * Файловые операции с моделью без Android API (можно проверять юнит-тестами на JVM).
 *
 * [replace] переносит готовый файл [source] на место рабочего [target]. Важно: [source] может
 * называться `<target>.part` (так файл скачивается), поэтому временный файл запасного пути
 * называется `<target>.new` и НЕ совпадает с [source] — иначе копия удаляла бы сама себя
 * (такая ошибка была в 1.14.0: загрузка модели падала с ENOENT на `en-ru-uk.tzf.part`).
 */
object VoiceModelFiles {

    private const val SPARE_SUFFIX = ".new"

    /** Перенести [source] на место [target], подменив существующий [target]. */
    fun replace(source: File, target: File) {
        target.parentFile?.mkdirs()
        // На Linux/Android rename заменяет существующий target атомарно.
        if (source.renameTo(target)) return
        // Запасной путь: копия через отдельный временный файл, не равный source.
        val spare = File(target.parentFile, target.name + SPARE_SUFFIX)
        spare.delete()
        try {
            source.inputStream().use { input -> spare.outputStream().use { input.copyTo(it) } }
            source.delete()
            if (!spare.renameTo(target)) {
                spare.copyTo(target, overwrite = true)
                spare.delete()
            }
        } finally {
            if (spare.exists() && spare != target) spare.delete()
        }
    }
}
