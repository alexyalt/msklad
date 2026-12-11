package ru.msklad.scanner.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import ru.msklad.scanner.R
import ru.msklad.scanner.data.HybridRuntime
import ru.msklad.scanner.data.HybridState
import ru.msklad.scanner.data.Mode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Foreground-служба гибридного режима (1.8.0).
 *
 * Держит процесс живым, пока идёт фоновая выгрузка и сверка остатков: без неё система убивает процесс
 * через несколько минут после ухода с экрана, и очередь перестаёт уезжать. Тип `dataSync` (API 34)
 * соответствует тому, что служба делает — синхронизация данных без долгих пользовательских сессий.
 *
 * Сама служба ничего не выгружает: вся работа в [HybridRuntime], а здесь — постоянное уведомление
 * со сводкой и подписка на состояние. Поэтому убийство службы не теряет данные, а её перезапуск
 * (`START_STICKY`) просто возвращает уведомление.
 */
class HybridService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

    override fun onCreate() {
        super.onCreate()
        HybridRuntime.init(this)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Режим мог смениться, пока служба не работала: тогда просто уходим.
        if (HybridRuntime.savedMode(this) != Mode.HYBRID) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForeground(NOTIFICATION_ID, notification(HybridRuntime.state.value))
        HybridRuntime.restore(this)
        observe()
        return START_STICKY
    }

    private fun observe() {
        scope.launch {
            HybridRuntime.state.collectLatest { state ->
                val manager = getSystemService(NotificationManager::class.java)
                manager?.notify(NOTIFICATION_ID, notification(state))
            }
        }
    }

    private fun notification(state: HybridState): Notification {
        val time = if (state.at > 0) timeFormat.format(Date(state.at)) else getString(R.string.hybrid_status_never)
        val title = if (state.pending > 0) {
            getString(R.string.hybrid_notify_title, state.pending, time)
        } else {
            getString(R.string.hybrid_notify_title_empty, time)
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, SettingsActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_sync)
            .setContentTitle(title)
            .setContentText(getString(R.string.hybrid_mode_note))
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .build()
    }

    private fun createChannel() {
        // Каналы появились в API 26: на 24–25 уведомление показывается без канала.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.hybrid_notify_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.hybrid_mode_note)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL_ID = "hybrid"
        private const val NOTIFICATION_ID = 1800

        /**
         * Запуск службы. На API 26+ это обязательно `startForegroundService`, иначе система
         * не даёт службе работать в фоне.
         */
        fun start(context: Context) {
            val intent = Intent(context, HybridService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: IllegalStateException) {
                // Фоновый запуск запрещён системой — цикл всё равно работает, пока жив процесс.
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, HybridService::class.java))
        }
    }
}
