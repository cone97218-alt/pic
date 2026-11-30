package com.stvault.app.core

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * Background periodic cloud backup worker powered by WorkManager.
 * Performs incremental SHA-1 diff against GitHub private repo; skips upload when unchanged.
 */
class CloudBackupWorker(
    appContext: Context,
    params: WorkerParameters
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val mgr = CloudBackupManager.getInstance(applicationContext)
        val cfg = mgr.getConfig()
        if (!cfg.isConfigured || cfg.autoIntervalHours <= 0) {
            return Result.success()
        }
        val res = mgr.backupNow(trigger = "定时存档")
        return if (res.success) Result.success() else Result.retry()
    }

    companion object {
        private const val UNIQUE_WORK_NAME = "st_vault_github_cloud_backup"

        fun applySchedule(context: Context) {
            val appCtx = context.applicationContext
            val cfg = CloudBackupManager.getInstance(appCtx).getConfig()
            val wm = WorkManager.getInstance(appCtx)

            if (!cfg.isConfigured || cfg.autoIntervalHours <= 0) {
                wm.cancelUniqueWork(UNIQUE_WORK_NAME)
                return
            }

            val hours = cfg.autoIntervalHours.coerceAtLeast(1).toLong()
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(
                    if (cfg.wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED
                )
                .setRequiresBatteryNotLow(true)
                .build()

            val req = PeriodicWorkRequestBuilder<CloudBackupWorker>(hours, TimeUnit.HOURS)
                .setInitialDelay(hours, TimeUnit.HOURS)
                .setConstraints(constraints)
                .build()

            wm.enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                req
            )
        }
    }
}
