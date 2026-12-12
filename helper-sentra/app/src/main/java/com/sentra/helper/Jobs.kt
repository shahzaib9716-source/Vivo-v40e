package com.sentra.helper

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log

/**
 * Back-stop heartbeat: every 15 minutes, whatever happened (Vivo cleaner force-stopping US, our
 * own process dying, the settings being rewritten while we slept), Pinardin is checked and
 * repaired. `setPersisted(true)` keeps it across reboot, [EnforcementWorker] is the WorkManager
 * twin that survives a JobScheduler wipe caused by a force-stop of the helper itself.
 */
class EnforcementJob : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        val source = "job:$JOB_ID"
        Thread {
            try {
                Remediation.run(this, source)
            } catch (t: Throwable) {
                Log.w(TAG, "heartbeat failed", t)
            } finally {
                jobFinished(params, false)
            }
        }.start()
        return true // async work below, job slot released by jobFinished()
    }

    override fun onStopJob(params: JobParameters?): Boolean = true

    companion object {
        private const val TAG = "SentraJob"
        const val JOB_ID = 41
        private const val PERIOD_MS = 15 * 60 * 1000L

        fun schedule(context: Context) {
            try {
                val js = context.getSystemService(JobScheduler::class.java) ?: return
                val info = JobInfo.Builder(JOB_ID, ComponentName(context, EnforcementJob::class.java))
                    .setPersisted(true)
                    .setPeriodic(PERIOD_MS)
                    .setRequiresDeviceIdle(false)
                    .build()
                if (js.schedule(info) != JobScheduler.RESULT_SUCCESS) {
                    Log.w(TAG, "schedule($JOB_ID) rejected by JobScheduler")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "schedule($JOB_ID) failed", t)
            }
        }

        fun cancel(context: Context) {
            try {
                context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
            } catch (t: Throwable) {
                Log.w(TAG, "cancel failed", t)
            }
        }
    }
}

/**
 * Snooze-resistant re-check: an *expedited* (as-soon-as-possible) JobScheduler job scheduled from
 * the screen-unlock receiver. The periodic job may have been deferred by Vivo's job quota, an
 * expedited one jumps the queue while the unlock receiver is still holding a goAsync() slot.
 */
class ExpeditedCheckJob : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        Thread {
            try {
                Remediation.run(this, "expedited-recheck")
            } catch (t: Throwable) {
                Log.w(TAG, "expedited check failed", t)
            } finally {
                jobFinished(params, false)
            }
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true

    companion object {
        private const val TAG = "SentraExpedite"
        const val JOB_ID = 42

        /**
         * Returns true when the expedited job was actually queued. On API < 31 (no expedited
         * jobs) or when the OS refuses, the caller still gets its own synchronous
         * [Remediation.run] pass out of the unlock receiver, so coverage is never reduced.
         */
        fun schedule(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
            return try {
                val js = context.getSystemService(JobScheduler::class.java) ?: return false
                val info = JobInfo.Builder(JOB_ID, ComponentName(context, ExpeditedCheckJob::class.java))
                    .setExpedited(true)
                    .build()
                js.schedule(info) == JobScheduler.RESULT_SUCCESS
            } catch (t: Throwable) {
                Log.w(TAG, "expedited schedule failed", t)
                false
            }
        }
    }
}