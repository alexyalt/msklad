package ru.msklad.scanner.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import kotlinx.coroutines.launch
import ru.msklad.scanner.R
import ru.msklad.scanner.data.CodeInput
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.formatQuantity
import ru.msklad.scanner.data.JournalEntry
import ru.msklad.scanner.data.LineState
import ru.msklad.scanner.data.OfflineItem
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.StockItem
import ru.msklad.scanner.data.StorePicker
import ru.msklad.scanner.data.StoreStock
import ru.msklad.scanner.data.withUom
import ru.msklad.scanner.databinding.ActivityMainBinding
import ru.msklad.scanner.databinding.DialogStockSearchBinding
import ru.msklad.scanner.databinding.DialogStoreItemsBinding
import ru.msklad.scanner.databinding.ItemJournalBinding
import ru.msklad.scanner.databinding.ItemStoreRowBinding
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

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
    private lateinit var analysisExecutor: ExecutorService
    private lateinit var adapter: JournalAdapter

    // Модель общая с настройками: загрузка базы и отправка живут там же, где и журнал.
    private val viewModel: MainViewModel by lazy { MainViewModel.shared(application) }
    private val barcodeScanner = BarcodeScanning.getClient()

    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraActive = false
    private var scannerWasOn = false
    private var snapshot: OfflineSnapshot = OfflineSnapshot()
    private var docs: Map<DocumentType, ru.msklad.scanner.data.DocInfo> = emptyMap()

    /** Позиция, для которой сейчас раскрыта панель складов (лупа у поля кода). null — панель скрыта. */
    private var stockPanelItem: StockItem? = null

    private val cameraPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                viewModel.setScannerOn(true)
            } else {
                viewModel.setScannerOn(false)
                Snackbar.make(binding.root, R.string.camera_denied, Snackbar.LENGTH_LONG).show()
            }
            updateCamera()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        sounds = SoundPlayer(this)
        analysisExecutor = Executors.newSingleThreadExecutor()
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
        binding.scannerToggle.setOnClickListener { toggleScanner() }
        binding.sourceStoreText.setOnClickListener { showStoreItems(onTarget = false) }
        binding.targetStoreText.setOnClickListener { showStoreItems(onTarget = true) }
        binding.submitButton.setOnClickListener { submitManual() }
        binding.quantityMinus.setOnClickListener { stepQuantity(-1.0) }
        binding.quantityPlus.setOnClickListener { stepQuantity(1.0) }
        binding.checkButton.setOnClickListener { viewModel.checkDelivery() }
        binding.clearButton.setOnClickListener { confirmClear() }
        binding.fillLossButton.setOnClickListener { confirmFillLoss() }
        // Универсальный поиск по складам (1.11.0): лупа в строке П·О·С и лупа у поля кода.
        binding.stockSearchButton.setOnClickListener { showStockSearch() }
        binding.codeStockButton.setOnClickListener { toggleStockPanel() }
        binding.stockPanelClose.setOnClickListener { hideStockPanel() }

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
                // Код поменялся — панель складов прежней позиции больше не актуальна.
                hideStockPanel()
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
                launch { viewModel.result.collect { renderResult(it) } }
                launch { viewModel.status.collect { renderStatus(it) } }
                launch { viewModel.busy.collect { renderBusy(it) } }
                launch { viewModel.scannerOn.collect { updateCamera() } }
                launch {
                    viewModel.docType.collect {
                        if (binding.docToggle.checkedButtonId != docButtonId(it)) {
                            binding.docToggle.check(docButtonId(it))
                        }
                        renderSubtitle()
                        renderFillLossButton()
                    }
                }
                launch {
                    viewModel.docs.collect {
                        docs = it
                        renderSubtitle()
                        renderDocButtons()
                    }
                }
                launch {
                    viewModel.snapshot.collect {
                        snapshot = it
                        renderJournal()
                        renderSubtitle()
                        renderStockPanel()
                    }
                }
                launch { viewModel.stockSearchEnabled.collect { renderStockButtons() } }
                launch { viewModel.stockDirectory.collect { renderStockPanel() } }
            }
        }

        updateCamera()
    }

    override fun onResume() {
        super.onResume()
        // Настройки могли измениться на другом экране: креды, документы, размер пачки.
        viewModel.reload()
        renderSubtitle()
        renderDocButtons()
        renderFillLossButton()
        updateCamera()
    }

    override fun onDestroy() {
        cameraProvider?.unbindAll()
        barcodeScanner.close()
        analysisExecutor.shutdown()
        sounds.release()
        super.onDestroy()
    }

    // ------------------------------------------------------------ камера

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun toggleScanner() {
        if (viewModel.scannerOn.value) {
            viewModel.setScannerOn(false)
        } else if (hasCameraPermission()) {
            viewModel.setScannerOn(true)
        } else {
            cameraPermission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun updateCamera() {
        val scannerOn = viewModel.scannerOn.value
        // Кнопка в строке П·О·С показывает действие: выкл. → камера («включить»), вкл. → перечёркнутая камера.
        binding.scannerToggle.setImageResource(if (scannerOn) R.drawable.ic_camera_off else R.drawable.ic_camera)
        binding.scannerToggle.contentDescription =
            getString(if (scannerOn) R.string.scanner_turn_off else R.string.scanner_turn_on)
        // Кадр камеры — wrap_content: off скрывает его целиком (превью 190dp);
        // остальные блоки поднимаются на освободившееся место, журнал (weight=1) растёт.
        binding.cameraFrame.visibility = if (scannerOn) View.VISIBLE else View.GONE
        binding.previewView.visibility = if (scannerOn) View.VISIBLE else View.GONE

        if (!scannerOn) {
            cameraProvider?.unbindAll()
            cameraActive = false
            // Переключились в ручной ввод — сразу показываем клавиатуру, как при вводе количества.
            if (scannerWasOn) focusManualInput()
            scannerWasOn = false
            return
        }
        scannerWasOn = true
        if (!hasCameraPermission()) {
            cameraPermission.launch(Manifest.permission.CAMERA)
            return
        }
        if (!cameraActive) {
            cameraActive = true
            startCamera()
        }
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = try {
                future.get()
            } catch (e: Exception) {
                cameraActive = false
                Snackbar.make(binding.root, R.string.camera_failed, Snackbar.LENGTH_LONG).show()
                return@addListener
            }
            cameraProvider = provider

            val preview = Preview.Builder().build()
            preview.setSurfaceProvider(binding.previewView.surfaceProvider)

            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
            analysis.setAnalyzer(analysisExecutor) { proxy -> analyze(proxy) }

            try {
                provider.unbindAll()
                provider.bindToLifecycle(
                    this,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
            } catch (e: Exception) {
                cameraActive = false
                Snackbar.make(binding.root, R.string.camera_failed, Snackbar.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun analyze(proxy: ImageProxy) {
        val media = proxy.image
        if (media == null) {
            proxy.close()
            return
        }
        val image = InputImage.fromMediaImage(media, proxy.imageInfo.rotationDegrees)
        barcodeScanner.process(image)
            .addOnSuccessListener { barcodes ->
                val code = barcodes.firstNotNullOfOrNull { it.rawValue?.takeIf(String::isNotBlank) }
                if (code != null && viewModel.onScanned(code)) {
                    binding.codeEdit.setText(code)
                }
            }
            .addOnCompleteListener { proxy.close() }
    }

    // ------------------------------------------------------------ действия

    private fun submitManual() {
        viewModel.submit(
            binding.codeEdit.text?.toString().orEmpty(),
            binding.quantityEdit.text?.toString().orEmpty(),
        )
    }

    /**
     * Окно «позиции склада»: список того, что лежит на складе, с поиском по коду и названию.
     *
     * Нужно, когда код товара неизвестен: нашли глазами, нажали — код ушёл в поле ручного ввода,
     * осталось набрать количество.
     */
    private fun showStoreItems(onTarget: Boolean) {
        if (!snapshot.hasBase) return
        val all = viewModel.storeItems(onTarget)
        val storeName = if (onTarget) snapshot.targetName else snapshot.sourceName

        val dialogBinding = DialogStoreItemsBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.close, null)
            .create()
        dialogBinding.storeDialogTitle.text = getString(R.string.store_items_title, storeName)
        dialogBinding.storeDialogClose.setOnClickListener { dialog.dismiss() }

        if (all.isEmpty()) {
            dialogBinding.storeSearchLayout.visibility = View.GONE
            dialogBinding.storeItemList.visibility = View.GONE
            dialogBinding.storeEmptyHint.setText(R.string.store_empty)
            dialogBinding.storeEmptyHint.visibility = View.VISIBLE
            dialog.show()
            return
        }

        // Список не выше половины экрана: поле поиска должно оставаться на виду.
        val maxHeight = (resources.displayMetrics.heightPixels * 0.45).toInt()
        dialogBinding.storeItemList.layoutParams =
            dialogBinding.storeItemList.layoutParams.apply { height = minOf(height, maxHeight) }

        val adapter = StoreItemAdapter(onTarget) { item ->
            dialog.dismiss()
            pickCode(item, onTarget)
        }
        dialogBinding.storeItemList.layoutManager = LinearLayoutManager(this)
        dialogBinding.storeItemList.adapter = adapter
        adapter.submit(all)

        dialogBinding.storeSearchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val found = StorePicker.filter(all, s?.toString().orEmpty())
                adapter.submit(found)
                dialogBinding.storeEmptyHint.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
                dialogBinding.storeItemList.visibility = if (found.isEmpty()) View.GONE else View.VISIBLE
            }
        })
        dialog.show()
    }

    /**
     * Выбранная позиция: код в поле ввода, а в количество — остаток на выбранном складе.
     * Остаток можно сразу поправить кнопками −/+.
     */
    private fun pickCode(item: OfflineItem, onTarget: Boolean) {
        binding.codeEdit.setText(item.code.ifBlank { item.name })
        binding.quantityEdit.setText(formatQuantity(StorePicker.quantity(item, onTarget)))
        binding.quantityEdit.requestFocus()
        binding.quantityEdit.setSelection(binding.quantityEdit.text?.length ?: 0)
        showKeyboard(binding.quantityEdit)
    }

    /**
     * Длинное нажатие на строку журнала: код из строки возвращается в поле ввода,
     * чтобы тем же товаром можно было ввести ещё одну строку без ручного набора.
     */
    private fun copyCodeToInput(entry: JournalEntry) {
        binding.codeEdit.setText(entry.code)
        binding.codeEdit.setSelection(binding.codeEdit.text?.length ?: 0)
        binding.codeEdit.requestFocus()
        showKeyboard(binding.codeEdit)
    }

    // ------------------------------------------------------------ склады позиции (1.11.0)

    /**
     * Лупа в строке П·О·С: окно универсального поиска по всей номенклатуре из тяжёлого
     * справочника. Поиск с автодополнением по коду, штрихкоду, артикулу и названию; нажатие на
     * позицию копирует её код в поле ввода и закрывает окно.
     */
    private fun showStockSearch() {
        val directory = viewModel.stockDirectory.value
        if (!directory.hasData) {
            Snackbar.make(binding.root, R.string.stock_directory_empty, Snackbar.LENGTH_LONG).show()
            return
        }

        val dialogBinding = DialogStockSearchBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this)
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.close, null)
            .create()
        dialogBinding.stockSearchDialogClose.setOnClickListener { dialog.dismiss() }

        val maxHeight = (resources.displayMetrics.heightPixels * 0.45).toInt()
        dialogBinding.stockSearchList.layoutParams =
            dialogBinding.stockSearchList.layoutParams.apply { height = minOf(height, maxHeight) }

        val adapter = StockSearchAdapter { item ->
            dialog.dismiss()
            pickStockCode(item)
        }
        dialogBinding.stockSearchList.layoutManager = LinearLayoutManager(this)
        dialogBinding.stockSearchList.adapter = adapter
        adapter.submit(directory.search(""))

        dialogBinding.stockSearchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                val found = directory.search(s?.toString().orEmpty())
                adapter.submit(found)
                dialogBinding.stockSearchEmptyHint.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
                dialogBinding.stockSearchList.visibility = if (found.isEmpty()) View.GONE else View.VISIBLE
            }
        })
        dialog.show()
    }

    /** Выбор позиции в окне поиска: в поле кода уходит её код (или название, если кода нет). */
    private fun pickStockCode(item: StockItem) {
        binding.codeEdit.setText(item.code.ifBlank { item.name })
        binding.codeEdit.setSelection(binding.codeEdit.text?.length ?: 0)
    }

    /** Лупа у поля кода: раскрыть (или свернуть) панель со всеми складами позиции из поля. */
    private fun toggleStockPanel() {
        if (stockPanelItem != null) {
            hideStockPanel()
            return
        }
        val query = binding.codeEdit.text?.toString().orEmpty().trim()
        if (query.isEmpty()) {
            Snackbar.make(binding.root, R.string.stock_panel_need_code, Snackbar.LENGTH_SHORT).show()
            return
        }
        if (!viewModel.stockDirectory.value.hasData) {
            Snackbar.make(binding.root, R.string.stock_directory_empty, Snackbar.LENGTH_LONG).show()
            return
        }
        val item = viewModel.findStockItem(query)
        if (item == null) {
            Snackbar.make(
                binding.root,
                getString(R.string.stock_panel_not_found, query),
                Snackbar.LENGTH_LONG,
            ).show()
            return
        }
        stockPanelItem = item
        renderStockPanel()
    }

    /** Панель под полем ввода: склады выбранной позиции и живое количество (исходный и целевой — с журналом). */
    private fun renderStockPanel() {
        val item = stockPanelItem
        if (item == null) {
            binding.stockPanel.visibility = View.GONE
            return
        }
        val stores = viewModel.stockStores(item)
        binding.stockPanel.visibility = View.VISIBLE
        binding.stockPanelTitle.text = stockPanelTitle(item)
        binding.stockPanelLines.text = if (stores.isEmpty()) {
            getString(R.string.stock_panel_empty)
        } else {
            stores.joinToString("\n") { stock -> stockLine(stock, item.uom) }
        }
    }

    private fun hideStockPanel() {
        stockPanelItem = null
        binding.stockPanel.visibility = View.GONE
    }

    /** Лупы универсального поиска видны, только когда переключатель в настройках включён. */
    private fun renderStockButtons() {
        val on = viewModel.stockSearchEnabled.value
        binding.stockSearchButton.visibility = if (on) View.VISIBLE else View.GONE
        binding.codeStockButton.visibility = if (on) View.VISIBLE else View.GONE
        if (!on) hideStockPanel()
    }

    private fun stockPanelTitle(item: StockItem): String {
        val parts = mutableListOf(item.name.ifBlank { item.code })
        if (item.code.isNotBlank()) parts += getString(R.string.stock_panel_code, item.code)
        if (item.article.isNotBlank()) parts += getString(R.string.stock_panel_article, item.article)
        return parts.joinToString(" · ")
    }

    private fun stockLine(stock: StoreStock, uom: String): String {
        val name = stock.name.ifBlank { getString(R.string.stock_panel_unknown_store) }
        val quantity = withUom(stock.quantity, uom)
        return when {
            stock.isSource -> getString(R.string.stock_panel_source, name, quantity)
            stock.isTarget -> getString(R.string.stock_panel_target, name, quantity)
            else -> getString(R.string.stock_panel_line, name, quantity)
        }
    }

    /** Кнопки −/+ рядом с полем количества: шаг 1, не ниже нуля. */
    private fun stepQuantity(delta: Double) {
        val current = CodeInput.parseQuantity(binding.quantityEdit.text?.toString().orEmpty(), fallback = 0.0) ?: 0.0
        val next = (current + delta).coerceAtLeast(0.0)
        binding.quantityEdit.setText(formatQuantity(next))
        binding.quantityEdit.setSelection(binding.quantityEdit.text?.length ?: 0)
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
            .setTitle(R.string.clear_button)
            .setMessage(R.string.journal_empty)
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

    private fun docButtonId(type: DocumentType) = when (type) {
        DocumentType.MOVE -> R.id.docMove
        DocumentType.SUPPLY -> R.id.docSupply
        DocumentType.LOSS -> R.id.docLoss
    }

    private fun docFromButtonId(id: Int) = when (id) {
        R.id.docSupply -> DocumentType.SUPPLY
        R.id.docLoss -> DocumentType.LOSS
        else -> DocumentType.MOVE
    }

    // ------------------------------------------------------------ отрисовка

    private fun renderJournal() {
        val entries = snapshot.entries
        // Новые сканы — сверху: кладовщику нужно видеть последнюю позицию без прокрутки.
        adapter.submit(entries.sortedByDescending { it.seq })
        binding.journalTitle.text =
            if (entries.isEmpty()) getString(R.string.journal_title_empty)
            else getString(R.string.journal_title, entries.size)
        binding.emptyHint.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE

        binding.clearButton.isEnabled = entries.isNotEmpty()
        renderFillLossButton()
    }

    /**
     * «Загр. расх.» есть только на листе списания: на оприходовании она не нужна.
     * Пока базы нет, переносить нечего, поэтому кнопка неактивна.
     */
    private fun renderFillLossButton() {
        val visible = viewModel.docType.value == DocumentType.LOSS
        binding.fillLossButton.visibility = if (visible) View.VISIBLE else View.GONE
        binding.fillLossButton.isEnabled = visible && snapshot.hasBase && !viewModel.busy.value
    }

    /**
     * Склады в шапке — две отдельные нажимаемые подписи: по нажатию открывается список позиций
     * этого склада. Пока базы нет, показывать нечего, поэтому остаётся «База не загружена».
     */
    private fun renderSubtitle() {
        val hasBase = snapshot.hasBase
        binding.sourceStoreText.text =
            if (hasBase) snapshot.sourceName else getString(R.string.main_subtitle_empty)
        binding.storeArrow.visibility = if (hasBase) View.VISIBLE else View.GONE
        binding.targetStoreText.visibility = if (hasBase) View.VISIBLE else View.GONE
        binding.storeCountText.visibility = if (hasBase) View.VISIBLE else View.GONE
        if (hasBase) {
            binding.targetStoreText.text = snapshot.targetName
            binding.storeCountText.text = getString(R.string.main_subtitle_count, snapshot.liveSourceCount())
        }
        binding.sourceStoreText.isClickable = hasBase
        binding.targetStoreText.isClickable = hasBase
    }

    /**
     * Оприходование и списание показываем, только если имена их документов загрузились:
     * кнопка без документа — это заведомый отказ сервера при отправке.
     */
    private fun renderDocButtons() {
        val allowed = viewModel.selectableTypes()
        binding.docSupply.visibility = if (DocumentType.SUPPLY in allowed) View.VISIBLE else View.GONE
        binding.docLoss.visibility = if (DocumentType.LOSS in allowed) View.VISIBLE else View.GONE
        if (viewModel.docType.value !in allowed) viewModel.setDocType(DocumentType.MOVE)
    }

    private fun renderStatus(text: String) {
        binding.statusText.text = text
        binding.statusText.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
    }

    private fun renderBusy(busy: Boolean) {
        binding.progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        binding.checkButton.isEnabled = !busy
        binding.clearButton.isEnabled = !busy && snapshot.entries.isNotEmpty()
        renderFillLossButton()
    }

    private fun renderResult(result: ResultView) {
        val visible = result.title.isNotBlank()
        binding.resultCard.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return

        binding.resultTitle.text = result.title
        binding.resultDetail.text = result.detail
        binding.resultDetail.visibility = if (result.detail.isBlank()) View.GONE else View.VISIBLE
        binding.resultExtra.text = result.extra
        binding.resultExtra.visibility = if (result.extra.isBlank()) View.GONE else View.VISIBLE

        val color = when (result.highlight) {
            Highlight.SUCCESS -> R.color.confirm_green
            Highlight.ERROR -> R.color.error_red
            Highlight.WARNING -> R.color.text_primary
            Highlight.NONE -> R.color.text_primary
        }
        binding.resultTitle.setTextColor(ContextCompat.getColor(this, color))
    }

    // ------------------------------------------------------------ журнал

    companion object {
        /**
         * Документы берутся из кэша OfflineStore: экран не зависит от переданного Intent
         * и переживает смерть процесса.
         */
        fun intent(context: android.content.Context): Intent =
            Intent(context, MainActivity::class.java)
    }

    // ------------------------------------------------------------ журнал

    /** Список позиций склада в окне выбора: название, код и остаток на этом складе. */
    private class StoreItemAdapter(
        private val onTarget: Boolean,
        private val onClick: (OfflineItem) -> Unit,
    ) : RecyclerView.Adapter<StoreItemAdapter.Holder>() {

        private var rows: List<OfflineItem> = emptyList()

        fun submit(list: List<OfflineItem>) {
            rows = list
            notifyDataSetChanged()
        }

        class Holder(val binding: ItemStoreRowBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(ItemStoreRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = rows[position]
            val b = holder.binding
            b.rowName.text = item.name
            b.rowMeta.text = item.code.ifBlank { "—" }
            b.rowQty.text = withUom(StorePicker.quantity(item, onTarget), item.uom)
            b.root.setOnClickListener { onClick(item) }
        }
    }

    /** Строка окна универсального поиска: название, код · артикул · штрихкод и суммарный остаток. */
    private class StockSearchAdapter(
        private val onClick: (StockItem) -> Unit,
    ) : RecyclerView.Adapter<StockSearchAdapter.Holder>() {

        private var rows: List<StockItem> = emptyList()

        fun submit(list: List<StockItem>) {
            rows = list
            notifyDataSetChanged()
        }

        class Holder(val binding: ItemStoreRowBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(ItemStoreRowBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = rows[position]
            val b = holder.binding
            b.rowName.text = item.name
            b.rowMeta.text = listOfNotNull(
                item.code.takeIf { it.isNotBlank() },
                item.article.takeIf { it.isNotBlank() },
                item.allBarcodes.firstOrNull(),
            ).joinToString(" · ").ifBlank { "—" }
            val total = item.stores.values.sum()
            b.rowQty.text = if (item.stores.isEmpty()) "" else withUom(total, item.uom)
            b.root.setOnClickListener { onClick(item) }
        }
    }

    private class JournalAdapter(
        private val context: android.content.Context,
        private val onMinus: (Long) -> Unit,
        private val onPlus: (Long) -> Unit,
        private val onDelete: (Long) -> Unit,
        private val onLongClick: (JournalEntry) -> Unit,
    ) : RecyclerView.Adapter<JournalAdapter.Holder>() {

        private var entries: List<JournalEntry> = emptyList()

        fun submit(list: List<JournalEntry>) {
            entries = list
            notifyDataSetChanged()
        }

        class Holder(val binding: ItemJournalBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(ItemJournalBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount(): Int = entries.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val entry = entries[position]
            val b = holder.binding

            b.letter.text = context.getString(letterOf(entry.docType))
            b.itemName.text = entry.name
            b.itemMeta.text = context.getString(
                R.string.item_meta,
                entry.code,
                stateText(entry),
            )
            b.itemQty.text = withUom(entry.quantity, entry.uom)

            val color = when (entry.state) {
                LineState.ERROR -> R.color.error_red
                LineState.SENT -> R.color.confirm_green
                else -> R.color.text_secondary
            }
            b.itemMeta.setTextColor(ContextCompat.getColor(context, color))

            b.minusButton.setOnClickListener { onMinus(entry.seq) }
            b.plusButton.setOnClickListener { onPlus(entry.seq) }
            b.deleteButton.setOnClickListener { onDelete(entry.seq) }
            // Длинное нажатие на строку: код в поле ввода для повторного ввода.
            b.root.setOnLongClickListener {
                it.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                onLongClick(entry)
                true
            }
        }

        /** Ошибку сервера показываем в строке: иначе причина отказа теряется при перезапуске. */
        private fun stateText(entry: JournalEntry): String = when (entry.state) {
            LineState.QUEUED -> context.getString(R.string.state_queued)
            LineState.SENT -> context.getString(R.string.state_sent)
            LineState.ERROR -> context.getString(
                R.string.state_error,
                entry.error.ifBlank { "?" },
            )
            LineState.CONFIRMED -> context.getString(R.string.state_sent)
        }

        private fun letterOf(type: DocumentType) = when (type) {
            DocumentType.MOVE -> R.string.doc_move_short
            DocumentType.SUPPLY -> R.string.doc_supply_short
            DocumentType.LOSS -> R.string.doc_loss_short
        }
    }
}
