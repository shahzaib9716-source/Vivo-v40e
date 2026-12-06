package com.sentra.helper

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.widget.Toast

/**
 * Heartbeat enforcement: every 15 minutes (and on every boot) make sure Pinardin's
 * accessibility service is switched on. Runs with device-owner privileges so the write to
 * ENABLED_ACCESSIBILITY_SERVICES succeeds silently — no user interaction, no dialogs.
 */
class EnforcementJob : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        Thread {
            val fixed = if (!Enforcer.isPinardinEnabled(this)) Enforcer.enforce(this) else false
            if (fixed) {
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(this, "Sentra: Pinardin accessibility restored", Toast.LENGTH_LONG).show()
                }
            }
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val JOB_ID = 41

        fun schedule(ctx: Context) {
            val js = ctx.getSystemService(JobScheduler::class.java) ?: return
            val info = JobInfo.Builder(
                JOB_ID,
                ComponentName(ctx, EnforcementJob::class.java)
            )
                .setPeriodic(15 * 60 * 1000L)
                .setPersisted(true)
                .build()
            js.schedule(info)
        }
    }
}
