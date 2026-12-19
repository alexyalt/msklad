package ru.msklad.scanner.ui

import android.Manifest
import android.content.pm.PackageManager
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import com.google.android.material.snackbar.Snackbar
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import ru.msklad.scanner.R
import ru.msklad.scanner.databinding.ActivityMainBinding
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Камера главного экрана: превью, анализ штрихкодов и кнопка сканера. Запрос разрешения и фокус
 * в поле ручного ввода остаются за экраном — сюда они переданы лямбдами. Вынесено из
 * MainActivity (1.13.0); порядок действий, тексты и звук прежние.
 */
class CameraController(
    private val activity: AppCompatActivity,
    private val binding: ActivityMainBinding,
    private val viewModel: MainViewModel,
    private val requestCameraPermission: () -> Unit,
    private val focusManualInput: () -> Unit,
) {

    private val barcodeScanner = BarcodeScanning.getClient()
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private var cameraProvider: ProcessCameraProvider? = null
    private var cameraActive = false
    private var scannerWasOn = false

    private fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    /** Кнопка сканера: выкл. → включить (с запросом разрешения), вкл. → выключить. */
    fun toggle() {
        if (viewModel.scannerOn.value) {
            viewModel.setScannerOn(false)
        } else if (hasPermission()) {
            viewModel.setScannerOn(true)
        } else {
            requestCameraPermission()
        }
    }

    /** Ответ на запрос разрешения: при согласии включить, при отказе — сообщение, как и раньше. */
    fun onPermissionResult(granted: Boolean) {
        if (granted) {
            viewModel.setScannerOn(true)
        } else {
            viewModel.setScannerOn(false)
            Snackbar.make(binding.root, R.string.camera_denied, Snackbar.LENGTH_LONG).show()
        }
        update()
    }

    fun update() {
        val scannerOn = viewModel.scannerOn.value
        // Кнопка в строке П·О·С показывает действие: выкл. → камера («включить»), вкл. → перечёркнутая камера.
        binding.scannerToggle.setImageResource(if (scannerOn) R.drawable.ic_camera_off else R.drawable.ic_camera)
        binding.scannerToggle.contentDescription =
            activity.getString(if (scannerOn) R.string.scanner_turn_off else R.string.scanner_turn_on)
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
        if (!hasPermission()) {
            requestCameraPermission()
            return
        }
        if (!cameraActive) {
            cameraActive = true
            startCamera()
        }
    }

    /** Снимаем камеру с привязки и закрываем сканер при уходе с экрана (как в onDestroy экрана). */
    fun release() {
        cameraProvider?.unbindAll()
        barcodeScanner.close()
        analysisExecutor.shutdown()
    }

    @androidx.annotation.OptIn(ExperimentalGetImage::class)
    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(activity)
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
                    activity,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    analysis,
                )
            } catch (e: Exception) {
                cameraActive = false
                Snackbar.make(binding.root, R.string.camera_failed, Snackbar.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(activity))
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
}
