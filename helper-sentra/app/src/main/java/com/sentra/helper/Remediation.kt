package com.sentra.helper

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The single funnel every trigger goes through — observers, boot receiver, unlock receiver,
 * jobs, workers and the UI's "Repair now" button — so the fix logic can only ever be wrong
 * in one place (and the log always tells the same story).
 *
 * Triggers seen in the wild on OriginOS: the OEM rewrites ENABLED_ACCESSIBILITY_SERVICES when it
 * force-stops the child, flips the accessibility master switch, or disables the component itself.
 *
 * P0-04: the funnel is also the SERIALIZATION point. Every pass — execution AND publication —
 * runs on one single-flight background queue, so two triggers that land together can no longer
 * interleave their reports, their counter credit or their notifications. A forced trigger skips
 * the time debounce but still queues behind whatever is already running.
 */
object Remediation {

    private const val TAG = "SentraRemediation"

    /** r14: the latest pass's frozen reporting decision, rendered verbatim by the toast/boot. */
    @Volatile
    var lastPassReport: Reporter.PassReport? = null
        private set

    /** Set when the newest pass produced a result that could NOT be made durable. */
    @Volatile
    var lastPassUnsaved: Boolean = false
        private set

    /** Test seam: a new process starts with no in-memory report and no debounce carry-over. */
    fun resetForTests() {
        lastPassReport = null
        lastPassUnsaved = false
        lastRunMono = 0L
        PassJournal.resetIdentityForTests()
    }

    /** Debounce: several triggers usually land together (settings write + state callback). */
    private const val MIN_GAP_MS = 1_500L

    private const val KEY_INTERRUPT_NOTED = "pass_interrupt_noted_id"   // mirror, owned by PassJournal

    private val lock = Any()

    @Volatile
    private var lastRunMono = 0L

