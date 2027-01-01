package ru.msklad.scanner.ui

import android.content.ClipData
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.doOnLayout
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.launch
import ru.msklad.scanner.R
import ru.msklad.scanner.data.DocInfo
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.PrintServerAddress
import ru.msklad.scanner.data.Settings
import ru.msklad.scanner.data.SettingsStore
import ru.msklad.scanner.data.WorkMode
import ru.msklad.scanner.data.formatDocMoment
import ru.msklad.scanner.databinding.ActivitySettingsBinding
import ru.msklad.scanner.voice.VoiceModelState
import ru.msklad.scanner.voice.VoiceModelStatus
import ru.msklad.scanner.voice.VoiceModels
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SettingsActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySettingsBinding
    private val viewModel: SettingsViewModel by viewModels()

    /** Общая модель с главным экраном: здесь живут загрузка базы и отправка журнала. */
    private val main: MainViewModel by lazy { MainViewModel.shared(application) }

    /** Синхронизация идёт: держим кнопки неактивными и показываем прогресс. */
    private var remoteBusy = false

    /** Пользователь уже нажимал загрузку/отправку на этом экране: только тогда показываем итог. */
    private var remoteStarted = false

    /** Последнее состояние проверки документов из [SettingsViewModel]. */
    private var settingsState = SettingsState()

    /** Документы, поля которых сейчас редактируются (карандаш уже стал галочкой). */
    private val editing = mutableSetOf<DocumentType>()

    /** Проверенные документы: имя и время показываем под полем без сети. */
    private val cachedDocs = mutableMapOf<DocumentType, DocInfo>()

    /** Последнее состояние модели распознавания: по переходу DOWNLOADING → READY показываем «загружена». */
    private var voiceModelStatus: VoiceModelStatus? = null

    /** Раскрытые разделы настроек: по умолчанию все свёрнуты — на экране компактный список. */
    private val expandedSections = mutableSetOf<SettingsSection>()

    /** Разделы экрана настроек в порядке сверху вниз. */
    private enum class SettingsSection { MODE, CONNECTION, DOCUMENTS, PRINT, SYNC, STOCK, VOICE, LOG }

    /** Элементы сворачиваемого раздела: заголовок, содержимое, шеврон и сводка в заголовке. */
    private data class SectionViews(
        val header: View,
        val content: View,
        val chevron: ImageView,
        val summary: TextView,
    )

    /** Сохранение лога через системный выбор файла: без разрешений на хранилище. */
    private val createLogDocument =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri == null) return@registerForActivityResult
            runCatching {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(viewModel.exportOperationLog().toByteArray(Charsets.UTF_8))
                } ?: error(getString(R.string.error_log_file_open))
            }.onSuccess {
                Snackbar.make(binding.root, R.string.log_saved, Snackbar.LENGTH_LONG).show()
            }.onFailure { e ->
                Snackbar.make(
                    binding.root,
                    getString(R.string.log_save_error, e.message ?: e::class.java.simpleName),
                    Snackbar.LENGTH_LONG,
                ).show()
            }
        }

    /** Ручной выбор файлов модели через системный выбор документов (можно несколько за раз). */
    private val openVoiceModelFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNullOrEmpty()) return@registerForActivityResult
            viewModel.importVoiceModel(uris)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        savedInstanceState?.getStringArrayList(STATE_EXPANDED)?.forEach { name ->
            SettingsSection.values().firstOrNull { it.name == name }?.let { expandedSections += it }
        }
        setupSections()

        if (savedInstanceState == null) {
            val saved = viewModel.savedSettings()
            binding.loginEdit.setText(saved.login)
            binding.passwordEdit.setText(saved.password)
            binding.moveEdit.setText(saved.moveInput)
            binding.supplyEdit.setText(saved.supplyInput)
            binding.lossEdit.setText(saved.lossInput)
            binding.printServerEdit.setText(saved.printServer)
            binding.internalBarcodeSwitch.isChecked = saved.internalBarcodesOnly
            binding.stockSearchSwitch.isChecked = saved.stockSearchEnabled
            binding.modeGroup.check(if (saved.workMode == WorkMode.RELOCATION) R.id.modeRelocation else R.id.modeInventory)
        }
        binding.versionText.text =
            getString(R.string.app_version, packageManager.getPackageInfo(packageName, 0).versionName)
        // «Начать» больше не ходит на сервер: сохраняет настройки и сразу возвращает в сканер.
        binding.startButton.setOnClickListener { collectSettings()?.let(viewModel::start) }
        binding.downloadLogButton.setOnClickListener { createLogDocument.launch(logFileName()) }
        binding.voiceModelLoadButton.setOnClickListener { viewModel.downloadVoiceModel() }
        binding.voiceModelImportButton.setOnClickListener { openVoiceModelFiles.launch(arrayOf("*/*")) }
        binding.voiceSendButton.setOnClickListener { shareVoiceNotes() }
        binding.voiceClearButton.setOnClickListener { confirmClearVoiceNotes() }
        binding.loadBaseButton.setOnClickListener { startRemote { main.loadBase() } }
        binding.sendButton.setOnClickListener { startRemote { main.sync() } }
        // Единственное управление справочником — переключатель. Сохраняется сразу (возврат в сканер не требует
        // «Начать»). Включили — скачиваем базу остатков и номенклатуры, выключили — она удаляется.
        binding.stockSearchSwitch.setOnCheckedChangeListener { _, checked ->
            main.setStockSearchEnabled(checked)
            renderStockSummary(checked)
            if (checked && !main.stockDirectory.value.hasData) {
                startRemote { main.loadStockDirectory() }
            }
        }

        // Режим работы (1.17.0): сохраняется сразу, как и универсальный поиск.
        binding.modeGroup.setOnCheckedChangeListener { _, checkedId ->
            main.setWorkMode(if (checkedId == R.id.modeRelocation) WorkMode.RELOCATION else WorkMode.INVENTORY)
            renderModeSummary()
        }

        // Сводки в заголовках разделов видны и в свёрнутом виде, обновляются по ходу ввода.
        binding.loginEdit.doAfterTextChanged { renderConnectionSummary() }
        binding.moveEdit.doAfterTextChanged { renderDocumentsSummary() }
        binding.printServerEdit.doAfterTextChanged { renderPrintSummary() }
        renderConnectionSummary()
        renderDocumentsSummary()
        renderPrintSummary()
        renderStockSummary(binding.stockSearchSwitch.isChecked)
        renderModeSummary()

        cachedDocs.putAll(viewModel.cachedDocs())
        for (type in DocumentType.values()) setupDocRow(type)
        renderDocumentsSummary()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect { render(it) } }
                launch { viewModel.voiceModelStatus.collect { renderVoiceModel(it) } }
                launch {
                    viewModel.started.collect {
                        startActivity(MainActivity.intent(this@SettingsActivity))
                    }
                }
                launch {
                    viewModel.verified.collect { event ->
                        cachedDocs[event.type] = event.doc
                        docLayout(event.type).error = null
                        docField(event.type).clearFocus()
                        hideKeyboard(docField(event.type))
                        setEditing(event.type, false)
                        renderDocumentsSummary()
                    }
                }
                launch { main.busy.collect { renderRemoteBusy(it) } }
                launch { main.status.collect { renderRemoteStatus(it) } }
                launch { main.result.collect { renderRemoteResult(it) } }
                launch { main.snapshot.collect { renderSendButton(it) } }
            }
        }
    }

    private fun logFileName(): String =
        "msklad-log-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.getDefault()).format(Date()) + ".txt"

    private fun render(state: SettingsState) {
        settingsState = state
        renderProgress()
        // Возврат в сканер не блокируем никогда: даже если проверка документа ещё идёт.
        binding.startButton.isEnabled = true
        for (type in DocumentType.values()) docIcon(type).isEnabled = !state.loading

        val error = state.error
        binding.errorText.visibility = if (error == null) View.GONE else View.VISIBLE
        binding.errorText.text = error.orEmpty()
    }

    /** Прогресс один на экран: проверка документа и загрузка/отправка. */
    private fun renderProgress() {
        binding.progress.visibility =
            if (settingsState.loading || remoteBusy) View.VISIBLE else View.GONE
    }

    // ------------------------------------------------------------ синхронизация

    /**
     * Кнопки «Загрузить базу» и «Отправить» (перенесены с главного экрана).
     * Сначала сохраняем поля формы, чтобы запрос ушёл с теми данными,
     * которые пользователь видит на экране.
     */
    private fun startRemote(action: () -> Unit) {
        if (main.busy.value) return
        viewModel.remember(readSettings())
        main.reload()
        remoteStarted = true
        action()
        renderRemoteResult(main.result.value)
    }

    private fun renderRemoteBusy(busy: Boolean) {
        remoteBusy = busy
        renderProgress()
        renderSendButton(main.snapshot.value)
        renderSyncSummary()
    }

    /** Кнопка отправки с числом неотправленных строк + сводка последней синхронизации. */
    private fun renderSendButton(snapshot: OfflineSnapshot) {
        val open = snapshot.openEntries.size
        binding.sendButton.text =
            if (open == 0) getString(R.string.send_button_empty)
            else getString(R.string.send_button, open)
        binding.loadBaseButton.isEnabled = !remoteBusy
        binding.sendButton.isEnabled = !remoteBusy && open > 0
        renderOfflineLines(viewModel.savedSummary())
        renderSyncSummary()
    }

    private fun renderRemoteStatus(text: String) {
        binding.remoteStatusText.text = text
        binding.remoteStatusText.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
        renderSyncSummary()
    }

    /** Итог загрузки базы или отправки под кнопками: тем же цветом, что и на главном экране. */
    private fun renderRemoteResult(result: ResultView) {
        val visible = remoteStarted && result.title.isNotBlank()
        binding.syncResultText.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return
        binding.syncResultText.text = listOf(result.title, result.detail, result.extra)
            .filter { it.isNotBlank() }
            .joinToString("\n")
        val color = when (result.highlight) {
            Highlight.SUCCESS -> R.color.confirm_green
            Highlight.ERROR -> R.color.error_red
            else -> R.color.text_primary
        }
        binding.syncResultText.setTextColor(ContextCompat.getColor(this, color))
        renderOfflineLines(viewModel.savedSummary())
    }

    /** Итог последней синхронизации обновляется при каждом возврате с экрана сканирования. */
    override fun onResume() {
        super.onResume()
        renderOfflineLines(viewModel.savedSummary())
        renderModeSummary()
        viewModel.refreshVoiceModel()
        renderVoiceNotes()
    }

    // ------------------------------------------------------------ голосовые заметки (1.14.0)

    /** Статус модели, прогресс загрузки и кнопки; итог «загружена» — только по переходу из DOWNLOADING. */
    private fun renderVoiceModel(status: VoiceModelStatus) {
        val previous = voiceModelStatus
        voiceModelStatus = status
        val loading = status.state == VoiceModelState.DOWNLOADING
        binding.voiceModelLoadButton.isEnabled = !loading
        binding.voiceModelImportButton.isEnabled = !loading
        binding.voiceModelProgress.visibility = if (loading && !status.importing) View.VISIBLE else View.GONE
        binding.voiceModelProgress.progress =
            if (status.totalBytes > 0L) ((status.progressBytes * 100) / status.totalBytes).toInt().coerceIn(0, 100) else 0
        binding.voiceModelStatus.text = when (status.state) {
            VoiceModelState.READY -> getString(R.string.voice_model_status_ready)
            VoiceModelState.MISSING -> getString(R.string.voice_model_status_missing, VoiceModels.totalMegabytes())
            VoiceModelState.DOWNLOADING -> if (status.importing) {
                getString(R.string.voice_model_importing)
            } else {
                getString(
                    R.string.voice_model_downloading,
                    VoiceModels.megabytes(status.progressBytes),
                    VoiceModels.megabytes(status.totalBytes),
                )
            }
            VoiceModelState.ERROR -> getString(R.string.voice_model_status_error, status.error.orEmpty())
        }
        val wasLoading = previous?.state == VoiceModelState.DOWNLOADING
        val wasImporting = previous?.importing == true
        if (wasLoading && status.state == VoiceModelState.READY) {
            val res = if (wasImporting) R.string.voice_model_import_done else R.string.voice_model_download_done
            Snackbar.make(binding.root, res, Snackbar.LENGTH_LONG).show()
        }
        renderVoiceSummary()
    }

    /** Счётчик заметок и видимость кнопок отправки/очистки: при пустой книжке их нет. */
    private fun renderVoiceNotes() {
        val count = viewModel.voiceNotesCount()
        binding.voiceNotesStatus.text =
            if (count == 0) getString(R.string.voice_notes_status_empty)
            else getString(R.string.voice_notes_status_count, count)
        val visible = if (count > 0) View.VISIBLE else View.GONE
        binding.voiceSendButton.visibility = visible
        binding.voiceClearButton.visibility = visible
        renderVoiceSummary()
    }

    /**
     * «Отправить записную книжку»: копия txt в cacheDir/voice/share, FileProvider и нативное меню
     * «Поделиться». Сеть и новые разрешения не нужны — файл уходит через выбранное пользователем приложение.
     */
    private fun shareVoiceNotes() {
        if (viewModel.voiceNotesCount() == 0) {
            Snackbar.make(binding.root, R.string.voice_notes_file_empty, Snackbar.LENGTH_LONG).show()
            return
        }
        runCatching {
            val dir = File(cacheDir, "voice/share")
            dir.mkdirs()
            dir.listFiles()?.forEach { it.delete() }
            val file = File(dir, viewModel.voiceNotesFileName())
            if (!viewModel.exportVoiceNotesTo(file)) throw IOException(file.name)
            val uri = FileProvider.getUriForFile(this, "$packageName.voicefileprovider", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.voice_notes_share_subject))
                clipData = ClipData.newUri(contentResolver, "voice-notes", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, getString(R.string.voice_notes_share_title)))
        }.onFailure { e ->
            Snackbar.make(
                binding.root,
                getString(R.string.voice_notes_share_error, e.message ?: e::class.java.simpleName),
                Snackbar.LENGTH_LONG,
            ).show()
        }
    }

    private fun confirmClearVoiceNotes() {
        MaterialAlertDialogBuilder(this)
            .setMessage(R.string.voice_notes_clear_confirm)
            .setPositiveButton(R.string.voice_notes_clear) { _, _ ->
                viewModel.clearVoiceNotes()
                renderVoiceNotes()
                Snackbar.make(binding.root, R.string.voice_notes_cleared, Snackbar.LENGTH_LONG).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun renderOfflineLines(lines: List<String>) {
        binding.offlineText.text =
            if (lines.isEmpty()) getString(R.string.offline_empty) else lines.joinToString("\n")
    }

    // ------------------------------------------------------------ документы

    private fun setupDocRow(type: DocumentType) {
        docIcon(type).setOnClickListener { onDocIcon(type) }
        setEditing(type, false)
    }

    /**
     * Кнопка с иконкой рядом с полем документа. Карандаш включает ввод в поле и меняется
     * на галочку; нажатие на галочку проверяет документ запросом и загружает его имя и время.
     */
    private fun onDocIcon(type: DocumentType) {
        if (viewModel.state.value.loading) return
        if (type in editing) verifyDoc(type) else beginEdit(type)
    }

    private fun beginEdit(type: DocumentType) {
        docLayout(type).error = null
        setEditing(type, true)
        val field = docField(type)
        field.requestFocus()
        field.setSelection(field.text?.length ?: 0)
        showKeyboard(field)
    }

    private fun verifyDoc(type: DocumentType) {
        val layout = docLayout(type)
        val input = docField(type).text?.toString().orEmpty().trim()
        if (input.isEmpty()) {
            layout.error = getString(R.string.error_required)
            return
        }
        layout.error = null
        val settings = readSettings()
        binding.loginLayout.error =
            if (settings.login.isEmpty()) getString(R.string.error_required) else null
        binding.passwordLayout.error =
            if (settings.password.isEmpty()) getString(R.string.error_required) else null
        if (settings.login.isEmpty() || settings.password.isEmpty()) return
        viewModel.verify(settings, type, input)
    }

    private fun setEditing(type: DocumentType, on: Boolean) {
        if (on) editing += type else editing -= type
        val field = docField(type)
        field.isEnabled = true
        field.isFocusable = on
        field.isFocusableInTouchMode = on
        field.isCursorVisible = on
        val icon = docIcon(type)
        icon.setImageResource(if (on) R.drawable.ic_check else R.drawable.ic_edit)
        icon.contentDescription = getString(if (on) R.string.doc_verify else R.string.doc_edit)
        renderDocInfo(type)
    }

    /** Под полем документа: пока не проверен — название документа, после проверки — имя и время. */
    private fun renderDocInfo(type: DocumentType) {
        val layout = docLayout(type)
        if (type in editing) {
            layout.helperText = getString(docTitleRes(type))
            return
        }
        val doc = cachedDocs[type]
        if (doc == null || doc.name.isBlank()) {
            layout.helperText = getString(docTitleRes(type))
            return
        }
        val moment = formatDocMoment(doc.moment)
        layout.helperText = if (moment.isEmpty()) doc.name else getString(R.string.doc_loaded, doc.name, moment)
    }

    private fun docField(type: DocumentType): TextInputEditText = when (type) {
        DocumentType.MOVE -> binding.moveEdit
        DocumentType.SUPPLY -> binding.supplyEdit
        DocumentType.LOSS -> binding.lossEdit
    }

    private fun docLayout(type: DocumentType): TextInputLayout = when (type) {
        DocumentType.MOVE -> binding.moveLayout
        DocumentType.SUPPLY -> binding.supplyLayout
        DocumentType.LOSS -> binding.lossLayout
    }

    private fun docIcon(type: DocumentType): ImageButton = when (type) {
        DocumentType.MOVE -> binding.moveEditButton
        DocumentType.SUPPLY -> binding.supplyEditButton
        DocumentType.LOSS -> binding.lossEditButton
    }

    private fun docTitleRes(type: DocumentType): Int = when (type) {
        DocumentType.MOVE -> R.string.doc_move
        DocumentType.SUPPLY -> R.string.doc_supply_title
        DocumentType.LOSS -> R.string.doc_loss_title
    }

    private fun showKeyboard(target: View) {
        target.post {
            val imm = getSystemService(InputMethodManager::class.java) ?: return@post
            imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideKeyboard(target: View) {
        val imm = getSystemService(InputMethodManager::class.java) ?: return
        imm.hideSoftInputFromWindow(target.windowToken, 0)
    }

    // ------------------------------------------------------------ настройки

    /** Все поля формы как есть, без проверок: и для старта, и для проверки документа. */
    private fun readSettings(): Settings {
        val saved = viewModel.savedSettings()
        return Settings(
            login = binding.loginEdit.text?.toString().orEmpty().trim(),
            password = binding.passwordEdit.text?.toString().orEmpty(),
            moveInput = binding.moveEdit.text?.toString().orEmpty().trim(),
            printServer = binding.printServerEdit.text?.toString().orEmpty().trim(),
            supplyInput = binding.supplyEdit.text?.toString().orEmpty().trim(),
            lossInput = binding.lossEdit.text?.toString().orEmpty().trim(),
            internalBarcodesOnly = binding.internalBarcodeSwitch.isChecked,
            batchSize = saved.batchSize,
            stockSearchEnabled = binding.stockSearchSwitch.isChecked,
            workMode = if (binding.modeGroup.checkedRadioButtonId == R.id.modeRelocation) {
                WorkMode.RELOCATION
            } else {
                WorkMode.INVENTORY
            },
        )
    }

    /** Проверяет поля и собирает настройки; null — если есть ошибки ввода. */
    private fun collectSettings(): Settings? {
        val settings = readSettings()

        binding.loginLayout.error = if (settings.login.isEmpty()) getString(R.string.error_required) else null
        binding.passwordLayout.error = if (settings.password.isEmpty()) getString(R.string.error_required) else null
        binding.moveLayout.error = if (settings.moveInput.isEmpty()) getString(R.string.error_required) else null
        val printServerValid = settings.printServer.isEmpty() || PrintServerAddress.parse(settings.printServer) != null
        binding.printServerLayout.error =
            if (printServerValid) null else getString(R.string.error_print_server)
        val invalid = buildList {
            if (settings.login.isEmpty() || settings.password.isEmpty()) add(SettingsSection.CONNECTION)
            if (settings.moveInput.isEmpty()) add(SettingsSection.DOCUMENTS)
            if (!printServerValid) add(SettingsSection.PRINT)
        }
        if (invalid.isNotEmpty()) {
            // Ошибка может быть в свёрнутом разделе — раскрываем его и прокручиваем к нему.
            invalid.forEach { expandSection(it) }
            scrollToSection(invalid.first())
            return null
        }
        return settings
    }

    // ------------------------------------------------------------ сворачиваемые разделы

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(STATE_EXPANDED, ArrayList(expandedSections.map { it.name }))
    }

    private fun sectionViews(section: SettingsSection): SectionViews = when (section) {
        SettingsSection.MODE -> SectionViews(
            binding.sectionModeHeader,
            binding.sectionModeContent,
            binding.sectionModeChevron,
            binding.summaryMode,
        )
        SettingsSection.CONNECTION -> SectionViews(
            binding.sectionConnectionHeader,
            binding.sectionConnectionContent,
            binding.sectionConnectionChevron,
            binding.summaryConnection,
        )
        SettingsSection.DOCUMENTS -> SectionViews(
            binding.sectionDocumentsHeader,
            binding.sectionDocumentsContent,
            binding.sectionDocumentsChevron,
            binding.summaryDocuments,
        )
        SettingsSection.PRINT -> SectionViews(
            binding.sectionPrintHeader,
            binding.sectionPrintContent,
            binding.sectionPrintChevron,
            binding.summaryPrint,
        )
        SettingsSection.SYNC -> SectionViews(
            binding.sectionSyncHeader,
            binding.sectionSyncContent,
            binding.sectionSyncChevron,
            binding.summarySync,
        )
        SettingsSection.STOCK -> SectionViews(
            binding.sectionStockHeader,
            binding.sectionStockContent,
            binding.sectionStockChevron,
            binding.summaryStock,
        )
        SettingsSection.VOICE -> SectionViews(
            binding.sectionVoiceHeader,
            binding.sectionVoiceContent,
            binding.sectionVoiceChevron,
            binding.summaryVoice,
        )
        SettingsSection.LOG -> SectionViews(
            binding.sectionLogHeader,
            binding.sectionLogContent,
            binding.sectionLogChevron,
            binding.summaryLog,
        )
    }

    private fun setupSections() {
        for (section in SettingsSection.values()) {
            val views = sectionViews(section)
            views.header.setOnClickListener { toggleSection(section) }
            applySectionState(section, animate = false)
        }
    }

    private fun toggleSection(section: SettingsSection) {
        if (!expandedSections.remove(section)) expandedSections.add(section)
        applySectionState(section, animate = true)
    }

    private fun expandSection(section: SettingsSection) {
        if (expandedSections.add(section)) applySectionState(section, animate = false)
    }

    /** Раскрыть раздел и прокрутить к его заголовку (после перерисовки, когда раздел уже в разметке). */
    private fun scrollToSection(section: SettingsSection) {
        val header = sectionViews(section).header
        header.doOnLayout { binding.settingsScroll.smoothScrollTo(0, header.top) }
    }

    private fun applySectionState(section: SettingsSection, animate: Boolean) {
        val expanded = section in expandedSections
        val views = sectionViews(section)
        views.content.visibility = if (expanded) View.VISIBLE else View.GONE
        val rotation = if (expanded) 180f else 0f
        if (animate) {
            views.chevron.animate().rotation(rotation).setDuration(CHEVRON_ANIM_MS).start()
        } else {
            views.chevron.rotation = rotation
        }
    }

    // ------------------------------------------------------------ сводки в заголовках разделов

    /** Подключение: логин или «не заполнено». */
    private fun renderConnectionSummary() {
        val login = binding.loginEdit.text?.toString().orEmpty().trim()
        sectionViews(SettingsSection.CONNECTION).summary.text =
            if (login.isEmpty()) getString(R.string.settings_summary_not_set) else login
    }

    /** Документы: проверенное перемещение (имя · дата) или введённый номер. */
    private fun renderDocumentsSummary() {
        val input = binding.moveEdit.text?.toString().orEmpty().trim()
        val doc = cachedDocs[DocumentType.MOVE]?.takeIf { input.isNotEmpty() && (it.input == null || it.input == input) }
        val text = when {
            doc != null && doc.name.isNotBlank() -> {
                val moment = formatDocMoment(doc.moment)
                if (moment.isEmpty()) doc.name else getString(R.string.doc_loaded, doc.name, moment)
            }
            input.isEmpty() -> getString(R.string.settings_summary_documents_none)
            else -> getString(R.string.settings_summary_documents, input)
        }
        sectionViews(SettingsSection.DOCUMENTS).summary.text = text
    }

    /** Печать этикеток: адрес сервера печати или «Сервер не задан». */
    private fun renderPrintSummary() {
        val server = binding.printServerEdit.text?.toString().orEmpty().trim()
        sectionViews(SettingsSection.PRINT).summary.text =
            server.ifEmpty { getString(R.string.settings_summary_print_none) }
    }

    /** Остатки по складам: включён ли универсальный поиск. */
    /** Режим работы: «Инвентаризация» или «Перемещения» в сводке раздела. */
    private fun renderModeSummary() {
        val relocation = binding.modeGroup.checkedRadioButtonId == R.id.modeRelocation
        sectionViews(SettingsSection.MODE).summary.text = getString(
            if (relocation) R.string.settings_summary_mode_relocation else R.string.settings_summary_mode_inventory,
        )
    }

    private fun renderStockSummary(checked: Boolean) {
        sectionViews(SettingsSection.STOCK).summary.text = getString(
            if (checked) R.string.settings_summary_stock_on else R.string.settings_summary_stock_off,
        )
    }

    /** Синхронизация: идёт операция (строка статуса) или очередь неотправленных строк. */
    private fun renderSyncSummary() {
        val text = when {
            remoteBusy -> binding.remoteStatusText.text?.toString().orEmpty()
                .ifBlank { getString(R.string.settings_summary_sync_busy) }
            else -> {
                val open = main.snapshot.value.openEntries.size
                if (open == 0) getString(R.string.settings_summary_sync_idle)
                else getString(R.string.settings_summary_sync_pending, open)
            }
        }
        sectionViews(SettingsSection.SYNC).summary.text = text
    }

    /** Голосовые заметки: состояние модели и число заметок в книжке. */
    private fun renderVoiceSummary() {
        val text = when (voiceModelStatus?.state) {
            VoiceModelState.READY -> getString(R.string.settings_summary_voice_ready, viewModel.voiceNotesCount())
            VoiceModelState.DOWNLOADING -> getString(R.string.settings_summary_voice_downloading)
            VoiceModelState.ERROR -> getString(R.string.settings_summary_voice_error)
            else -> getString(R.string.settings_summary_voice_missing)
        }
        sectionViews(SettingsSection.VOICE).summary.text = text
    }

    private companion object {
        const val STATE_EXPANDED = "expanded_sections"
        const val CHEVRON_ANIM_MS = 150L
    }
}
