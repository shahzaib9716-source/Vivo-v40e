package com.sentra.helper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Re-arm everything after reboot, after our own APK was replaced, and on the Vivo "quickboot"
 * variant OriginOS uses (Pinardin's BootCompletedReceiver listens for it, so we do too).
 *
 * Order matters: the launcher entry is restored first (an upgrade must not leave a hidden icon),
 * then jobs (they survive process death), then the foreground watchdog (it is the thing Vivo's
 * cleaner goes after in the first minutes), then one immediate pass.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val pending = goAsync()
        Thread {
            try {
                bootstrap(context, action)
            } catch (t: Throwable) {
                Log.w(TAG, "bootstrap failed", t)
            } finally {
                pending.finish()
            }
        }.start()
    }

    /** Not private: the JVM boot-migration test drives this directly (no instrumentation). */
    fun bootstrap(context: Context, action: String) {
        val app = context.applicationContext
        val label = action.substringAfterLast('.')

        // r55/P0-05: visibility FIRST. A MY_PACKAGE_REPLACED boot is the upgrade that carries a
        // previously hidden launcher icon; restoring it must not wait behind a job, a service
        // start or a pass that might fail.
        SelfHide.ensureVisible(app)
        EnforcementJob.schedule(app)                                  // 15-min JobScheduler heartbeat
        EnforcementWorker.schedule(app)                               // WorkManager twin (survives our kill)
        EnforcementWorker.kickOnce(app)                               // one immediate autonomous pass
        WatcherService.start(app)                                     // 2-min FG watchdog over the kill window
        // P0-04: an interrupted pre-reboot check and an unposted alert are settled first.
        Remediation.recover(app)

        // r56-A (RC3): the pre-START harden call was REMOVED — [Remediation.pass] hardens INSIDE
        // the journaled pass, where the action belongs to a START-reserved, attributed pass
        // instead of mutating device policy before any identity exists.

        val result = Remediation.run(app, "boot:$label", force = true, boot = true)
        // M5: a normal pass carries its own boot line INSIDE the journal transaction — there is
        // no second writer here. Only a debounced call (no pass ran) leaves no line at all.
        Log.i(TAG, "boot pass: ${result.javaClass.simpleName}")
    }

    private companion object {
        private const val TAG = "SentraBoot"
    }
}