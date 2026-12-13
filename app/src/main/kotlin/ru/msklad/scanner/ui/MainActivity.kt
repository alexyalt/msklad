package ru.msklad.scanner.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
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
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.JournalEntry
import ru.msklad.scanner.data.LineState
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.withUom
import ru.msklad.scanner.databinding.ActivityMainBinding
import ru.msklad.scanner.databinding.ItemJournalBinding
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

    private val viewModel: MainViewModel by viewModels()
    private val barcodeScanner = BarcodeScanning.getClient()

    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraActive = false
    private var snapshot: OfflineSnapshot = OfflineSnapshot()
    private var docs: Map<DocumentType, ru.msklad.scanner.data.DocInfo> = emptyMap()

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
        )

        binding.journalList.layoutManager = LinearLayoutManager(this)
        binding.journalList.adapter = adapter

        binding.settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        binding.scannerToggle.setOnClickListener { toggleScanner() }
        binding.submitButton.setOnClickListener { submitManual() }
        binding.loadBaseButton.setOnClickListener { viewModel.loadBase() }
        binding.sendButton.setOnClickListener { viewModel.sync() }
        binding.checkButton.setOnClickListener { viewModel.checkDelivery() }
        binding.clearButton.setOnClickListener { confirmClear() }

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
                    }
                }
                launch {
                    viewModel.docs.collect {
                        docs = it
                        renderSubtitle()
                    }
                }
                launch {
                    viewModel.snapshot.collect {
                        snapshot = it
                        renderJournal()
                        renderSubtitle()
                    }
                }
            }
        }

        updateCamera()
    }

    override fun onResume() {
        super.onResume()
        // Настройки могли измениться на другом экране: креды, документы, размер пачки.
        viewModel.reload()
        renderSubtitle()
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
        binding.scannerToggle.setText(if (scannerOn) R.string.scanner_off else R.string.scanner_on)
        binding.cameraHint.visibility = if (scannerOn) View.GONE else View.VISIBLE
        binding.previewView.visibility = if (scannerOn) View.VISIBLE else View.INVISIBLE

        if (!scannerOn) {
            cameraProvider?.unbindAll()
            cameraActive = false
            return
        }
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
        adapter.submit(entries)
        binding.journalTitle.text =
            if (entries.isEmpty()) getString(R.string.journal_title_empty)
            else getString(R.string.journal_title, entries.size)
        binding.emptyHint.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE

        val open = snapshot.openEntries.size
        binding.sendButton.text =
            if (open == 0) getString(R.string.send_button_empty)
            else getString(R.string.send_button, open)
        binding.sendButton.isEnabled = open > 0
        binding.clearButton.isEnabled = entries.isNotEmpty()
    }

    private fun renderSubtitle() {
        binding.subtitleText.text = if (snapshot.hasBase) {
            getString(
                R.string.main_subtitle,
                snapshot.sourceName,
                snapshot.targetName,
                snapshot.items.size,
            )
        } else {
            getString(R.string.main_subtitle_empty)
        }
        binding.loadBaseButton.isEnabled = true
    }

    private fun renderStatus(text: String) {
        binding.statusText.text = text
        binding.statusText.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
    }

    private fun renderBusy(busy: Boolean) {
        binding.progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        binding.checkButton.isEnabled = !busy
        binding.clearButton.isEnabled = !busy && snapshot.entries.isNotEmpty()
        binding.loadBaseButton.isEnabled = !busy
        binding.sendButton.isEnabled = !busy && snapshot.openEntries.isNotEmpty()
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

    private class JournalAdapter(
        private val context: android.content.Context,
        private val onMinus: (Long) -> Unit,
        private val onPlus: (Long) -> Unit,
        private val onDelete: (Long) -> Unit,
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
