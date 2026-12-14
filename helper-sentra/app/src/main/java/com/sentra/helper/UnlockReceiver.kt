package com.sentra.helper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Screen unlock (and, belt-and-braces, screen-on) → immediate re-check.
 *
 * Rationale: the owner's phone is unlocked exactly when OriginOS has just finished its
 * background clean-up pass, so this is the cheapest moment to catch and undo a kill. Two
 * redundant paths are started:
 *
 *  - an *expedited* JobScheduler job (jumps the periodic job's queue — the "snooze-resistant"
 *    re-check), and
 *  - a synchronous pass inside goAsync(), which runs even if the OS refused the expedited job
 *    (API < 31, quota exhausted) — bounded well inside the ~10 s receiver budget.
 *
 * No foreground service is started here: background FGS starts are restricted since Android 12,
 * and a failure there would be silent.
 */
class UnlockReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_USER_PRESENT && action != Intent.ACTION_SCREEN_ON) return

        val scheduled = ExpeditedCheckJob.schedule(context)

        val pending = goAsync()
        Thread {
            try {
                val outcome = Remediation.run(
                    context.applicationContext,
                    if (scheduled) "unlock:${action.substringAfterLast('_')}+expedited"
                    else "unlock:${action.substringAfterLast('_')}"
                )
                Log.d(TAG, "unlock pass: ${outcome.javaClass.simpleName}")
            } catch (t: Throwable) {
                Log.w(TAG, "unlock pass failed", t)
            } finally {
                pending.finish()
            }
        }.start()
    }

    private companion object {
        private const val TAG = "SentraUnlock"
    }
}