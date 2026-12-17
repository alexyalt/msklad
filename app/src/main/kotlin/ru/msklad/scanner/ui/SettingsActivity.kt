package ru.msklad.scanner.ui

import android.os.Bundle
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.ImageButton
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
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
import ru.msklad.scanner.data.StockDirectory
import ru.msklad.scanner.data.formatDocMoment
import ru.msklad.scanner.databinding.ActivitySettingsBinding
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

    /** Сохранение лога через системный выбор файла: без разрешений на хранилище. */
    private val createLogDocument =
        registerForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
            if (uri == null) return@registerForActivityResult
            runCatching {
                contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(viewModel.exportOperationLog().toByteArray(Charsets.UTF_8))
                } ?: error("не удалось открыть файл для записи")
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)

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
        }
        binding.versionText.text =
            getString(R.string.app_version, packageManager.getPackageInfo(packageName, 0).versionName)
        // «Начать» больше не ходит на сервер: сохраняет настройки и сразу возвращает в сканер.
        binding.startButton.setOnClickListener { collectSettings()?.let(viewModel::start) }
        binding.downloadLogButton.setOnClickListener { createLogDocument.launch(logFileName()) }
        binding.loadBaseButton.setOnClickListener { startRemote { main.loadBase() } }
        binding.sendButton.setOnClickListener { startRemote { main.sync() } }
        // Тяжёлый справочник «остатки по складам + вся номенклатура»: только по кнопке.
        binding.loadStockButton.setOnClickListener { startRemote { main.loadStockDirectory() } }
        // Переключатель сохраняется сразу (возврат в сканер не требует «Начать»). Включили без
        // загруженного справочника — сразу грузим: иначе лупа на главном экране бесполезна.
        binding.stockSearchSwitch.setOnCheckedChangeListener { _, checked ->
            main.setStockSearchEnabled(checked)
            if (checked && !main.stockDirectory.value.hasData) {
                startRemote { main.loadStockDirectory() }
            }
        }

        cachedDocs.putAll(viewModel.cachedDocs())
        for (type in DocumentType.values()) setupDocRow(type)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.state.collect { render(it) } }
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
                    }
                }
                launch { main.busy.collect { renderRemoteBusy(it) } }
                launch { main.status.collect { renderRemoteStatus(it) } }
                launch { main.result.collect { renderRemoteResult(it) } }
                launch { main.snapshot.collect { renderSendButton(it) } }
                launch { main.stockDirectory.collect { renderStockDirectory(it) } }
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
    }

    /**
     * Под кнопкой тяжёлого справочника: что уже лежит в памяти — сколько позиций, сколько складов
     * и когда загружено. Пусто — «Не загружено».
     */
    private fun renderStockDirectory(directory: StockDirectory) {
        binding.stockDirectoryText.text = if (!directory.hasData) {
            getString(R.string.stock_directory_absent)
        } else {
            val time = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
                .format(Date(directory.savedAt))
            getString(R.string.stock_directory_loaded, directory.items.size, directory.stores.size, time)
        }
    }

    /** Кнопка отправки с числом неотправленных строк + сводка последней синхронизации. */
    private fun renderSendButton(snapshot: OfflineSnapshot) {
        val open = snapshot.openEntries.size
        binding.sendButton.text =
            if (open == 0) getString(R.string.send_button_empty)
            else getString(R.string.send_button, open)
        binding.loadBaseButton.isEnabled = !remoteBusy
        binding.loadStockButton.isEnabled = !remoteBusy
        binding.sendButton.isEnabled = !remoteBusy && open > 0
        renderOfflineLines(viewModel.savedSummary())
    }

    private fun renderRemoteStatus(text: String) {
        binding.remoteStatusText.text = text
        binding.remoteStatusText.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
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
        if (settings.login.isEmpty() || settings.password.isEmpty() || settings.moveInput.isEmpty() || !printServerValid) {
            return null
        }
        return settings
    }
}
