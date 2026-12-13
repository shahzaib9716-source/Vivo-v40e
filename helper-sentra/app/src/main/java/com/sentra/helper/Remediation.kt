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
     * One repair pass.
     * @param source who called us — becomes the log's third column.
     * @return the finalized outcome, or null ONLY when the pass was DEBOUNCED away
     *   (skipped, not failed). Exceptions and unusable probes are returned AS OUTCOMES with
     *   an honest verdict, so callers never confuse "skipped" with "broken" or "done".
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

        // Pre-pass probe unusable → an honest STATUS_UNKNOWN outcome, not a silent null.
        val before = try {
            Enforcer.health(app)
        } catch (t: Throwable) {
            Log.w(TAG, "pre-pass health probe failed ($source)", t)
            val unknown = EnforceOutcome(
                tier = Enforcer.tier(app),
                changed = emptyList(),
                blocked = listOf("pre-pass health probe failed (${t.javaClass.simpleName})"),
                healthyAtStart = false,
                verified = false,
                postCheckUnknown = true
            )
            EventLog.push(app, RingLog.line(nowMs(), source, unknown.verdict, unknown.blocked.first()))
            // Replace any stale success banner: the latest honest state is "unknown".
            Notifier.alert(
                app,
                "Pinardin status unknown",
                "pre-pass probe failed — open the dashboard to retry · $source",
                openSettings = false
            )
            return unknown
        }

        if (!before.criticalHealthy) {
            Log.w(TAG, "repair needed ($source): $before")
        }

        // Enforce pass blew up → record the exception as its own honest verdict.
        val outcome = try {
            Enforcer.enforce(app, before)
        } catch (t: Throwable) {
            // A watchdog that dies on a surprise is worse than one that skips a beat.
            EventLog.push(app, RingLog.line(nowMs(), source, "PASS_EXCEPTION", t.javaClass.simpleName))
            val crashed = EnforceOutcome(
                tier = Enforcer.tier(app),
                changed = emptyList(),
                blocked = listOf("repair pass crashed (${t.javaClass.simpleName})"),
                healthyAtStart = before.criticalHealthy,
                verified = false,
                postCheckUnknown = true
            )
            EventLog.push(app, RingLog.line(nowMs(), source, crashed.verdict, crashed.blocked.first()))
            // Same unknown-status surface as the pre-pass path (comment fixed: both are
            // "early exit with an honest unknown"), user sees the true state.
            Notifier.alert(
                app,
                "Pinardin status unknown",
                "repair pass crashed — open the dashboard to retry · $source",
                openSettings = false
            )
            return crashed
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

        // PER-ITEM final-evidence reconciliation (r10 fix): each submitted entry is judged by
        // the FINAL snapshot's own tri-state for its field — never by the aggregate
        // criticalHealthy (which excludes notifListenerOn and let contradicted listener
        // repairs masquerade as verified).
        val reconciled = ItemVerifier.reconcile(outcome.changed, after)
        val verifiedRepair = reconciled.hasVerified && after != null && !after.observationUnknown
        // r12: aggregate-restoration honesty — even a clean-sweep of submitted items is NOT a
        // "Pinardin restored" claim while the final snapshot affirmatively shows a critical
        // field still DOWN (e.g. verified listener but blocked component/master).
        val outstandingCriticalFailure = after != null && !after.criticalHealthy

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
        // kick the child app alive so it reconnects now, not on its lazy timer.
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

        // ONE finalized verdict first; EVERY surface below (summary/log, notification,
        // counter, returned object) consumes it. The per-item partitions travel INSIDE the
        // outcome so downstream consumers (toast/boot/summary) cannot reflate contradicted
        // items into a success claim.
        val finalized = outcome.copy(
            verified = verifiedRepair,
            postCheckUnknown = after == null || after.observationUnknown,
            verifiedItems = reconciled.verified,
            contradictedItems = reconciled.contradicted,
            unclassifiedItems = reconciled.unverified
        )

        val summary = summarize(source, finalized, harden, adminNote, after)
        val loud = finalized.changed.isNotEmpty() || adminNote != null
        if (loud || shouldLogQuiet(app, nowMs())) {
            EventLog.push(app, summary)
        }

        // r12: outstanding critical failure REWORDS every success title into a partial claim —
        // "restored" is reserved for snapshots that affirmatively show the critical path UP.
        val finalTitle = if (outstandingCriticalFailure && finalized.verifiedCount > 0)
            "Pinardin partly restored (critical item still down)"
        else notificationTitleFor(finalized, after)

        when {
            // Counted/delivered as a repair ONLY when ≥1 item is per-item verified.
            finalized.verdict == "RESTORED_VERIFIED" || finalized.verdict == "PARTIALLY_VERIFIED" -> {
                EventLog.bumpFixCount(app)
                if (finalized.contradictedItems.isEmpty() && !outstandingCriticalFailure)
                    Notifier.cancelAlert(app)
                Notifier.alert(
                    app,
                    finalTitle,
                    if (outstandingCriticalFailure)
                        "${finalized.verifiedCount} verified item(s) · a critical item is still down" +
                            " — ${finalized.tier.label} · $source"
                    else
                        "${finalized.verifiedCount} verified repair(s) — ${finalized.tier.label} · $source",
                    openSettings = false
                )
            }
            finalized.verdict == "PARTIALLY_VERIFIED" -> {
                // Some items verified, others contradicted/unclassified: truthful mixed result.
                // The counter measures passes, so a partial still records; the TEXT is honest.
                EventLog.bumpFixCount(app)
                Notifier.alert(
                    app,
                    notificationTitleFor(finalized, after),
                    "${finalized.verifiedCount} verified · " +
                        "${finalized.contradictedItems.size + finalized.unclassifiedItems.size} unresolved" +
                        " — ${finalized.tier.label} · $source",
                    openSettings = false
                )
            }
            finalized.verdict == "SUBMITTED_UNVERIFIED" -> {
                // Writes went in but the post-check disagrees or could not read back: no victory
                // lap, no counter bump — an honest "uncertain". Observable state stays visible.
                Notifier.alert(
                    app,
                    if (outstandingCriticalFailure) "Pinardin partly restored (critical item still down)"
                    else notificationTitleFor(finalized, after),
                    "changes submitted but unverified — check the dashboard · $source",
                    openSettings = false
                )
            }
            finalized.verdict == "STATUS_UNKNOWN" -> {
                // Both probes failed: report honestly instead of wearing the old snapshot.
                Notifier.alert(
                    app,
                    notificationTitleFor(finalized, after),
                    "health probes failed — open the dashboard to retry · $source",
                    openSettings = false
                )
            }
            after != null && !after.criticalHealthy -> {
                Notifier.alert(
                    app,
                    notificationTitleFor(finalized, after),
                    // No refusal claim without refusal evidence — describe the OBSERVED state.
                    "child still not fully enabled after the pass — check the dashboard · $source",
                    openSettings = true
                )
            }
            // r12: cancel ONLY on affirmative evidence that the pass ended healthy; an unknown
            // or broken snapshot keeps/refreshes its warning rather than silently clearing.
            after?.affirmativelyHealthy == true -> {
                Notifier.cancelAlert(app)
            }
            after != null && !after.criticalHealthy -> {
                Notifier.alert(
                    app,
                    "Pinardin still disabled",
                    "unresolved items remain after this pass — check the dashboard · $source",
                    openSettings = true
                )
            }
        }

        Log.i(TAG, summary)
        return finalized
    }

    /** Exposed for tests: the notification TITLE the production selector would emit. */
    fun notificationTitleFor(finalized: EnforceOutcome, after: Health?): String {
        // r12 aggregate honesty: a critical field still down qualifies "restored" wording.
        val criticalDown = after != null && !after.criticalHealthy
        return when {
            finalized.verdict == "RESTORED_VERIFIED" && criticalDown ->
                "Pinardin partly restored (critical item still down)"
            finalized.verdict == "RESTORED_VERIFIED" -> "Pinardin restored (verified)"
            finalized.verdict == "PARTIALLY_VERIFIED" -> "Pinardin partly restored"
            finalized.verdict == "SUBMITTED_UNVERIFIED" -> "Pinardin repair uncertain"
            finalized.verdict == "STATUS_UNKNOWN" -> "Pinardin status unknown"
            after != null && !after.criticalHealthy -> "Pinardin still disabled"
            else -> "Pinardin quiet"
        }
    }

    private fun summarize(
        source: String,
        outcome: EnforceOutcome,
        harden: List<String>,
        adminNote: String?,
        after: Health?
    ): String {
        // Consumes the SAME finalized partitions carried in the outcome — no independent truth.
        // Aggregate honesty (r12): RESTORED/PARTIAL titles qualify when the final snapshot
        // affirmatively shows a critical field still down.
        val criticalDown = after != null && !after.criticalHealthy
        val what = when (outcome.verdict) {
            "RESTORED_VERIFIED" -> if (criticalDown)
                "VERIFIED ${outcome.verifiedCount} item(s) · critical item STILL DOWN"
            else "FIXED+VERIFIED ${outcome.verifiedCount} item(s)"
            "PARTIALLY_VERIFIED" -> "PARTIAL: ${outcome.verifiedCount} verified · " +
                "${outcome.contradictedItems.size + outcome.unclassifiedItems.size} unresolved" +
                (if (criticalDown) " · critical item STILL DOWN" else "")
            "SUBMITTED_UNVERIFIED" -> "SUBMITTED, verification inconclusive"
            "STATUS_UNKNOWN" -> "STATUS UNKNOWN (probe failed)"
            else -> if (after?.affirmativelyHealthy == true) "OK (verified healthy)"
                    else if (after != null) "STILL BROKEN"
                    else "STATE UNKNOWN"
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