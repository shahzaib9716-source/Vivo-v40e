package com.sentra.helper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Re-arm everything after reboot, after our own APK was replaced, and on the Vivo "quickboot"
 * variant OriginOS uses (Pinardin's BootCompletedReceiver listens for it, so we do too).
 *
 * Order matters: jobs first (they survive process death), then the foreground watchdog (it is
 * the thing Vivo's cleaner goes after in the first minutes), then one immediate pass.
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

    private fun bootstrap(context: Context, action: String) {
        val app = context.applicationContext
        val label = action.substringAfterLast('.')

        EnforcementJob.schedule(app)                                  // 15-min JobScheduler heartbeat
        EnforcementWorker.schedule(app)                               // WorkManager twin (survives our kill)
        EnforcementWorker.kickOnce(app)                               // one immediate autonomous pass
        WatcherService.start(app)                                     // 2-min FG watchdog over the kill window
        // P0-04: an interrupted pre-reboot check and an unposted alert are settled first.
        Remediation.recover(app)

        if (Enforcer.isDeviceOwner(app)) {
            Enforcer.hardenIfDeviceOwner(app)                         // rebuild DO hardening after reboot
        }

        val result = Remediation.run(app, "boot:$label", force = true)
        EventLog.push(
            app,
            RingLog.line(
                System.currentTimeMillis(),
                "boot:$label",
                // SINGLE verdict source: same evidence rule as every other surface.
                // null ⇒ debounced/skipped. Crashed/unknown passes carry their own verdicts.
                when {
                    // r15: render OUR OWN PASS's frozen report from the returned Pair — never
                    // the shared slot's (possibly newer) report.
                    result == null -> "boot check skipped (debounced)"
                    // r50: the line (title AND domain-labeled count) is frozen in the report —
                    // boot no longer re-derives a whole-pass count for a settings-scoped title.
                    else -> result.second.bootLine
                },
                Enforcer.tier(app).label
            )
        )
    }

    private companion object {
        private const val TAG = "SentraBoot"
    }
}