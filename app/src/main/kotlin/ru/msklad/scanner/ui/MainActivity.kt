package ru.msklad.scanner.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.launch
import ru.msklad.scanner.R
import ru.msklad.scanner.data.DocInfo
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.JournalEntry
import ru.msklad.scanner.data.OfflineItem
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.StockItem
import ru.msklad.scanner.databinding.ActivityMainBinding
import ru.msklad.scanner.ui.adapters.JournalAdapter
import ru.msklad.scanner.ui.dialogs.StockSearchDialog
import ru.msklad.scanner.ui.dialogs.StoreItemsDialog

/**
 * Главный экран: сканер, ручной ввод и журнал строк.
 *
 * Экран ничего не решает про остатки и отправку — только показывает состояние [MainViewModel]
 * и передаёт ему действия. Ошибки и итоги выводятся в блоке результата, а не в Snackbar:
 * нижнюю часть экрана занимает журнал, и всплывающее сообщение его перекрывает.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var sounds: SoundPlayer
    private lateinit var adapter: JournalAdapter

    // Модель общая с настройками: загрузка базы и отправка живут там же, где и журнал.
    private val viewModel: MainViewModel by lazy { MainViewModel.shared(application) }

    private var snapshot: OfflineSnapshot = OfflineSnapshot()
    private var docs: Map<DocumentType, DocInfo> = emptyMap()

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            camera.onPermissionResult(granted)
        }

    private val camera: CameraController by lazy {
        CameraController(
            this, binding, viewModel,
            requestCameraPermission = { cameraPermission.launch(Manifest.permission.CAMERA) },
            focusManualInput = ::focusManualInput,
        )
    }

    /** Разрешение на микрофон для голосовых заметок (1.14.0). */
    private val micPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            voice.onPermissionResult(granted)
        }

    /** Ручной выбор файлов модели: системный выбор документов, без разрешений на хранилище. */
    private val voiceModelPick =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (!uris.isNullOrEmpty()) voice.onModelFilesPicked(uris)
        }

    private val voice: VoiceController by lazy {
        VoiceController(
            this, binding,
            requestMicPermission = { micPermission.launch(Manifest.permission.RECORD_AUDIO) },
            pickModelFiles = { voiceModelPick.launch(arrayOf("*/*")) },
        )
    }

    private val renderer: MainScreenRenderer by lazy {
        MainScreenRenderer(this, binding, adapter, viewModel) { snapshot }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        sounds = SoundPlayer(this)
        adapter = JournalAdapter(
            context = this,
            onMinus = { viewModel.adjust(it, -1.0) },
            onPlus = { viewModel.adjust(it, 1.0) },
            onDelete = { viewModel.remove(it) },
            onLongClick = { copyCodeToInput(it) },
        )

        binding.journalList.layoutManager = LinearLayoutManager(this)
        binding.journalList.adapter = adapter

        binding.settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.scannerToggle.setOnClickListener { camera.toggle() }
        binding.sourceStoreText.setOnClickListener { showStoreItems(onTarget = false) }
        binding.targetStoreText.setOnClickListener { showStoreItems(onTarget = true) }
        binding.submitButton.setOnClickListener { submitManual() }
        binding.quantityMinus.setOnClickListener { stepQuantity(-1.0) }
        binding.quantityPlus.setOnClickListener { stepQuantity(1.0) }
        binding.clearButton.setOnClickListener { confirmClear() }
        binding.fillLossButton.setOnClickListener { confirmFillLoss() }
        // Универсальный поиск по складам (1.11.0): одна лупа в строке П·О·С, рядом с кнопкой сканера.
        binding.stockSearchButton.setOnClickListener { showStockSearch() }

        setupVoiceButton()
        voice.attach()

        val submitOnDone = TextView.OnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submitManual()
                true
            } else {
                false
            }
        }
        binding.codeEdit.setOnEditorActionListener(submitOnDone)
        binding.quantityEdit.setOnEditorActionListener(submitOnDone)

        // Крестик в конце поля кода: виден, когда в поле что-то есть; одно нажатие — поле пустое.
        binding.codeClear.setOnClickListener {
            binding.codeEdit.setText("")
            binding.codeEdit.requestFocus()
            showKeyboard(binding.codeEdit)
        }
        binding.codeEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                binding.codeClear.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
        })

        binding.docToggle.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) viewModel.setDocType(docFromButtonId(checkedId))
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.sounds.collect { sounds.play(it) } }
                launch {
                    viewModel.clearInput.collect {
                        binding.codeEdit.setText("")
                        binding.quantityEdit.setText("")
                        binding.codeEdit.requestFocus()
                    }
                }
                launch { viewModel.result.collect { renderer.renderResult(it) } }
                launch { viewModel.status.collect { renderer.renderStatus(it) } }
                launch { viewModel.busy.collect { renderer.renderBusy(it) } }
                launch { viewModel.scannerOn.collect { camera.update() } }
                launch {
                    viewModel.docType.collect {
                        if (binding.docToggle.checkedButtonId != docButtonId(it)) {
                            binding.docToggle.check(docButtonId(it))
                        }
                        renderer.renderSubtitle()
                        renderer.renderFillLossButton()
                    }
                }
                launch {
                    viewModel.docs.collect {
                        docs = it
                        renderer.renderSubtitle()
                        renderer.renderDocButtons()
                    }
                }
                launch {
                    viewModel.snapshot.collect {
                        snapshot = it
                        renderer.renderJournal()
                        renderer.renderSubtitle()
                    }
                }
                launch { viewModel.stockSearchEnabled.collect { renderer.renderStockButtons() } }
            }
        }

        camera.update()
    }

    override fun onResume() {
        super.onResume()
        // Настройки могли измениться на другом экране: креды, документы, размер пачки.
        viewModel.reload()
        renderer.renderSubtitle()
        renderer.renderDocButtons()
        renderer.renderFillLossButton()
        camera.update()
    }

    override fun onDestroy() {
        voice.release()
        camera.release()
        sounds.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------ действия

    /**
     * Кнопка микрофона (1.14.0): нажал и держишь — запись, отпустил — распознавание и окно проверки.
     * Не OnClickListener: нужны ACTION_DOWN/UP/CANCEL, поэтому OnTouchListener.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun setupVoiceButton() {
        binding.voiceButton.setOnTouchListener { button, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    button.isPressed = true
                    voice.onPressStart()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    button.isPressed = false
                    button.performClick()
                    voice.onPressEnd()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    button.isPressed = false
                    voice.onPressCancel()
                    true
                }
                else -> false
            }
        }
    }

    private fun submitManual() {
        viewModel.submit(
            binding.codeEdit.text?.toString().orEmpty(),
            binding.quantityEdit.text?.toString().orEmpty(),
        )
    }

    /**
     * Окно «позиции склада»: список того, что лежит на складе, с поиском по коду и названию.
     * Само окно — в [StoreItemsDialog]; здесь выбор склада и что делать с выбранной позицией.
     */
    private fun showStoreItems(onTarget: Boolean) {
        if (!snapshot.hasBase) return
        val storeName = if (onTarget) snapshot.targetName else snapshot.sourceName
        StoreItemsDialog.show(this, storeName, viewModel.storeItems(onTarget), onTarget, snapshot) { item, target, cellId ->
            // Ячейка из фильтра списка: строка списания/оприходования пойдёт в неё (1.16.0).
            viewModel.rememberPickCell(cellId, target)
            pickCode(item, target)
        }
    }

    /**
     * Выбранная позиция: код в поле ввода, а в количество — остаток на выбранном складе.
     * Остаток можно сразу поправить кнопками −/+.
     */
    private fun pickCode(item: OfflineItem, onTarget: Boolean) {
        binding.codeEdit.setText(viewModel.pickCode(item))
        binding.quantityEdit.setText(viewModel.pickQuantity(item, onTarget))
        binding.quantityEdit.requestFocus()
        binding.quantityEdit.setSelection(binding.quantityEdit.text?.length ?: 0)
        showKeyboard(binding.quantityEdit)
    }

    /**
     * Длинное нажатие на строку журнала: код из строки возвращается в поле ввода,
     * чтобы тем же товаром можно было ввести ещё одну строку без ручного набора.
     */
    private fun copyCodeToInput(entry: JournalEntry) {
        binding.codeEdit.setText(viewModel.copyCode(entry))
        binding.codeEdit.setSelection(binding.codeEdit.text?.length ?: 0)
        binding.codeEdit.requestFocus()
        showKeyboard(binding.codeEdit)
    }

    // ------------------------------------------------------------ склады позиции (1.11.0)

    /**
     * Лупа в строке П·О·С: окно универсального поиска по всей номенклатуре из тяжёлого
     * справочника. Само окно — в [StockSearchDialog]; выбор позиции — [pickStockCode].
     */
    private fun showStockSearch() {
        val directory = viewModel.stockDirectory.value
        if (!directory.hasData) {
            Snackbar.make(binding.root, R.string.stock_directory_empty, Snackbar.LENGTH_LONG).show()
            return
        }
        StockSearchDialog.show(this, directory) { item -> pickStockCode(item) }
    }

    /** Выбор позиции в окне поиска: в поле кода уходит её код (или название, если кода нет). */
    private fun pickStockCode(item: StockItem) {
        binding.codeEdit.setText(viewModel.pickStockCode(item))
        binding.codeEdit.setSelection(binding.codeEdit.text?.length ?: 0)
    }

    /** Кнопки −/+ рядом с полем количества: шаг 1, не ниже нуля. */
    private fun stepQuantity(delta: Double) {
        val text = viewModel.quantityAfterStep(binding.quantityEdit.text?.toString().orEmpty(), delta)
        binding.quantityEdit.setText(text)
        binding.quantityEdit.setSelection(text.length)
    }

    /** Режим ручного ввода: фокус в код и цифровая клавиатура, как при вводе количества. */
    private fun focusManualInput() {
        binding.codeEdit.requestFocus()
        showKeyboard(binding.codeEdit)
    }

    private fun showKeyboard(target: View) {
        target.post {
            val imm = getSystemService(InputMethodManager::class.java) ?: return@post
            imm.showSoftInput(target, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    /** Очистка журнала необратима: строки ещё не уехали на сервер, восстановить их неоткуда. */
    private fun confirmClear() {
        if (snapshot.entries.isEmpty()) return
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.clear_journal_title)
            .setMessage(R.string.clear_journal_confirm)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> viewModel.clearJournal() }
            .show()
    }

    /** Подтверждение перед переносом всех остатков исходного склада в списание. */
    private fun confirmFillLoss() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.fill_loss_button)
            .setMessage(getString(R.string.fill_loss_confirm, snapshot.liveSourceCount()))
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ -> viewModel.fillLoss() }
            .show()
    }

    private val docButtons = mapOf(
        R.id.docMove to DocumentType.MOVE,
        R.id.docSupply to DocumentType.SUPPLY,
        R.id.docLoss to DocumentType.LOSS,
    )

    private fun docButtonId(type: DocumentType): Int = docButtons.entries.first { it.value == type }.key

    private fun docFromButtonId(id: Int): DocumentType = docButtons[id] ?: DocumentType.MOVE

    // ------------------------------------------------------------ журнал

    companion object {
        /**
         * Документы берутся из кэша OfflineStore: экран не зависит от переданного Intent
         * и переживает смерть процесса.
         */
        fun intent(context: android.content.Context): Intent =
            Intent(context, MainActivity::class.java)
    }

}
