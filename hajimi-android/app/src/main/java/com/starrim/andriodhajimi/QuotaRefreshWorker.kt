package com.starrim.andriodhajimi

import android.content.Context
import androidx.glance.appwidget.updateAll
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.starrim.andriodhajimi.feature.quota.QuotaManager
import com.starrim.andriodhajimi.feature.quota.QuotaRepository
import java.util.concurrent.TimeUnit

class QuotaRefreshWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val manager = (applicationContext as? HajimiApplication)?.quotaManager
            ?: QuotaManager(QuotaRepository(applicationContext))

        runCatching { manager.refreshAll(force = true) }.getOrNull()
            ?: return Result.retry()

        runCatching { QuotaGlanceWidget().updateAll(applicationContext) }

        // HajimiApplication observes the same accounts and applies the user's notification rules.
        return Result.success()
    }
}

object QuotaRefreshScheduler {
    private const val UNIQUE_WORK_NAME = "hajimi_quota_periodic_refresh"

    fun sync(context: Context, enabled: Boolean, intervalHours: Int) {
        val wm = WorkManager.getInstance(context.applicationContext)
        if (!enabled) {
            wm.cancelUniqueWork(UNIQUE_WORK_NAME)
            return
        }
        val hours = intervalHours.coerceIn(1, 24).toLong()
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .setRequiresBatteryNotLow(true)
            .build()

        val request = PeriodicWorkRequestBuilder<QuotaRefreshWorker>(hours, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()

        wm.enqueueUniquePeriodicWork(
            UNIQUE_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            request,
        )
    }
}
