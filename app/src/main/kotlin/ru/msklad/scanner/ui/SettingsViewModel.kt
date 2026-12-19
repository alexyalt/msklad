package ru.msklad.scanner.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import ru.msklad.scanner.R
import ru.msklad.scanner.api.ApiException
import ru.msklad.scanner.data.DocInfo
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.offlineStore
import ru.msklad.scanner.data.operationLog
import ru.msklad.scanner.data.Settings
import ru.msklad.scanner.data.RepositoryFactory
import ru.msklad.scanner.data.settingsStore
import ru.msklad.scanner.data.voiceNotesStore
import ru.msklad.scanner.voice.VoiceModelManager
import ru.msklad.scanner.voice.VoiceModelStatus
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SettingsState(
    val loading: Boolean = false,
    val error: String? = null,
)

/** Результат проверки документа из поля настроек: тип поля и найденный документ. */
data class VerifiedDoc(val type: DocumentType, val doc: DocInfo)

class SettingsViewModel(app: Application) : AndroidViewModel(app) {
    private val store = settingsStore(app)
    private val base = offlineStore(app)
    private val voiceModels = VoiceModelManager.get(app)

    private val _state = MutableStateFlow(SettingsState())
    val state: StateFlow<SettingsState> = _state

    private val _started = Channel<Unit>(Channel.CONFLATED)
    val started = _started.receiveAsFlow()

    private val _verified = Channel<VerifiedDoc>(Channel.BUFFERED)
    val verified = _verified.receiveAsFlow()

    fun savedSettings() = store.load()

    /** Уже проверенные документы: настройки показывают их имя и время даже без сети. */
    fun cachedDocs(): Map<DocumentType, DocInfo> = base.loadDocs()

    /** Текст журнала операций за 3 суток для сохранения пользователем. */
    fun exportOperationLog(): String = operationLog(getApplication<Application>()).exportText()

    // ------------------------------------------------------------ голосовые заметки (1.14.0)

    /** Состояние модели распознавания речи: загрузка, готовность, прогресс. */
    val voiceModelStatus: StateFlow<VoiceModelStatus> = voiceModels.status

    /** «Загрузить модель» в настройках: то же скачивание, что и с главного экрана. */
    fun downloadVoiceModel() = voiceModels.download()

    /** Ручной импорт заранее скачанных файлов модели (модель .tzf и silero_vad.onnx). */
    fun importVoiceModel(uris: List<Uri>) =
        voiceModels.importFiles(uris, getApplication<Application>().contentResolver)

    /** Перечитать с диска состояние модели при возврате на экран настроек. */
    fun refreshVoiceModel() = voiceModels.refresh()

    fun voiceNotesCount(): Int = voiceNotesStore(getApplication<Application>()).count()

    fun voiceNotesFileName(): String = voiceNotesStore(getApplication<Application>()).exportFileName()

    /** Копия записной книжки для отправки через FileProvider: true — файл записан. */
    fun exportVoiceNotesTo(file: java.io.File): Boolean =
        voiceNotesStore(getApplication<Application>()).exportTo(file)

    fun clearVoiceNotes() = voiceNotesStore(getApplication<Application>()).clear()

    /**
     * Результат последней синхронизации офлайн-режима (запускается переключателем на экране
     * сканирования) + неотправленные позиции, если они остались.
     */
    fun savedSummary(): List<String> {
        val app = getApplication<Application>()
        val at = base.lastSyncAt()
        val lines = base.lastSyncLines().toMutableList()
        if (at > 0) {
            val time = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()).format(Date(at))
            lines.add(0, app.getString(R.string.last_sync_at, time))
        }
        val pending = base.load().openEntries.size
        if (pending > 0) lines.add(app.getString(R.string.offline_pending_in_snapshot, pending))
        return lines
    }

    /**
     * Кнопка «Начать»: только сохраняет настройки и возвращает на экран сканирования.
     *
     * Запроса к серверу здесь нет намеренно: в офлайне интернета может не быть, и возврат
     * в режим сканирования не должен упираться в сеть. Документы проверяются галочкой
     * рядом с полем, а имя и время найденного документа остаются в локальном кеше.
     */
    fun start(settings: Settings) {
        store.save(settings)
        dropStaleDocs(settings)
        _state.value = _state.value.copy(error = null)
        _started.trySend(Unit)
    }

    /**
     * Сохранить поля формы, не уходя с экрана настроек: перед загрузкой базы
     * и отправкой запрос должен идти с теми данными, которые пользователь видит в полях.
     */
    fun remember(settings: Settings) {
        store.save(settings)
        dropStaleDocs(settings)
    }

    /**
     * Галочка рядом с полем документа: проверяем на сервере, что документ с таким номером или ID
     * существует, и сохраняем его имя, время и склады в локальный кеш для дальнейшей работы.
     *
     * [rawInput] - то, что ввели в поле (номер или ID). Ошибка остаётся в [SettingsState.error].
     */
    fun verify(settings: Settings, type: DocumentType, rawInput: String) {
        if (_state.value.loading) return
        val app = getApplication<Application>()
        val input = rawInput.trim()
        if (input.isEmpty()) {
            _state.value = SettingsState(error = app.getString(R.string.error_required))
            return
        }
        if (!settings.hasCredentials) {
            _state.value = SettingsState(error = app.getString(R.string.error_no_credentials))
            return
        }
        store.save(settings)
        _state.value = SettingsState(loading = true)
        viewModelScope.launch {
            try {
                val repository = newRepository(settings)
                val doc = repository.findDocument(type, input)
                val docs = base.loadDocs() + (type to doc)
                base.saveDocs(docs.values)
                _state.value = SettingsState()
                _verified.send(VerifiedDoc(type, doc))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiException) {
                _state.value = SettingsState(error = e.message)
            } catch (e: Exception) {
                _state.value = SettingsState(error = unexpected(e))
            }
        }
    }

    /**
     * Кеш документов мог остаться от прошлых настроек. Если поле документа изменили, но галочку
     * не нажимали, старый документ больше не соответствует введённому номеру — убираем его,
     * чтобы экран сканирования не писал в чужой документ. Пустое поле тоже убирает документ.
     */
    private fun dropStaleDocs(settings: Settings) {
        val current = base.loadDocs()
        val kept = current.filterValues { doc ->
            val input = settings.documentNumber(doc.type).trim()
            input.isNotEmpty() && (doc.input == null || doc.input.trim() == input)
        }
        if (kept.size != current.size) base.saveDocs(kept.values)
    }

    private fun newRepository(settings: Settings) = RepositoryFactory.create(settings)

    private fun unexpected(e: Exception): String = getApplication<Application>().getString(
        R.string.error_unexpected,
        e.message ?: e::class.java.simpleName,
    )
}
