package ru.msklad.scanner.voice

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import ru.msklad.scanner.AppText
import ru.msklad.scanner.R
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Состояние модели распознавания речи для экранов. */
enum class VoiceModelState { MISSING, DOWNLOADING, READY, ERROR }

/** Снимок состояния модели: что уже лежит на диске и как идёт загрузка/импорт. */
data class VoiceModelStatus(
    val state: VoiceModelState = VoiceModelState.MISSING,
    val importing: Boolean = false,
    val progressBytes: Long = 0L,
    val totalBytes: Long = VoiceModels.TOTAL_BYTES,
    val error: String? = null,
)

/**
 * Файлы модели во внутренней памяти приложения (`filesDir/voice/model`), их скачивание и ручной
 * импорт через системный выбор документов. Модель небольшая (~39 МБ), скачивается один раз.
 *
 * Ошибки скачивания/импорта — исключения с русским текстом (через [AppText]) для показа
 * пользователю; частично скачанные файлы лежат с суффиксом `.part` и не считаются готовыми.
 */
class VoiceModelStore(context: Context) {

    private val appContext = context.applicationContext

    val dir: File get() = File(appContext.filesDir, "voice/model")
    val asrFile: File get() = File(dir, VoiceModels.ASR_FILE)
    val vadFile: File get() = File(dir, VoiceModels.VAD_FILE)

    /** Оба файла на месте и не пустые. */
    fun isReady(): Boolean =
        asrFile.isFile && asrFile.length() > 0L && vadFile.isFile && vadFile.length() > 0L

    fun status(): VoiceModelStatus =
        VoiceModelStatus(state = if (isReady()) VoiceModelState.READY else VoiceModelState.MISSING)

    /**
     * Скачать модель и VAD. onProgress — (скачано байт, всего байт). При ошибке бросает IOException;
     * повторный вызов начинает файл заново.
     */
    fun download(onProgress: (Long, Long) -> Unit) {
        dir.mkdirs()
        val total = VoiceModels.TOTAL_BYTES
        val asrPart = File(dir, VoiceModels.ASR_FILE + PART_SUFFIX)
        val vadPart = File(dir, VoiceModels.VAD_FILE + PART_SUFFIX)
        onProgress(0L, total)
        fetch(VoiceModels.ASR_URL, asrPart, VoiceModels.ASR_BYTES) { done ->
            onProgress(done.coerceAtMost(VoiceModels.ASR_BYTES), total)
        }
        if (!hashMatches(asrPart, VoiceModels.ASR_SHA256)) {
            asrPart.delete()
            throw IOException(AppText.get(R.string.voice_error_checksum))
        }
        fetch(VoiceModels.VAD_URL, vadPart, VoiceModels.VAD_BYTES) { done ->
            val clamped = done.coerceAtMost(VoiceModels.VAD_BYTES)
            onProgress((VoiceModels.ASR_BYTES + clamped).coerceAtMost(total), total)
        }
        if (!hashMatches(vadPart, VoiceModels.VAD_SHA256)) {
            vadPart.delete()
            throw IOException(AppText.get(R.string.voice_error_checksum))
        }
        replaceFile(asrPart, asrFile)
        replaceFile(vadPart, vadFile)
    }

    /**
     * Скопировать выбранные пользователем файлы в папку модели. Подходящие файлы определяются
     * по контрольной сумме или расширению ([VoiceModelImport]); рабочие файлы заменяются только
     * когда набраны оба (модель и VAD). false — подходящих файлов не хватает.
     */
    fun importFiles(uris: List<Uri>, resolver: ContentResolver): Boolean {
        dir.mkdirs()
        val staging = File(dir, STAGING_DIR)
        staging.deleteRecursively()
        staging.mkdirs()
        try {
            var asr: File? = null
            var vad: File? = null
            var index = 0
            for (uri in uris) {
                val name = displayName(resolver, uri)
                val temp = File(staging, "file-${index++}")
                val copied = runCatching {
                    val input = resolver.openInputStream(uri) ?: return@runCatching false
                    input.use { source -> temp.outputStream().use { output -> source.copyTo(output) } }
                    true
                }.getOrDefault(false)
                if (!copied || temp.length() == 0L) {
                    temp.delete()
                    continue
                }
                when (VoiceModelImport.role(name, sha256(temp))) {
                    VoiceModelRole.ASR -> asr = temp
                    VoiceModelRole.VAD -> vad = temp
                    VoiceModelRole.UNKNOWN -> temp.delete()
                }
            }
            if (asr == null || vad == null) return false
            replaceFile(asr, asrFile)
            replaceFile(vad, vadFile)
            return isReady()
        } finally {
            staging.deleteRecursively()
        }
    }

    /** Потоковое скачивание с повторами (3 попытки) и отчётом о прогрессе в байтах файла. */
    private fun fetch(url: String, dest: File, expectedBytes: Long, onProgress: (Long) -> Unit) {
        var lastError: Throwable? = null
        for (attempt in 1..ATTEMPTS) {
            try {
                dest.delete()
                val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = READ_TIMEOUT_MS
                    instanceFollowRedirects = true
                    setRequestProperty("User-Agent", "msklad-scanner")
                }
                try {
                    val code = connection.responseCode
                    if (code != HttpURLConnection.HTTP_OK) {
                        throw IOException(AppText.get(R.string.voice_error_http, code))
                    }
                    connection.inputStream.use { input ->
                        dest.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            var done = 0L
                            var reported = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                done += read
                                if (done - reported >= PROGRESS_STEP) {
                                    reported = done
                                    onProgress(done.coerceAtMost(expectedBytes))
                                }
                            }
                            onProgress(done.coerceAtMost(expectedBytes))
                        }
                    }
                } finally {
                    connection.disconnect()
                }
                return
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw IOException(lastError?.message ?: AppText.get(R.string.voice_error_network), lastError)
    }

    /** Перенести готовый файл на место рабочего: через `.part`, чтобы не оставить недописанный файл. */
    private fun replaceFile(source: File, target: File) {
        target.parentFile?.mkdirs()
        val part = File(target.parentFile, target.name + PART_SUFFIX)
        part.delete()
        if (!source.renameTo(part)) {
            source.inputStream().use { input -> part.outputStream().use { input.copyTo(it) } }
            source.delete()
        }
        target.delete()
        if (!part.renameTo(target)) {
            part.copyTo(target, overwrite = true)
            part.delete()
        }
    }

    private fun displayName(resolver: ContentResolver, uri: Uri): String? =
        runCatching {
            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()

    private fun hashMatches(file: File, expected: String): Boolean =
        file.isFile && file.length() > 0L && sha256(file).equals(expected, ignoreCase = true)

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { String.format("%02x", it) }
    }

    private companion object {
        const val PART_SUFFIX = ".part"
        const val STAGING_DIR = ".import"
        const val ATTEMPTS = 3
        const val CONNECT_TIMEOUT_MS = 20_000
        const val READ_TIMEOUT_MS = 30_000
        const val PROGRESS_STEP = 256L * 1024L
    }
}
