package ru.msklad.scanner.ui

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.msklad.scanner.R
import ru.msklad.scanner.data.voiceNotesStore
import ru.msklad.scanner.databinding.ActivityMainBinding
import ru.msklad.scanner.voice.TinyAsrNative
import ru.msklad.scanner.voice.VoiceEngine
import ru.msklad.scanner.voice.VoiceModelManager
import ru.msklad.scanner.voice.VoiceModelState
import ru.msklad.scanner.voice.VoiceModelStatus
import ru.msklad.scanner.voice.VoiceModels
import ru.msklad.scanner.voice.VoiceRecorder
import java.util.Locale

/**
 * Голосовые заметки главного экрана: нажал и держишь кнопку микрофона — идёт запись
 * (окно поверх журнала), отпустил — распознавание, затем окно проверки текста с кнопками
 * «Сохранить в заметки» и «закрыть». Сохранение дописывает строку в локальную записную книжку
 * ([voiceNotesStore]).
 *
 * Окно записи не перехватывает касания (FLAG_NOT_TOUCHABLE): ACTION_UP обязан прийти на кнопку.
 * Разрешение и запись — здесь, разметка и ввод — [MainActivity]; по образцу [CameraController].
 */
class VoiceController(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val requestMicPermission: () -> Unit,
    private val pickModelFiles: () -> Unit,
) {

    private val models = VoiceModelManager.get(activity)
    private val engine = VoiceEngine.get(models.store)
    private val notes = voiceNotesStore(activity)
    private val recorder = VoiceRecorder()

    private var stage = Stage.IDLE
    private var recordDialog: AlertDialog? = null
    private var recordView: View? = null
    private var resultDialog: AlertDialog? = null
    private var downloadDialog: AlertDialog? = null
    private var timerJob: Job? = null
    private var startedAt = 0L
    private var lastModelStatus: VoiceModelStatus? = null

    private enum class Stage { IDLE, RECORDING, RECOGNIZING }

    /** Подписка на состояние модели: прогресс загрузки, начатой с главного экрана. */
    fun attach() {
        activity.lifecycleScope.launch {
            activity.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { models.status.collect { onModelStatus(it) } }
            }
        }
    }

    /** Кнопка микрофона нажата (ACTION_DOWN). */
    fun onPressStart() {
        if (stage != Stage.IDLE) return
        if (!TinyAsrNative.isAvailable) {
            snack(R.string.voice_unavailable)
            return
        }
        if (!hasMicPermission()) {
            requestMicPermission()
            return
        }
        if (!models.store.isReady()) {
            showModelMissingDialog()
            return
        }
        startRecording()
    }

    /** Кнопка отпущена (ACTION_UP): остановить запись и распознать. */
    fun onPressEnd() {
        if (stage == Stage.RECORDING) finishRecording()
    }

    /** Касание прервано (ACTION_CANCEL): запись отбрасывается. */
    fun onPressCancel() {
        if (stage != Stage.RECORDING) return
        stage = Stage.IDLE
        stopTimer()
        dismissRecordDialog()
        activity.lifecycleScope.launch {
            withContext(Dispatchers.Default) { recorder.cancel() }
        }
    }

    /** Ответ на запрос RECORD_AUDIO. */
    fun onPermissionResult(granted: Boolean) {
        snack(if (granted) R.string.voice_mic_granted else R.string.voice_mic_denied)
    }

    /** Пользователь выбрал файлы модели через системный выбор документов. */
    fun onModelFilesPicked(uris: List<Uri>) {
        if (uris.isNotEmpty()) models.importFiles(uris, activity.contentResolver)
    }

    /** Уход с экрана: окна закрываются, запись обрывается. */
    fun release() {
        stage = Stage.IDLE
        stopTimer()
        dismissRecordDialog()
        resultDialog?.dismiss()
        resultDialog = null
        downloadDialog?.dismiss()
        downloadDialog = null
        recorder.cancel()
    }

    // ------------------------------------------------------------ запись и распознавание

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun startRecording() {
        recorder.onAutoStop = {
            activity.runOnUiThread { if (stage == Stage.RECORDING) finishRecording() }
        }
        if (!recorder.start()) {
            snack(R.string.voice_record_failed)
            return
        }
        stage = Stage.RECORDING
        startedAt = SystemClock.elapsedRealtime()
        showRecordDialog()
        startTimer()
    }

    private fun finishRecording() {
        if (stage != Stage.RECORDING) return
        stage = Stage.RECOGNIZING
        stopTimer()
        showRecognizing()
        activity.lifecycleScope.launch {
            val samples = withContext(Dispatchers.Default) { recorder.stop() }
            if (samples.isEmpty()) {
                dismissRecordDialog()
                stage = Stage.IDLE
                snack(R.string.voice_record_too_short)
                return@launch
            }
            val result = engine.transcribe(samples)
            dismissRecordDialog()
            stage = Stage.IDLE
            val text = result.getOrNull()
            if (result.isFailure || text.isNullOrBlank()) {
                snack(R.string.voice_recognize_failed)
            } else {
                showResultDialog(text)
            }
        }
    }

    // ------------------------------------------------------------ окно записи

    private fun showRecordDialog() {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_voice_record, null)
        recordView = view
        val dialog = MaterialAlertDialogBuilder(activity)
            .setView(view)
            .setCancelable(false)
            .create()
        recordDialog = dialog
        dialog.show()
        // Окно не должно перехватывать касание: ACTION_UP обязан прийти на кнопку микрофона.
        dialog.window?.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        )
        dialog.window?.setDimAmount(0.25f)
    }

    private fun showRecognizing() {
        val view = recordView ?: return
        view.findViewById<TextView>(R.id.voiceRecordTitle)?.text = activity.getString(R.string.voice_recognizing)
        view.findViewById<TextView>(R.id.voiceRecordTime)?.visibility = View.GONE
        view.findViewById<TextView>(R.id.voiceRecordHint)?.visibility = View.GONE
    }

    private fun dismissRecordDialog() {
        recordDialog?.dismiss()
        recordDialog = null
        recordView = null
    }

    private fun startTimer() {
        timerJob?.cancel()
        timerJob = activity.lifecycleScope.launch {
            while (true) {
                val elapsed = SystemClock.elapsedRealtime() - startedAt
                recordView?.findViewById<TextView>(R.id.voiceRecordTime)?.text = formatElapsed(elapsed)
                delay(100)
            }
        }
    }

    private fun stopTimer() {
        timerJob?.cancel()
        timerJob = null
    }

    private fun formatElapsed(elapsedMs: Long): String {
        val total = (elapsedMs / 1000).coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", total / 60, total % 60)
    }

    // ------------------------------------------------------------ окно проверки текста

    private fun showResultDialog(text: String) {
        val view = LayoutInflater.from(activity).inflate(R.layout.dialog_voice_result, null)
        val edit = view.findViewById<EditText>(R.id.voiceResultEdit)
        val clear = view.findViewById<ImageButton>(R.id.voiceResultClear)
        val close = view.findViewById<ImageButton>(R.id.voiceResultClose)
        val save = view.findViewById<MaterialButton>(R.id.voiceResultSave)

        edit.setText(text)
        edit.setSelection(edit.text?.length ?: 0)
        clear.visibility = View.VISIBLE
        save.isEnabled = text.isNotBlank()

        val dialog = MaterialAlertDialogBuilder(activity).setView(view).create()
        resultDialog = dialog
        dialog.setOnDismissListener { if (resultDialog === dialog) resultDialog = null }

        close.setOnClickListener { dialog.dismiss() }
        clear.setOnClickListener { edit.setText("") }
        edit.doAfterTextChanged { editable ->
            val empty = editable.isNullOrBlank()
            save.isEnabled = !empty
            clear.visibility = if (editable.isNullOrEmpty()) View.GONE else View.VISIBLE
        }
        save.setOnClickListener {
            val value = edit.text?.toString().orEmpty()
            if (notes.append(System.currentTimeMillis(), value)) {
                dialog.dismiss()
                snack(R.string.voice_note_saved)
            } else {
                snack(R.string.voice_note_save_failed)
            }
        }
        dialog.show()
        edit.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
    }

    // ------------------------------------------------------------ модель: диалог и загрузка

    private fun showModelMissingDialog() {
        MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.voice_model_missing_title)
            .setMessage(activity.getString(R.string.voice_model_missing_message, VoiceModels.totalMegabytes()))
            .setPositiveButton(R.string.voice_model_download) { _, _ -> startDownloadFromMain() }
            .setNeutralButton(R.string.voice_model_pick) { _, _ -> pickModelFiles() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun startDownloadFromMain() {
        showDownloadDialog(
            VoiceModelStatus(state = VoiceModelState.DOWNLOADING, progressBytes = 0L, totalBytes = VoiceModels.TOTAL_BYTES),
        )
        models.download()
    }

    private fun showDownloadDialog(status: VoiceModelStatus) {
        downloadDialog?.dismiss()
        downloadDialog = MaterialAlertDialogBuilder(activity)
            .setTitle(R.string.voice_model_title_download)
            .setMessage(downloadMessage(status))
            .setCancelable(false)
            .setNegativeButton(R.string.voice_model_hide, null)
            .create()
        downloadDialog?.show()
    }

    private fun downloadMessage(status: VoiceModelStatus): String {
        if (status.importing) return activity.getString(R.string.voice_model_importing)
        return activity.getString(
            R.string.voice_model_downloading,
            VoiceModels.megabytes(status.progressBytes),
            VoiceModels.megabytes(status.totalBytes),
        )
    }

    private fun onModelStatus(status: VoiceModelStatus) {
        val previous = lastModelStatus
        lastModelStatus = status
        if (downloadDialog != null) {
            when (status.state) {
                VoiceModelState.DOWNLOADING -> downloadDialog?.setMessage(downloadMessage(status))
                VoiceModelState.READY, VoiceModelState.ERROR -> {
                    downloadDialog?.dismiss()
                    downloadDialog = null
                }
                VoiceModelState.MISSING -> Unit
            }
        }
        val wasLoading = previous?.state == VoiceModelState.DOWNLOADING
        val wasImporting = previous?.importing == true
        when {
            !wasLoading -> Unit
            status.state == VoiceModelState.READY -> {
                snack(if (wasImporting) R.string.voice_model_import_done else R.string.voice_model_download_done)
            }
            status.state == VoiceModelState.ERROR -> {
                snack(status.error ?: activity.getString(R.string.voice_recognize_failed))
                // Ошибка показана один раз; состояние с диска перечитается при следующем действии.
                models.refresh()
            }
        }
    }

    private fun snack(res: Int) {
        Snackbar.make(binding.root, res, Snackbar.LENGTH_LONG).show()
    }

    private fun snack(text: CharSequence) {
        Snackbar.make(binding.root, text, Snackbar.LENGTH_LONG).show()
    }
}
