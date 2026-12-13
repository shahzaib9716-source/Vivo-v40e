package com.sentra.helper

import android.content.Context
import android.util.Log

/**
 * The single funnel every trigger goes through — observers, boot receiver, unlock receiver,
 * jobs, workers and the UI's "Repair now" button — so the fix logic can only ever be wrong
 * in one place (and the log always tells the same story).
 *
 * Triggers seen in the wild on OriginOS: the OEM rewrites ENABLED_ACCESSIBILITY_SERVICES when it
 * force-stops the child, flips the accessibility master switch, or disables the component itself.
 */
object Remediation {

    private const val TAG = "SentraRemediation"

    /** Debounce: several triggers usually land together (settings write + state callback). */
    private const val MIN_GAP_MS = 1_500L

    /** Do not pad the 10-line log with "nothing to do" every screen-on. */
    private const val OK_LOG_THROTTLE_MS = 60_000L

    private const val KEY_LAST_OK_LOG = "last_ok_log_ms"

    private val lock = Any()

    @Volatile
    private var lastRunAt = 0L

    /**
     * @param source who called us — becomes the log's third column, e.g.
     *   "observer:enabled_accessibility_services", "unlock", "boot", "job:41", "manual".
     * @return the outcome, or null when the pass was debounced away.
     */
    fun run(context: Context, source: String, force: Boolean = false): EnforceOutcome? {
        synchronized(lock) {
            val now = System.currentTimeMillis()
            if (!force && now - lastRunAt < MIN_GAP_MS) {
                Log.d(TAG, "debounced ($source)")
                return null
            }
            lastRunAt = now
        }

        val app = context.applicationContext
        EventLog.noteRunStart(app, System.currentTimeMillis())
        val before = try {
            Enforcer.health(app)
        } catch (t: Throwable) {
            Log.w(TAG, "health probe failed", t)
            return null
        }

        if (!before.criticalHealthy) {
            Log.w(TAG, "repair needed ($source): $before")
        }

        val outcome = try {
            Enforcer.enforce(app, before)
        } catch (t: Throwable) {
            // A watchdog that dies on a surprise is worse than one that skips a beat.
            EventLog.push(app, RingLog.line(nowMs(), source, "PASS", t.javaClass.simpleName))
            return null
        }

        val harden = if (outcome.tier.isDeviceOwner) {
            try {
                Enforcer.hardenIfDeviceOwner(app)
            } catch (t: Throwable) {
                Log.w(TAG, "harden failed", t)
                emptyList()
            }
        } else emptyList()

        val adminNote = if (!before.adminActive) {
            try {
                Enforcer.adminNote(app)
            } catch (t: Throwable) {
                "device-admin probe failed (${t.javaClass.simpleName})"
            }
        } else null

        val after = try {
            Enforcer.health(app)
        } catch (t: Throwable) {
            // A failed post-check must NOT silently borrow the pre-pass snapshot: the honest
            // answer is "verification impossible", which blocks every celebration downstream.
            Log.w(TAG, "post-pass health read failed — repair verification impossible", t)
            null
        }

        // Verification verdict: a repair counts ONLY when changed is non-empty AND the post-pass
        // health read PROVES the critical path came up. Unknown/failed post-checks → "uncertain".
        val verifiedRepair = after != null && outcome.changed.isNotEmpty() && after.criticalHealthy

        // Owner mandate: after VERIFIED fixes only, submit a relaunch of the child app so it
        // re-registers its admin and reconnects its socket. Recorded as REQUESTED — whether it
        // actually did is unknown to us, and the log says so.
        if (outcome.changed.isNotEmpty()) {
            val kicked = try {
                Reviver.launchChildRequest(app)
            } catch (t: Throwable) {
                Log.w(TAG, "auto-launch failed", t)
                null
            }
            EventLog.push(app, RingLog.line(nowMs(), source, "REVIVE",
                kicked ?: ("no launch — ${Reviver.lastLaunchBlockReason ?: "unknown reason"}")))
        }

        // Owner mandate: once the helper is enforcing on its own (device-owner + repairs flowing),
        // hide the launcher icon — near-invisible but functional, same doctrine as the child app.
        SelfHide.autoHideAfterSetup(app)

        // Connection keeper: when the internet came back (real transition into VALIDATED),
        // kick the child app alive so its own code reconnects now, not on its lazy timer.
        // UNKNOWN/UNVALIDATED are not proof of an outage end — no kick on those.
        val netFlip = try {
            NetState.tick(app)
        } catch (t: Throwable) {
            Log.w(TAG, "net tick failed", t)
            null
        }
        if (netFlip == "came-online" && NetState.classify(app) == NetState.State.VALIDATED &&
            after?.criticalHealthy == true) {
            Reviver.launchChildRequest(app)?.let {
                EventLog.push(app, RingLog.line(nowMs(), source, "REVIVE", "net back — $it"))
            }
        }

        val summary = summarize(source, outcome, harden, adminNote, after)
        val loud = outcome.changed.isNotEmpty() || adminNote != null
        if (loud || shouldLogQuiet(app, nowMs())) {
            EventLog.push(app, summary)
        }

        when {
            // Counted/delivered as a repair ONLY when changed is non-empty AND the post-pass
            // health read PROVES the critical path is up (after==null ⇒ never here).
            verifiedRepair -> {
                EventLog.bumpFixCount(app)
                Notifier.cancelAlert(app)
                Notifier.alert(
                    app,
                    "Pinardin restored (verified)",
                    "${outcome.changed.size} verified repair(s) — ${outcome.tier.label} · $source",
                    openSettings = false
                )
            }
            outcome.changed.isNotEmpty() -> {
                // Writes went in but the post-check disagrees or could not read back: no victory
                // lap, no counter bump — an honest "uncertain".
                Notifier.alert(
                    app,
                    "Pinardin repair uncertain",
                    "changes submitted but unverified — check the dashboard · $source",
                    openSettings = false
                )
            }
            after != null && !after.criticalHealthy -> {
                Notifier.alert(
                    app,
                    "Pinardin still disabled",
                    if (outcome.tier.canWriteSecure) "remediation ran but the OS refused — $source"
                    else "tap to open the accessibility page · ${outcome.tier.label} · $source",
                    openSettings = true
                )
            }
            after == null && outcome.changed.isEmpty() -> {
                // Both probes failed: report honestly instead of wearing the old snapshot.
                Notifier.alert(
                    app,
                    "Pinardin status unknown",
                    "health probes failed — open the dashboard to retry · $source",
                    openSettings = false
                )
            }
            after?.let { it.notifListenerOn || it.adminActive } == true -> {
                Notifier.cancelAlert(app)
            }
        }

        Log.i(TAG, summary)
        // Attach the SINGLE verdict (computed from post-pass evidence) so the manual toast,
        // boot log and any future surface consume the exact same truth as the notification.
        return outcome.copy(
            verified = verifiedRepair,
            postCheckUnknown = after == null
        )
    }

