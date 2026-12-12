package com.sentra.helper

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * WorkManager twin of [EnforcementJob].
 *
 * Why it exists: Vivo's cleaner force-stops *the helper* too, and a force-stop clears
 * JobScheduler's job for this package until an explicit trigger brings us back. WorkManager
 * schedule is owned by system_server, so it survives our being killed and re-delivers the
 * heartbeat — Pinardin's own ChildLiveWorkManager plays exactly this role (this is its port).
 */
class EnforcementWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result = try {
        Remediation.run(applicationContext, "workmanager")
        Result.success()
    } catch (t: Throwable) {
        Log.w(TAG, "worker pass failed", t)
        Result.retry()
    }

    companion object {
        private const val TAG = "SentraWorker"
        private const val UNIQUE_PERIODIC = "sentra_heartbeat"
        private const val UNIQUE_ONESHOT = "sentra_bootstrap"
        private const val PERIOD_MIN = 15L

        /** Keep/replace semantics handled here so every caller is idempotent. */
        fun schedule(context: Context) {
            try {
                val wm = WorkManager.getInstance(context)
                val constraints = Constraints.Builder()
                    .setRequiresBatteryNotLow(false)
                    .build()
                val periodic = PeriodicWorkRequestBuilder<EnforcementWorker>(PERIOD_MIN, TimeUnit.MINUTES)
                    .setConstraints(constraints)
                    .build()
                wm.enqueueUniquePeriodicWork(UNIQUE_PERIODIC, ExistingPeriodicWorkPolicy.KEEP, periodic)
            } catch (t: Throwable) {
                Log.w(TAG, "schedule period failed", t)
            }
        }

        /** One immediate pass after boot / first launch, as expedited as the quota allows. */
        fun kickOnce(context: Context) {
            try {
                val request = OneTimeWorkRequestBuilder<EnforcementWorker>()
                    .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                    .build()
                WorkManager.getInstance(context).enqueueUniqueWork(
                    UNIQUE_ONESHOT, androidx.work.ExistingWorkPolicy.APPEND_OR_REPLACE, request
                )
            } catch (t: Throwable) {
                Log.w(TAG, "kickOnce failed", t)
                schedule(context)
            }
        }
    }
}