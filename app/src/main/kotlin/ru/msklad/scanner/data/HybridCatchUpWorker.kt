package ru.msklad.scanner.data

import android.content.Context
import androidx.work.Worker
import androidx.work.WorkerParameters
import ru.msklad.scanner.ui.HybridService

/**
 * Догоняющий тик гибрида (1.8.0): см. [HybridCatchUp]. Поднимает режим и цикл, если системе удалось
 * убить foreground-службу. Ничего не выгружает сам — вся работа в [HybridRuntime], поэтому тик
 * безопасен и идемпотентен.
 */
class HybridCatchUpWorker(
    context: Context,
    params: WorkerParameters,
) : Worker(context, params) {

    override fun doWork(): Result {
        val context = applicationContext
        if (SettingsStore(context).load().mode != Mode.HYBRID) return Result.success()
        HybridRuntime.init(context)
        HybridRuntime.restore(context)
        HybridService.start(context)
        return Result.success()
    }
}