    private fun summarize(
        source: String,
        outcome: EnforceOutcome,
        harden: List<String>,
        adminNote: String?,
        after: Health?
    ): String {
        // Consumes the SAME verdict computed for the outcome copy — no independent truth here.
        val what = when (outcome.verdict) {
            "RESTORED_VERIFIED" -> "FIXED+VERIFIED ${outcome.changed.size} item(s)"
            "SUBMITTED_UNVERIFIED" -> "SUBMITTED ${outcome.changed.size}, verification inconclusive"
            "STATUS_UNKNOWN" -> "STATUS UNKNOWN (probe failed)"
            else -> if (after?.criticalHealthy == true) "OK" else "STILL BROKEN"
        }
        val extra = buildList {
            addAll(harden)
            if (adminNote != null) add(adminNote)
            addAll(outcome.blocked)
        }
        val detail = extra.distinct().joinToString("; ")
        return RingLog.line(nowMs(), source, what, detail.ifEmpty { null })
    }

    private fun nowMs(): Long = System.currentTimeMillis()

    private fun shouldLogQuiet(context: Context, nowMs: Long): Boolean {
        val lastOk = SafeStore.getLong(context, KEY_LAST_OK_LOG, 0L)
        if (nowMs - lastOk < OK_LOG_THROTTLE_MS) return false
        return SafeStore.putLong(context, KEY_LAST_OK_LOG, nowMs)
    }
}