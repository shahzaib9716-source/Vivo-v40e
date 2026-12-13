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

        if (Enforcer.isDeviceOwner(app)) {
            Enforcer.hardenIfDeviceOwner(app)                         // rebuild DO hardening after reboot
        }

        val outcome = Remediation.run(app, "boot:$label", force = true)
        EventLog.push(
            app,
            RingLog.line(
                System.currentTimeMillis(),
                "boot:$label",
                // SINGLE verdict source: same evidence rule as every other surface.
                // null ⇒ debounced/skipped. Crashed/unknown passes carry their own verdicts.
                when {
                    outcome == null -> "boot check skipped (debounced)"
                    outcome.verdict == "RESTORED_VERIFIED" -> "FIXED+VERIFIED on boot (${outcome.verifiedCount} item(s))"
                    outcome.verdict == "PARTIALLY_VERIFIED" ->
                        "PARTIAL on boot: ${outcome.verifiedCount} verified · " +
                            "${outcome.contradictedItems.size + outcome.unclassifiedItems.size} unresolved"
                    outcome.verdict == "SUBMITTED_UNVERIFIED" -> "submitted on boot (unverified)"
                    outcome.verdict == "STATUS_UNKNOWN" -> "boot check inconclusive (probe failed)"
                    // No change recorded BUT the post-pass says the child is still unhealthy —
                    // a blocked/unwell state, never advertised as "done".
                    outcome.changed.isEmpty() && outcome.blocked.isNotEmpty() ->
                        "boot check: attention needed — ${outcome.blocked.first()}"
                    else -> "boot check done"
                },
                Enforcer.tier(app).label
            )
        )
    }

    private companion object {
        private const val TAG = "SentraBoot"
    }
}