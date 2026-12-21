package com.starrim.andriodhajimi.feature.rumi

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

interface RumiOwner {
    val rumiRepository: RumiRepository
}

/**
 * Low-power WorkManager worker that flushes the Room SyncOutbox and pulls latest
 * today GTD tasks & daily review from Notion. Zero persistent polling.
 */
class RumiSyncWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val repo = resolveRumiRepository(applicationContext)
        val outcome = repo.syncNow(pullRemote = true)
        return if (outcome.shouldRetryLater) Result.retry() else Result.success()
    }
}

object RumiSyncScheduler {
    private const val ONE_TIME_NAME = "hajimi_rumi_sync_immediate"
    private const val PERIODIC_NAME = "hajimi_rumi_sync_periodic"

    fun enqueueImmediate(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val req = OneTimeWorkRequestBuilder<RumiSyncWorker>()
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
            .build()
        runCatching {
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(ONE_TIME_NAME, ExistingWorkPolicy.APPEND_OR_REPLACE, req)
        }
    }

    fun syncPeriodicSchedule(context: Context, enabled: Boolean, intervalMinutes: Int) {
        val wm = runCatching { WorkManager.getInstance(context.applicationContext) }.getOrNull() ?: return
        if (!enabled) {
            wm.cancelUniqueWork(PERIODIC_NAME)
            return
        }
        val clampedMin = intervalMinutes.coerceIn(30, 60).toLong()
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val req = PeriodicWorkRequestBuilder<RumiSyncWorker>(clampedMin, TimeUnit.MINUTES)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES)
            .build()
        wm.enqueueUniquePeriodicWork(PERIODIC_NAME, ExistingPeriodicWorkPolicy.UPDATE, req)
    }
}

internal fun resolveRumiRepository(context: Context): RumiRepository {
    val app = context.applicationContext
    return if (app is RumiOwner) {
        app.rumiRepository
    } else {
        RumiRepository.getFallbackInstance(app)
    }
}
