package ru.msklad.scanner.data

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import java.util.concurrent.TimeUnit

/**
 * «Догоняющий» тик гибрида (1.8.0).
 *
 * Основной механизм — foreground-служба: цикл раз в 20 секунд, а `WorkManager` не умеет чаще, чем раз
 * в 15 минут (`minSdk` 24 + ограничения планировщика). Поэтому здесь только страховка: если система
 * убила службу, раз в 15 минут проверяем сохранённый режим и поднимаем цикл обратно.
 *
 * Работа ставится при включении гибрида и снимается при выходе из него.
 */
object HybridCatchUp {

    private const val WORK_NAME = "hybrid-catch-up"
    private const val PERIOD_MINUTES = 15L

    fun schedule(context: Context) {
        val request = PeriodicWorkRequestBuilder<HybridCatchUpWorker>(
            PERIOD_MINUTES,
            TimeUnit.MINUTES,
        ).setConstraints(
            Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
        ).build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request,
        )
    }

    fun cancel(context: Context) {
        WorkManager.getInstance(context.applicationContext).cancelUniqueWork(WORK_NAME)
    }
}