    /** One background thread, ordered FIFO: the whole pass and its publication are serialized. */
    private val queue: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sentra-pass").apply { isDaemon = true }
    }

    /**
     * One repair pass, blocking the CALLING (background) thread until it — and its publication —
     * is finished. Safe to call from several triggers at once; the queue orders them.
     * @param source who called us — becomes the log's third column.
     * @return the finalized outcome **plus its own frozen PassReport**, or null ONLY when the
     *   pass was DEBOUNCED away (skipped, not failed). Exceptions and unusable probes return
     *   their own honest outcomes+reports, so a caller can never show a previous pass's result.
     */
    fun run(context: Context, source: String, force: Boolean = false): Pair<EnforceOutcome, Reporter.PassReport>? =
        try {
            queue.submit(Callable { execute(context, source, force) }).get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "pass wait interrupted ($source)")
            null
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }

    /**
     * Non-blocking pass for the UI thread: enqueue, apply the debounce inside the queue, then
     * hand the result back on the main thread (or on the worker when no looper exists, e.g. in
     * JVM tests).
     */
    fun request(context: Context, source: String, force: Boolean = true,
                done: (Pair<EnforceOutcome, Reporter.PassReport>?) -> Unit) {
        val app = context.applicationContext
        queue.execute {
            val result = try {
                execute(app, source, force)
            } catch (t: Throwable) {
                Log.e(TAG, "pass crashed outside its own handling ($source)", t)
                null
            }
            val main = try { Looper.getMainLooper() } catch (t: Throwable) { null }
            if (main != null) Handler(main).post { done(result) } else done(result)
        }
    }

    /**
     * Startup recovery (P0-04). Runs BEFORE any new pass:
     *  - a start marker without a durable completion stays a visible interrupted/unverified
     *    check (the completed result before it remains, clearly dated as historical);
     *  - an alert that was persisted but never posted (crash between commit and post) is
     *    re-posted from the stored record — with no second counter credit.
     *
     * r54: the interruption evidence and its acknowledgement are ONE journal transaction, so a
     * rejected write can never advance the acknowledged id past an unnoted pass.
     */
    fun recover(context: Context) {
        val app = context.applicationContext
        try {
            PassJournal.reconcile(app, nowMs())
            val pending = PassJournal.pendingAlert(app)
            if (pending != null) {
                if (pending.action == Reporter.Action.CANCEL_AND_QUIET.name) {
                    Notifier.cancelAlert(app)
                } else {
                    Notifier.alert(app, pending.title, "${pending.body} · recovered", openSettings = false)
                }
                PassJournal.markPosted(app, pending.id)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "recovery failed", t)
        }
    }

    private fun execute(context: Context, source: String, force: Boolean): Pair<EnforceOutcome, Reporter.PassReport>? {
        val app = context.applicationContext
        val mono = Monotonic.now()
        synchronized(lock) {
            // A reset monotonic clock (reboot) reads as "long enough" — never as debounced.
            val gap = if (mono < lastRunMono) Long.MAX_VALUE else mono - lastRunMono
            if (!force && gap < MIN_GAP_MS) {
                Log.d(TAG, "debounced ($source)")
                return null
            }
            lastRunMono = mono
        }

        // r54: the START is a PREREQUISITE. Identity, ordering and the START are reserved in one
        // journal transaction (which also reconciles a dead predecessor) before any side effect.
        val started = PassJournal.startPass(app, nowMs())
        if (started !is PassJournal.StartResult.Started) {
            val reason = (started as PassJournal.StartResult.Refused).reason
            Log.w(TAG, "pass not started ($reason)")
            return notStarted(app, source, reason)
        }
        val passId = started.id
        PassJournal.markInFlight(passId)
        try {
            return pass(app, source, passId)
        } finally {
            PassJournal.clearInFlight(passId)
        }
    }

    /** No confirmed START ⇒ zero mutations: the pass body never ran. */
    private fun notStarted(
        app: Context,
        source: String,
        reason: String
    ): Pair<EnforceOutcome, Reporter.PassReport> {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(app),
            changed = emptyList(),
            blocked = listOf("check could not be started ($reason)"),
            healthyAtStart = false,
            verified = false,
            postCheckUnknown = true
        )
        val report = Reporter.PassReport(
            action = Reporter.Action.ALERT_ONLY,
            title = "Pinardin check not started",
            body = "The check could not be recorded ($reason) — nothing was changed",
            kind = Reporter.Kind.STATUS_UNKNOWN,
            saved = false
        )
        lastPassUnsaved = true
        lastPassReport = report
        publish(app, 0L, source, report, unsaved = true)
        return outcome to report
    }

    /** The pass body. Every exit goes through [deliver], so no path can skip finalization. */
    private fun pass(
        app: Context,
        source: String,
        passId: Long
    ): Pair<EnforceOutcome, Reporter.PassReport> {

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
            EventLog.push(app, RingLog.line(nowMs(), source, unknown.verdict, unknown.blocked.first(), passId))
            // r15: FREEZE + carry this failure's own report — toast/boot render THESE words,
            // never a previous pass's success.
            val report = Reporter.freeze(unknown, null, passId)
            return deliver(app, passId, source, unknown, report, emptyList(), null, forceLog = true)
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
            EventLog.push(app, RingLog.line(nowMs(), source, "PASS_EXCEPTION", t.javaClass.simpleName, passId))
            val crashed = EnforceOutcome(
                tier = Enforcer.tier(app),
                changed = emptyList(),
                blocked = listOf("repair pass crashed (${t.javaClass.simpleName})"),
                healthyAtStart = before.criticalHealthy,
                verified = false,
                postCheckUnknown = true
            )
            EventLog.push(app, RingLog.line(nowMs(), source, crashed.verdict, crashed.blocked.first(), passId))
            // r15: freeze + carry the crash's own report (same honesty rule as pre-pass).
            val report = Reporter.freeze(crashed, null, passId)
            return deliver(app, passId, source, crashed, report, emptyList(), null, forceLog = true)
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
                kicked ?: "attempted launch failed — ${Reviver.lastLaunchBlockReason ?: "unknown reason"}", passId))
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
                else "net back — attempted launch failed — ${Reviver.lastLaunchBlockReason ?: "unknown reason"}", passId))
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
        val passReport = Reporter.freeze(finalized, finalSnapshotOrAdjusted, passId)
        return deliver(app, passId, source, finalized, passReport, harden, finalSnapshotOrAdjusted)
    }

    /**
     * P0-04: the ONE finalization path. Builds the summary, decides (transition-aware) whether
     * the line is recorded, commits the pass atomically, and only then publishes.
     *
     * A rejected commit keeps the current failure visible and returns the report flagged
     * [Reporter.PassReport.saved] = false — no credit, no "saved" claim.
     */
    private fun deliver(
        app: Context,
        passId: Long,
        source: String,
        finalized: EnforceOutcome,
        report: Reporter.PassReport,
        harden: List<String>,
        after: Health?,
        forceLog: Boolean = false
    ): Pair<EnforceOutcome, Reporter.PassReport> {
        val summary = summarize(source, finalized, harden, after, report, passId)
        val healthClass = healthClassOf(report)
        val credit = report.action == Reporter.Action.BUMP_AND_ALERT
        val result = PassJournal.finish(
            app,
            PassJournal.Finish(
                passId, nowMs(), source, report, summary, healthClass, credit,
                log = true, force = forceLog
            )
        )

        Log.i(TAG, summary)
        return when (result) {
            is PassJournal.FinishResult.Saved -> {
                lastPassUnsaved = false
                lastPassReport = report
                publish(app, passId, source, report, unsaved = false)
                finalized to report
            }
            // Same pass finalized twice (retrigger, recovery): the first commit stands and no
            // second credit or history line is written.
            is PassJournal.FinishResult.Duplicate -> {
                lastPassReport = report
                finalized to report
            }
            // Same id, different payload: the stored record wins, nothing changes.
            is PassJournal.FinishResult.Conflict -> {
                Log.w(TAG, "result conflicts with the stored record for #$passId")
                val conflicted = report.copy(saved = false)
                lastPassUnsaved = true
                lastPassReport = conflicted
                publish(app, passId, source, conflicted, unsaved = true)
                finalized to conflicted
            }
            is PassJournal.FinishResult.NotStarted -> {
                Log.w(TAG, "result not recorded (${(result as PassJournal.FinishResult.NotStarted).reason})")
                val unsavedReport = report.copy(saved = false)
                lastPassUnsaved = true
                lastPassReport = unsavedReport
                publish(app, passId, source, unsavedReport, unsaved = true)
                finalized to unsavedReport
            }
            is PassJournal.FinishResult.Rejected -> {
                Log.w(TAG, "result not saved (${(result as PassJournal.FinishResult.Rejected).reason})")
                val unsavedReport = report.copy(saved = false)
                lastPassUnsaved = true
                lastPassReport = unsavedReport
                publish(app, passId, source, unsavedReport, unsaved = true)
                finalized to unsavedReport
            }
            // The write may have landed but was not acknowledged: keep the caveat and publish
            // nothing — a re-read reconciles it by pass id, so a recovery post is not lost.
            is PassJournal.FinishResult.Indeterminate -> {
                Log.w(TAG, "result unconfirmed (${(result as PassJournal.FinishResult.Indeterminate).reason})")
                val unsavedReport = report.copy(saved = false)
                lastPassUnsaved = true
                lastPassReport = unsavedReport
                finalized to unsavedReport
            }
        }
    }

    private fun healthClassOf(report: Reporter.PassReport): PassJournal.HealthClass = when (report.kind) {
        Reporter.Kind.OK_HEALTHY -> PassJournal.HealthClass.HEALTHY
        Reporter.Kind.STATUS_UNKNOWN,
        Reporter.Kind.SUSPENSION_UNCONFIRMED,
        Reporter.Kind.SUBMITTED_INCONCLUSIVE -> PassJournal.HealthClass.UNKNOWN
        else -> PassJournal.HealthClass.WARNING
    }

    /**
     * Publish the alert for [passId], never out of order: an older completion arriving late
     * (recovery, duplicate) cannot relabel the state a newer pass already posted.
     */
    internal fun publish(app: Context, passId: Long, source: String, report: Reporter.PassReport, unsaved: Boolean) {
        // Never out of order: an older completion arriving late cannot relabel a newer state.
        // A passless (not-started) result is always its own, newest fact.
        if (passId > 0L && !unsaved && (PassJournal.alertPostedId(app) > passId ||
                passId < PassJournal.alertStateId(app))) {
            PassJournal.markPosted(app, passId)
            return
        }
        val body = if (unsaved) "${report.body} · Result not saved (storage unavailable)" else report.body
        if (report.action == Reporter.Action.CANCEL_AND_QUIET) Notifier.cancelAlert(app)
        else Notifier.alert(app, report.title, "$body · $source", openSettings = false)
        PassJournal.markPosted(app, passId)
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
        report: Reporter.PassReport,
        passId: Long = 0L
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
        return RingLog.line(nowMs(), source, whatQualified, detail.ifEmpty { null }, passId)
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
}