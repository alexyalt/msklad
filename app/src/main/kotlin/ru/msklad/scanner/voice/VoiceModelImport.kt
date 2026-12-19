package ru.msklad.scanner.voice

/** Роль выбранного пользователем файла при ручном импорте модели. */
enum class VoiceModelRole { ASR, VAD, UNKNOWN }

/**
 * Определение роли файла модели по имени и контрольной сумме.
 *
 * Сначала — точное совпадение с ожидаемой контрольной суммой (тогда файл тот самый, даже если
 * его переименовали). Иначе — по расширению: `.tzf` — модель распознавания, `.onnx` — Silero VAD.
 * Файлы с другой моделью `.tzf` движок проверит при загрузке; сюда же попадает и новая версия модели.
 */
object VoiceModelImport {

    fun role(displayName: String?, sha256: String?): VoiceModelRole {
        val hash = sha256?.trim()?.lowercase().orEmpty()
        if (hash.isNotEmpty()) {
            if (hash == VoiceModels.ASR_SHA256) return VoiceModelRole.ASR
            if (hash == VoiceModels.VAD_SHA256) return VoiceModelRole.VAD
        }
        val name = displayName?.trim()?.lowercase().orEmpty()
        if (name.endsWith(".tzf")) return VoiceModelRole.ASR
        if (name.endsWith(".onnx")) return VoiceModelRole.VAD
        return VoiceModelRole.UNKNOWN
    }
}
