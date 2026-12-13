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

    /** r14: the latest pass's frozen reporting decision, rendered verbatim by the toast/boot. */
    @Volatile
    var lastPassReport: Reporter.PassReport? = null
        private set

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
     * @return the finalized outcome **plus its own frozen PassReport**, or null ONLY when the
     *   pass was DEBOUNCED away (skipped, not failed). Exceptions and unusable probes return
     *   their own honest outcomes+reports, so a caller can never show a previous pass's result.
     */
    fun run(context: Context, source: String, force: Boolean = false): Pair<EnforceOutcome, Reporter.PassReport>? {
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
            // r15: FREEZE + carry this failure's own report — toast/boot render THESE words,
            // never a previous pass's success.
            val report = Reporter.freeze(unknown, null)
            lastPassReport = report
            Notifier.alert(app, report.title, "${report.body} · $source", openSettings = false)
            return unknown to report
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
            // r15: freeze + carry the crash's own report (same honesty rule as pre-pass).
            val report = Reporter.freeze(crashed, null)
            lastPassReport = report
            Notifier.alert(app, report.title, "${report.body} · $source", openSettings = false)
            return crashed to report
        }

        val harden = if (outcome.tier.isDeviceOwner) {
            try {
                Enforcer.hardenIfDeviceOwner(app)
            } catch (t: Throwable) {
                Log.w(TAG, "harden failed", t)
                emptyList()
            }
        } else emptyList()

        // r19: REMOVED the independent adminNote. It probed admin separately from the final
        // snapshot and turned unavailable evidence into a definite 'not registered' claim —
        // the exact fabrication r18 killed inside Reporter. Final-snapshot-derived diagnoses
        // (frozen report) are the ONLY admin wording that reaches the summary now.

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

        // r15: FREEZE FIRST (single truth), THEN summary from that frozen report.
        val passReport = Reporter.freeze(finalized, after)
        lastPassReport = passReport

        val summary = summarize(source, finalized, harden, null, after, passReport)
        // r16: quiet-throttle ONLY genuinely quiet healthy reports. Status transitions INTO
        // unknown/uncertain/down ALWAYS persist — a suppressed failure next to a fresh OK
        // stamp is exactly the stale-success lie this reporter exists to prevent.
        val quietHealthy = passReport.action == Reporter.Action.CANCEL_AND_QUIET
        val loud = !quietHealthy || finalized.changed.isNotEmpty()
        if (loud || shouldLogQuiet(app, nowMs())) {
            EventLog.push(app, summary)
        }

        when (passReport.action) {
            Reporter.Action.BUMP_AND_ALERT -> {
                EventLog.bumpFixCount(app)
                Notifier.alert(app, passReport.title, "${passReport.body} · $source", openSettings = false)
            }
            Reporter.Action.ALERT_ONLY ->
                Notifier.alert(app, passReport.title, "${passReport.body} · $source", openSettings = false)
            // r17: ALERT_ONLY bodies already say "dashboard" and DON'T deep-link to a settings
            // page — destination text alignment is the point; openSettings=false is neutral.
            Reporter.Action.ALERT_STILL_DOWN ->
                Notifier.alert(app, passReport.title, "${passReport.body} · $source", openSettings = false)
            // r17: LISTENER_DOWN/ADMIN_OFF texts say "check the dashboard" → dashboard dest.
            Reporter.Action.LISTENER_DOWN ->
                Notifier.alert(app, passReport.title, "${passReport.body} · $source", openSettings = false)
            Reporter.Action.ADMIN_OFF ->
                Notifier.alert(app, passReport.title, "${passReport.body} · $source", openSettings = false)
            Reporter.Action.CANCEL_AND_QUIET -> Notifier.cancelAlert(app)
        }

        Log.i(TAG, summary)
        return finalized to passReport
    }

    /** r15: tests exercise Reporter.decide directly; this legacy shim delegates to it. */
    fun notificationTitleFor(finalized: EnforceOutcome, after: Health?): String =
        Reporter.freeze(finalized, after).title

    private fun summarize(
        source: String,
        outcome: EnforceOutcome,
        harden: List<String>,
        adminNote: String?,
        after: Health?,
        report: Reporter.PassReport?
    ): String {
        // r15: the log wording comes from the FROZEN report when one exists — the same truth
        // the notification showed. Falls back to the outcome verdict only for exotic paths.
        val what = when {
            report != null -> when (report.action) {
                Reporter.Action.BUMP_AND_ALERT ->
                    if (report.title.contains("partly"))
                        "PARTIAL: ${outcome.verifiedCount} verified${qualifier(report.title)}"
                    else "FIXED+VERIFIED ${outcome.verifiedCount} item(s)"
                Reporter.Action.ALERT_ONLY ->
                    if (report.title.contains("status unknown")) "STATUS UNKNOWN (cause not determined)"
                    else "SUBMITTED, verification inconclusive"
                Reporter.Action.ALERT_STILL_DOWN -> "PROTECTION OFF — see dashboard"
                // r16: listener-only down is a SEPARATE log status — not "still disabled".
                Reporter.Action.LISTENER_DOWN -> "LISTENER OFF — see dashboard"
                // r17: observed-inactive admin is its OWN log status.
                Reporter.Action.ADMIN_OFF -> "ADMIN INACTIVE — see dashboard"
                Reporter.Action.CANCEL_AND_QUIET -> "OK (verified healthy)"
            }
            outcome.verdict == "RESTORED_VERIFIED" -> "FIXED+VERIFIED ${outcome.verifiedCount} item(s)"
            outcome.verdict == "PARTIALLY_VERIFIED" -> "PARTIAL: ${outcome.verifiedCount} verified · " +
                "${outcome.contradictedItems.size + outcome.unclassifiedItems.size} unresolved"
            outcome.verdict == "SUBMITTED_UNVERIFIED" -> "SUBMITTED, verification inconclusive"
            outcome.verdict == "STATUS_UNKNOWN" -> "STATUS UNKNOWN (cause not determined)"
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

    private fun qualifier(title: String): String = when {
        title.contains("critical item still down") -> " · critical item STILL DOWN"
        title.contains("listener still off") -> " · listener STILL OFF"
        title.contains("unresolved") -> " · some items unresolved"
        title.contains("device admin off") -> " · device-admin INACTIVE"
        else -> ""
    }

    private fun nowMs(): Long = System.currentTimeMillis()

    private fun shouldLogQuiet(context: Context, nowMs: Long): Boolean {
        val lastOk = SafeStore.getLong(context, KEY_LAST_OK_LOG, 0L)
        if (nowMs - lastOk < OK_LOG_THROTTLE_MS) return false
        return SafeStore.putLong(context, KEY_LAST_OK_LOG, nowMs)
    }
}