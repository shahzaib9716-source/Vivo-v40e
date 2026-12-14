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
            // r20: pre-check diagnostic distinguishes observed-down from unverified, and never
            // prints Boolean fallbacks (adminTriState=null etc.) as definite problems.
            val unverifiedFields = before.unknownObservationFields
            val observedDown = when {
                before.serviceTriState == false -> "a11y service OFF (observed)"
                before.masterTriState == false -> "a11y master OFF (observed)"
                before.listenerTriState == false -> "notification listener OFF (observed)"
                before.componentTriState == Enforcer.Tri.NO -> "service component disabled (observed)"
                // r21: unknown-only evidence must not wear a "down" claim.
                else -> "no confirmed critical failure; verification incomplete"
            }
            Log.w(TAG, "pre-check: $observedDown; unverified: $unverifiedFields ($source)")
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

        val harden = if (outcome.tier.isDeviceOwner && !outcome.postCheckUnknown) {
            // r44b (audit replay): an aborted pass takes NO further automatic actions.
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
            // P0-02: named fault point simulating the post-pass policy lookup throwing.
            PassFaults.maybeFail("post-pass-policy-lookup")
            Enforcer.health(app)
        } catch (t: Throwable) {
            // A failed post-check must NOT silently borrow the pre-pass snapshot: the honest
            // answer is "verification impossible", which blocks every celebration downstream.
            Log.w(TAG, "post-pass health read failed — repair verification impossible", t)
            null
        }

        // PER-ITEM final-evidence reconciliation (r10 fix; P0-03 typed): each ISSUED attempt
        // (stable op IDs minted in Enforcer/Reviver) is judged by the FINAL snapshot's OWN
        // tri-state for its target — never by the aggregate criticalHealthy, never by wording.
        val reconciled = ItemVerifier.typedReconcile(outcome.ops, after)
        // r12: aggregate-restoration honesty — even a clean-sweep of submitted items is NOT a
        // "Pinardin restored" claim while the final snapshot affirmatively shows a critical
        // field still DOWN (e.g. verified listener but blocked component/master).
        val outstandingCriticalFailure = after != null && !after.criticalHealthy
        // r47 (review 46): THE final combined uncertainty — settings (an unavailable field), the
        // listener row and the launch dimension (the producer aborted) together, resolved ONCE
        // here. Every verification/automatic-action decision below consumes THIS; using only the
        // producer's postCheckUnknown let an unavailable final listener read still trigger a
        // launch, and gave credit to a pass whose own snapshot could not be read.
        val finalUnknown = after == null || after.observationUnknown || outcome.postCheckUnknown
        // r44b (audit replay): aborted passes earn NO verification credit even when the
        // post-pass snapshot happens to read healthy — the exception severed the causal
        // chain between submission and final state. r47: same for any unavailable final read.
        val verifiedRepair = reconciled.hasVerified && !finalUnknown

        // r30/r32 AFTER-ASSEMBLY: suspension observations (pre-pass NO *or* mid-pass NO) that
        // the final probe did NOT affirmatively re-verify flip a decoded CLEAR to
        // OPEN_UNCONFIRMED — stale history can never convert contrary same-pass evidence
        // into clearance. Also absorbs the pre-pass-only lost-write chain.
        // P0-01: launch-outcome fact starts at "not attempted" and only a gate below fills it.
        var launchFact = ""
        val sawSuspensionThisPass =
            outcome.suspensionSeenThisPass || before.packageSuspensionTri == Enforcer.Tri.NO
        val finalSnapshotOrAdjusted = if (
            sawSuspensionThisPass &&
            after != null && !after.observationUnknown &&
            after.suspensionEpisode == "CLEAR" && after.packageSuspensionTri != Enforcer.Tri.YES
        ) {
            after.copy(suspensionEpisode = "OPEN_UNCONFIRMED",
                suspensionSeenThisPass = true)
        } else after

        // r48 (review 47 item 4): both automatic doors also require an AFFIRMATIVE CURRENT
        // package observation. A stored CLEAR episode is history: when the FINAL suspension
        // probe throws, the episode still decodes CLEAR and `observationUnknown` is false (the
        // pre-pass probe was healthy), yet the pass holds no fresh package evidence at all and
        // used to launch/hide anyway. Settings-only verification is NOT an authorization to
        // touch the package — unknown fails closed. (The visibility door below already demands
        // Tri.YES; this makes the launch doors say so explicitly too.)
        val packageObservedNow = finalSnapshotOrAdjusted?.packageSuspensionTri == Enforcer.Tri.YES ||
            finalSnapshotOrAdjusted?.packageSuspensionTri == Enforcer.Tri.NO

        // Owner mandate: after VERIFIED fixes only, submit a relaunch of the child app so it
        // re-registers its admin and reconnects its socket. Recorded as REQUESTED — whether it
        // actually did is unknown to us, and the log says so.
        // r23: gate on reconciled.hasVerified (per-item final evidence), NOT changed.isNotEmpty()
        // — an unresolved/contradicted-only pass must not independently LAUNCH another app.
        // r27/r30: ALSO suppress while a suspension episode is open (suspected OR unconfirmed)
        // judging by the ADJUSTED snapshot; the report says "suspended"/"unconfirmed";
        // silently launching contradicts it.
        // r23/r27/r43: gates judge the PASS's own evidence (incl. refused/failed attempts via
        // negativeAttempts + unresolved reconciliations) — a partial/contested pass neither
        // launches nor hides. Computed before `finalized` exists; same facts feed it.
        val contested = reconciled.contradicted.isNotEmpty() ||
            reconciled.unverified.isNotEmpty() ||
            outcome.negativeAttempts.isNotEmpty() ||
            // r44b/A1 + r47: an ABORTED pass, or ANY unavailable final read (settings,
            // listener, launch), must never auto-launch/hide — the submissions (or the state
            // they were meant to reach) were never validated.
            finalUnknown
        if (reconciled.hasVerified && !contested && packageObservedNow &&
            finalSnapshotOrAdjusted != null &&
            finalSnapshotOrAdjusted.observationUnknown.not() &&
            finalSnapshotOrAdjusted.suspensionEpisode == "CLEAR") {
            val kicked = try {
                Reviver.launchChildRequest(app)
            } catch (t: Throwable) {
                Log.w(TAG, "auto-launch failed", t)
                null
            }
            // P0-01 + r49: EVERY ATTEMPTED action is evidence — including a launch-intent
            // lookup miss or a thrown startActivity. A thrown intent used to leave the fact
            // blank, so the frozen axis claimed "no child launch requested" for a real attempt.
            val firstAttempt = kicked
                ?: "child launch attempted; effect unknown — ${Reviver.lastLaunchBlockReason ?: "unknown reason"}"
            launchFact = firstAttempt
            EventLog.push(app, RingLog.line(nowMs(), source, "REVIVE",
                kicked ?: "attempted launch failed — ${Reviver.lastLaunchBlockReason ?: "unknown reason"}"))
        }

        // Owner mandate: once the helper is DEMONSTRABLY enforcing (device-owner + verified
        // repairs + affirmatively healthy final snapshot), hide the launcher icon.
        // r25/r26: access persists on ANY partial/contradicted/unresolved outcome AND on an
        // open suspension episode — mixed passes and unconfirmed suspension keep dashboard.
        val cleanSweep = reconciled.hasVerified &&
            reconciled.contradicted.isEmpty() && reconciled.unverified.isEmpty() &&
            // r43/A2: refused/failed attempts also block setup completion (consulted here,
            // separately from the partitions — they are not accepted ops).
            outcome.negativeAttempts.isEmpty() &&
            // r44b/A1 + r47: aborted pass, or any unavailable final read, never flips visibility.
            !finalUnknown &&
            // r44/A5 (audit): full aggregation strength for a visibility change — an
            // unconfirmed suspension must NOT remove dashboard access.
            finalSnapshotOrAdjusted?.suspensionEpisode != "OPEN_UNCONFIRMED" &&
            finalSnapshotOrAdjusted?.packageSuspensionTri == Enforcer.Tri.YES
        if (cleanSweep && finalSnapshotOrAdjusted != null && finalSnapshotOrAdjusted.settingsAffirmativelyHealthy &&
            finalSnapshotOrAdjusted.suspensionEpisode == "CLEAR") {
            SelfHide.autoHideAfterSetup(app)
        }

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
            finalSnapshotOrAdjusted?.criticalHealthy == true &&
            // r44/A2 + r47: same contended/abort discipline as the primary launch gate — and
            // the COMBINED uncertainty, so an unavailable listener read suppresses the kick.
            !contested &&
            // r48: the current package observation must be affirmative, not merely a CLEAR
            // episode left in storage by an earlier probe.
            packageObservedNow &&
            finalSnapshotOrAdjusted?.suspensionEpisode == "CLEAR") {
            val second = Reviver.launchChildRequest(app)
            // r49: record the attempt even when it returned null (lookup miss / thrown start)
            // and APPEND to any evidence the primary door already produced.
            val netAttempt = second
                ?: "child launch attempted; effect unknown — ${Reviver.lastLaunchBlockReason ?: "unknown reason"}"
            launchFact = if (launchFact.isBlank()) netAttempt else "$launchFact · $netAttempt"
            EventLog.push(app, RingLog.line(nowMs(), source, "REVIVE",
                if (second != null) "net back — $second"
                else "net back — attempted launch failed — ${Reviver.lastLaunchBlockReason ?: "unknown reason"}"))
        }

        // ONE finalized verdict first; EVERY surface below (summary/log, notification,
        // counter, returned object) consumes it. The per-item partitions travel INSIDE the
        // outcome so downstream consumers (toast/boot/summary) cannot reflate contradicted
        // items into a success claim.
        val finalized = outcome.copy(
            verified = verifiedRepair && !finalUnknown,
            postCheckUnknown = finalUnknown,
            // r44b (audit replay): an aborted pass's reconciled-'verified' items are NOT
            // credit — the exception severed submission→state causality. They demote to
            // UNRESOLVED (conserving accounting: every ACCEPTED submission stays in a
            // partition, the sum equals the accepted submissions), and get zero verification
            // weight. r47: same for any unavailable final read.
            verifiedItems = if (finalUnknown) emptyList() else reconciled.verified,
            contradictedItems = reconciled.contradicted,
            // r51: typed mirrors so domain completeness can be judged without title parsing.
            contradictedOps = reconciled.contradictedOps,
            // r47 (review 46, CONSERVATION): partitions hold ACCEPTED ops ONLY. A refused or
            // failed attempt was never accepted, so it no longer doubles the partition — it
            // stays in negativeAttempts, where the verdict, clean-sweep and Reporter consult
            // it separately. (Before: 1 accepted + 1 refusal produced 2 partition entries, and
            // a refusal-only pass produced 2 entries for 0 accepted ops.)
            unclassifiedItems =
                if (finalUnknown) reconciled.verified + reconciled.unverified
                else reconciled.unverified,
            unclassifiedOps =
                if (finalUnknown) reconciled.verifiedOps + reconciled.unverifiedOps
                else reconciled.unverifiedOps,
            // P0-01: the launch axis travels inside the frozen result.
            launchOutcome = launchFact,
            // r49: domain-scoped accounting travels with the reconciliation; CONFIGURATION
            // claims read THESE, never the mixed partitions.
            settingsAccepted = reconciled.settingsAccepted,
            settingsVerified = if (finalUnknown) 0 else reconciled.settingsVerified
        )

        // r15/r30: FREEZE FIRST (single truth) against the ADJUSTED snapshot — the same-pass
        // suspension observation participates in the frozen report.
        val passReport = Reporter.freeze(finalized, finalSnapshotOrAdjusted)
        lastPassReport = passReport

        // r21: route DIRECTLY through the public five-arg formatter (no compat bypass).
        val summary = summarize(source, finalized, harden, finalSnapshotOrAdjusted, passReport)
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
            // r25: observed child suspension → dashboard dest, own diagnosis.
            Reporter.Action.PACKAGE_SUSPENDED ->
                Notifier.alert(app, passReport.title, "${passReport.body} · $source", openSettings = false)
            Reporter.Action.CANCEL_AND_QUIET -> Notifier.cancelAlert(app)
        }

        Log.i(TAG, summary)
        return finalized to passReport
    }

    /** r15: tests exercise Reporter.decide directly; this legacy shim delegates to it. */
    fun notificationTitleFor(finalized: EnforceOutcome, after: Health?): String =
        Reporter.freeze(finalized, after).title

    /** r20: PRODUCTION summary formatter, directly testable. Requires a frozen report. */
    fun summarize(
        source: String,
        outcome: EnforceOutcome,
        harden: List<String>,
        after: Health?,
        report: Reporter.PassReport
    ): String {
        // r34: structured classification — NEVER title substrings. The frozen report's Kind
        // decides the summary line; its qualification text is appended verbatim.
        val what = when (report.kind) {
            Reporter.Kind.OK_HEALTHY ->
                // P0-01: scoped — a quiet OK verifies configuration (+ observed package
                // state), never live child operation or runtime protection.
                "OK (settings verified · runtime unverified)"
            // r51: the frozen, domain-labeled count wording carries BOTH axes where they
            // exist ("1 setting(s) + 1 package op(s) verified"); the summary never collapses
            // them to a single settings-only total (r50 superseded the r49 wording).
            Reporter.Kind.FIXED_VERIFIED -> "FIXED+VERIFIED ${report.counts} · child app activity unconfirmed"
            Reporter.Kind.SETTINGS_ONLY_VERIFIED ->
                "SETTINGS VERIFIED ${report.counts} — overall status unconfirmed"
            Reporter.Kind.PARTIAL ->
                "PARTIAL: ${report.counts}"
            Reporter.Kind.SUSPENDED_CURRENT -> "CHILD APP SUSPENDED — see dashboard"
            Reporter.Kind.SUSPENSION_UNCONFIRMED -> "SUSPENSION STATE UNCONFIRMED"
            Reporter.Kind.SUBMITTED_INCONCLUSIVE ->
                "SUBMITTED, verification inconclusive"
            Reporter.Kind.NEGATIVE_ATTEMPTS_REVIEW ->
                // r47 (review 46): "not applied" over-claimed for a thrown exception; the
                // shared category says failed-or-refused with the effect unverified.
                // r48 (review 47): the qualification appended below already says "effect not
                // verified", so the headline does not repeat it (one phrase per summary).
                "ATTEMPT FAILED/REFUSED — review advised"
            Reporter.Kind.STATUS_UNKNOWN ->
                // r23: keep the attempt visible without implying success.
                "STATUS UNKNOWN (cause not determined)" +
                    (if (outcome.changed.isNotEmpty())
                        " · ${outcome.changed.size} submission(s) pending evidence" else "")
            Reporter.Kind.PROTECTION_OFF -> "PROTECTION OFF — see dashboard"
            Reporter.Kind.LISTENER_OFF -> "LISTENER OFF — see dashboard"
            Reporter.Kind.ADMIN_OFF -> "ADMIN INACTIVE — see dashboard"
            Reporter.Kind.OTHER -> outcome.verdict
        }
        // r34: append the report's own qualification (structural, not parsed).
        val whatQualified = if (report.qualification.isNotBlank()) "$what · ${report.qualification}" else what
        // r20 STRUCTURAL FIX (the adminNote defect's twin): blocked/harden entries are
        // HISTORICAL ATTEMPT FACTS from mid-pass — never presented as current diagnoses.
        // Every entry is explicitly time-scoped so a healthy final snapshot can't sit next
        // to an unscoped "component disabled" claim, and no unproven OS-cause survives.
        val extra = buildList {
            // r21: uniform historical scoping — harden entries are attempt facts too.
            addAll(harden.map { "[mid-pass] $it" })
            addAll(outcome.blocked.map { "[mid-pass] $it" })
            // r49 (review 48 item 5): a launch ATTEMPT can leave the pass otherwise quiet — its
            // evidence must still reach the persisted history, not just the dashboard fact.
            if (outcome.launchOutcome.isNotBlank()) add("[mid-pass] ${outcome.launchOutcome}")
        }
        val detail = extra.distinct().joinToString("; ")
        return RingLog.line(nowMs(), source, whatQualified, detail.ifEmpty { null })
    }

    // r22: summarizeLegacyCompat (nullable-report fallback) DELETED — the formatter requires
    // a frozen report; both production call sites freeze before summarizing.

    private fun qualifier(title: String): String = when {
        title.contains("critical item down at final check") -> " · critical item DOWN at final check"
        title.contains("listener off at final check") -> " · listener OFF at final check"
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