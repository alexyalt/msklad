package ru.msklad.scanner.voice

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import java.io.ByteArrayOutputStream

/**
 * Запись под диктовку: 16 кГц, моно, PCM16. Одна фраза — максимум [MAX_SECONDS] секунд,
 * по достижении лимита запись останавливается сама и зовёт [onAutoStop] из фонового потока.
 *
 * [stop] возвращает 16 кГц моно float в [-1, 1] с паузами тишины по краям: проверено на модели
 * tinyasr, что запись, начинающаяся сразу с речи без ведущей паузы, может распознаться пустой,
 * а хвостовая пауза помогает движку закрыть последнюю фразу.
 */
class VoiceRecorder {

    private var record: AudioRecord? = null
    private var thread: Thread? = null
    private val pcm = ByteArrayOutputStream()

    @Volatile
    private var running = false

    @Volatile
    private var samples = 0

    /** Запись остановилась сама по лимиту; вызывается из фонового потока записи. */
    var onAutoStop: (() -> Unit)? = null

    val isRecording: Boolean get() = running

    /** Начать запись. false — микрофон недоступен или запись не запустилась. */
    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running) return true
        val minBuffer = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_IN_MONO, ENCODING)
        if (minBuffer <= 0) return false
        val bufferSize = maxOf(minBuffer * 2, SAMPLE_RATE * 2 / 5)
        val recorder = try {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                SAMPLE_RATE,
                CHANNEL_IN_MONO,
                ENCODING,
                bufferSize,
            )
        } catch (e: Exception) {
            return false
        }
        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            return false
        }
        synchronized(pcm) { pcm.reset() }
        samples = 0
        record = recorder
        running = true
        val started = try {
            recorder.startRecording()
            true
        } catch (e: Exception) {
            false
        }
        if (!started || recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            running = false
            record = null
            runCatching { recorder.release() }
            return false
        }
        thread = Thread({ readLoop(recorder) }, "voice-recorder").apply { start() }
        return true
    }

    /**
     * Остановить запись и вернуть сэмплы. Пустой массив — запись слишком короткая
     * (меньше [MIN_SECONDS]) или не начиналась.
     */
    fun stop(): FloatArray {
        running = false
        val recorder = record
        record = null
        val worker = thread
        thread = null
        runCatching { recorder?.stop() }
        runCatching { worker?.join(JOIN_TIMEOUT_MS) }
        runCatching { recorder?.release() }
        val raw = synchronized(pcm) { pcm.toByteArray() }
        if (raw.size < MIN_SAMPLES * 2) return FloatArray(0)
        val count = raw.size / 2
        val result = FloatArray(count + PAD_SAMPLES * 2)
        var i = 0
        while (i < count) {
            val low = raw[i * 2].toInt() and 0xFF
            val high = raw[i * 2 + 1].toInt()
            result[PAD_SAMPLES + i] = ((high shl 8) or low).toShort().toFloat() / 32768f
            i++
        }
        return result
    }

    /** Оборвать запись без результата (палец ушёл с кнопки, экран закрывается). */
    fun cancel() {
        stop()
        synchronized(pcm) { pcm.reset() }
        samples = 0
    }

    private fun readLoop(recorder: AudioRecord) {
        val chunk = ShortArray(SAMPLE_RATE / 50) // 20 мс
        val bytes = ByteArray(chunk.size * 2)
        while (running) {
            val read = try {
                recorder.read(chunk, 0, chunk.size)
            } catch (e: Exception) {
                -1
            }
            if (read < 0) break
            if (read == 0) continue
            var i = 0
            while (i < read) {
                val value = chunk[i].toInt()
                bytes[i * 2] = (value and 0xFF).toByte()
                bytes[i * 2 + 1] = ((value shr 8) and 0xFF).toByte()
                i++
            }
            synchronized(pcm) { pcm.write(bytes, 0, read * 2) }
            samples += read
            if (samples >= MAX_SAMPLES) {
                running = false
                onAutoStop?.invoke()
                break
            }
        }
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val MAX_SECONDS = 60
        const val MIN_SECONDS = 0.5

        private const val CHANNEL_IN_MONO = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val MAX_SAMPLES = SAMPLE_RATE * MAX_SECONDS
        private const val MIN_SAMPLES = (SAMPLE_RATE * MIN_SECONDS).toInt()
        private const val PAD_SAMPLES = SAMPLE_RATE * 300 / 1000
        private const val JOIN_TIMEOUT_MS = 2000L
    }
}
