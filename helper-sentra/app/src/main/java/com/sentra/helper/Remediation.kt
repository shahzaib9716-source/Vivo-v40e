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

    /**
     * r56-B (RM8): the PASS whose newest result is not durably recorded (pass-scoped, not a
     * floating boolean). -1 = a pass with no durable identity; 0 = none. Cleared when the SAME
     * pass reconciles (its completion shows up in the journal) or a later pass records.
     */
    @Volatile
    var lastUnsavedPassId: Long = 0L
        private set

    /** r62-B (I6): the pass whose readable record has UNCONFIRMED durability (distinct from absent). */
    private var lastDurabilityUnconfirmedPassId: Long = 0L

    val lastPassUnsaved: Boolean get() = lastUnsavedPassId != 0L

    // Keep the id of an indeterminate write without declaring it lost. Only a
    // readable dashboard snapshot can settle this id against the journal.
    private var awaitingReadId = 0L
    internal val statusPassId: Long
        get() = synchronized(lock) { if (awaitingReadId > 0L) awaitingReadId else lastUnsavedPassId }

    /**
     * r57-B (D10): the console's ONE locked durability reconcile. Reads the pass-scoped
     * uncertainty and — only when THIS observation proves the very same pass recorded
     * ([matchingCompletedId]) — withdraws it, atomically with the read: another thread's pass
     * landing in between can neither lose its own fresh mark nor inherit the cleared one.
     * Returns the (still-unsaved?, pass id) pair the console renders.
     */
    fun unsavedFor(matchingCompletedId: Long?): Pair<Boolean, Long> {
        val r = unsavedStateFor(matchingCompletedId)
        return r.unsaved to r.id
    }

    /** r62-B (I6): the atomic unsaved + durability-unconfirmed resolution of ONE observation. */
    data class UnsavedResolution(
        val unsaved: Boolean,
        val id: Long,
        val durabilityUnconfirmed: Boolean
    )

    fun unsavedStateFor(matchingCompletedId: Long?): UnsavedResolution = synchronized(lock) {
        val id = statusPassId
        awaitingReadId = 0L
        val unconfirmed = id > 0L && lastDurabilityUnconfirmedPassId == id
        // A readable completion clears a certain-absence mark, never an unconfirmed durability
        // verdict: readability is not proof the durability barrier was confirmed.
        lastUnsavedPassId = if (id > 0L && matchingCompletedId == id && !unconfirmed) 0L else id
        if (lastUnsavedPassId == 0L) lastDurabilityUnconfirmedPassId = 0L
        UnsavedResolution(
            unsaved = lastUnsavedPassId != 0L,
            id = id,
            durabilityUnconfirmed = lastUnsavedPassId != 0L && lastDurabilityUnconfirmedPassId == id
        )
    }

    /** r56-B (RM8): clear the unsaved mark once the same pass is provably recorded. */
    fun clearUnsavedIfPass(id: Long) {
        synchronized(lock) {
            if (id > 0L && lastUnsavedPassId == id) lastUnsavedPassId = 0L
            if (id > 0L && lastDurabilityUnconfirmedPassId == id) lastDurabilityUnconfirmedPassId = 0L
            if (id > 0L && awaitingReadId == id) awaitingReadId = 0L
        }
    }

    /**
     * r58-B (E9): every write of the pass-scoped uncertainty goes through the ONE monitor the
     * console observation also holds, so a build can never sample the completion without the
     * mark that belongs to it (the lost-warning interleaving). Callers already run on the
     * single pass queue, so this orders against the reader only — it never serializes writers.
     */
    private fun markUnsaved(id: Long) {
        synchronized(lock) {
            awaitingReadId = 0L
            lastUnsavedPassId = id
            if (id != lastDurabilityUnconfirmedPassId) lastDurabilityUnconfirmedPassId = 0L
        }
    }

    /** r62-B (I6): mark a readable outcome whose durability barrier stayed unconfirmed. */
    private fun markDurabilityUnconfirmed(id: Long) {
        synchronized(lock) {
            awaitingReadId = 0L
            lastUnsavedPassId = id
            lastDurabilityUnconfirmedPassId = id
        }
    }

    /**
     * r56-B (RM10) test seam: when set, every ADMITTED pass parks on this latch before its
     * body — the queue can be observed occupied, and a second caller a real waiter. Null in
     * production; reset by [resetForTests].
     */
    @Volatile
    var passGate: java.util.concurrent.CountDownLatch? = null

    /** r61-D test seam: runs immediately after a durable START, before the pass body. */
    @Volatile
    var afterStartForTests: ((Context, Long) -> Unit)? = null

    /** Test seam: a new process starts with no in-memory report and no debounce carry-over. */
    fun resetForTests() {
        synchronized(lock) {
            lastPassReport = null
            lastUnsavedPassId = 0L
            lastDurabilityUnconfirmedPassId = 0L
            awaitingReadId = 0L
        }
        passGate = null
        afterStartForTests = null
        lastRunMono = 0L
        hasRun = false
        PassJournal.resetIdentityForTests()
    }

    /** r57-B (D10) test seam: plant a pass-scoped unsaved mark directly. */
    fun markUnsavedForTests(id: Long) {
        markUnsaved(id)
    }

    /**
     * r57-B (D12) → r58-B: drain the ordered pass queue — every queued unit (recovery, parked
     * pass, debounced caller) has fully finished before a fixture tears down. A timeout FAILS
     * the test instead of logging: a wedged queue used to let assertions run half-done.
     */
    fun drainForTests() {
        try {
            queue.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS)
        } catch (t: Throwable) {
            throw AssertionError("pass queue did not drain within 10s", t)
        }
    }

    /** Debounce: several triggers usually land together (settings write + state callback). */
    private const val MIN_GAP_MS = 1_500L

    private const val KEY_INTERRUPT_NOTED = "pass_interrupt_noted_id"   // mirror, owned by PassJournal

    internal val lock = Any()

    @Volatile
    private var lastRunMono = 0L

    /** r54-b: has any call been admitted in this process? 0 elapsed is not "just ran". */
    @Volatile
    private var hasRun = false

    /** One background thread, ordered FIFO: the whole pass and its publication are serialized. */
    private val queue: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "sentra-pass").apply { isDaemon = true }
    }

    /**
     * One repair pass, blocking the CALLING (background) thread until it — and its publication —
     * is finished. Safe to call from several triggers at once; the queue orders them.
     * @param source who called us — becomes the log's third column.
     * @return the distinct result of THIS call. [PassResult.Skipped] means only that the call
     *   was DEBOUNCED away; a blocked caller whose wait was interrupted gets
     *   [PassResult.Interrupted] (the pass itself may still complete and credit), never a
     *   "skipped" claim. Exceptions and unusable probes return honest outcomes+reports.
     * @param boot the boot surface: its output line is committed WITH the pass transaction.
     */
    fun run(context: Context, source: String, force: Boolean = false, boot: Boolean = false): PassResult =
        try {
            queue.submit(Callable { execute(context, source, force, boot) }).get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "pass wait interrupted ($source)")
            PassResult.Interrupted(source)
        } catch (e: ExecutionException) {
            PassResult.Failed(e.cause?.javaClass?.simpleName ?: "execution failed", null)
        }

    /** Distinct call results — a null can no longer mean both "debounced" and "interrupted". */
    sealed class PassResult {
        /**
         * r58-B (E8): null when the answer is a STORED record (duplicate/conflict) — the incoming
         * outcome no longer rides beside a report it did not produce.
         */
        data class Completed(val outcome: EnforceOutcome?, override val report: Reporter.PassReport) : PassResult()
        /** Debounced away: no pass ran, nothing changed. */
        object Skipped : PassResult()
        /** The caller stopped waiting; the queued pass may complete and credit on its own. */
        data class Interrupted(val source: String) : PassResult()
        /** The pass never got a confirmed START (zero mutations) or the call died. */
        data class Failed(val reason: String, override val report: Reporter.PassReport?) : PassResult()
        /**
         * r60-B (G11): the durable record could not be READ, so no saved/unsaved verdict
         * exists. Structurally distinct from [Completed] — incoming outcome claims are never
         * re-labelled "not saved" on an unreadable store.
         */
        data class Unavailable(val reason: String, override val report: Reporter.PassReport?) : PassResult()

        open val report: Reporter.PassReport? get() = null
    }

    /**
     * Non-blocking pass for the UI thread: enqueue, apply the debounce inside the queue, then
     * hand the result back on the main thread (or on the worker when no looper exists, e.g. in
     * JVM tests).
     *
     * r56-B (RM9): the DEFAULT is non-forced again — the debounce protects ordinary service/
     * watcher traffic (RM9a). Only callers that speak FOR the user (the manual repair button)
     * pass force = true explicitly.
     */
    fun request(context: Context, source: String, force: Boolean = false, boot: Boolean = false,
                done: (PassResult) -> Unit) {
        val app = context.applicationContext
        queue.execute {
            val result = try {
                execute(app, source, force, boot)
            } catch (t: Throwable) {
                Log.e(TAG, "pass crashed outside its own handling ($source)", t)
                PassResult.Failed(t.javaClass.simpleName, null)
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
     * r54-b: recovery is a QUEUED unit with an ordering claim, so it can neither interleave
     * with a pass nor overwrite a newer publication. Blocking: for background callers.
     */
    fun recover(context: Context) {
        val app = context.applicationContext
        try {
            queue.submit(Callable { recoverOn(app) }).get()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "recovery wait interrupted")
        } catch (e: ExecutionException) {
            Log.w(TAG, "recovery failed", e.cause ?: e)
        }
    }

    /** Non-blocking recovery for the main thread (activity/service startup). */
    fun recoverAsync(context: Context) {
        val app = context.applicationContext
        queue.execute { recoverOn(app) }
    }

    private fun recoverOn(app: Context) {
        try {
            PassJournal.reconcile(app, nowMs())
            val pending = PassJournal.pendingAlert(app) ?: return
            val report = Reporter.PassReport(
                action = runCatching { Reporter.Action.valueOf(pending.action) }
                    .getOrDefault(Reporter.Action.ALERT_ONLY),
                title = pending.title,
                body = pending.body,
                kind = runCatching { Reporter.Kind.valueOf(pending.kind) }
                    .getOrDefault(Reporter.Kind.OTHER),
                passId = pending.id
            )
            publish(app, pending.id, "recovery", report, unsaved = false)
        } catch (t: Throwable) {
            Log.w(TAG, "recovery failed", t)
        }
    }

    private fun execute(context: Context, source: String, force: Boolean, boot: Boolean): PassResult {
        val app = context.applicationContext
        val mono = Monotonic.now()
        synchronized(lock) {
            // A reset monotonic clock (reboot) reads as "long enough" — never as debounced.
            val gap = if (!hasRun || mono < lastRunMono) Long.MAX_VALUE else mono - lastRunMono
            if (!force && gap < MIN_GAP_MS) {
                Log.d(TAG, "debounced ($source)")
                return PassResult.Skipped
            }
            lastRunMono = mono
            hasRun = true
        }

        // r56-B (RM10) test seam: park HERE — admitted, still before the START — so a caller
        // queued behind this pass is a genuinely blocked waiter (interruptible for real).
        passGate?.let { gate -> runCatching { gate.await() } }

        // r54: the START is a PREREQUISITE. Identity, ordering and the START are reserved in one
        // journal transaction (which also reconciles a dead predecessor) before any side effect.
        val started = PassJournal.startPass(app, nowMs())
        if (started !is PassJournal.StartResult.Started) {
            val reason = (started as PassJournal.StartResult.Refused).reason
            Log.w(TAG, "pass not started ($reason)")
            return notStarted(app, source, reason, boot)
        }
        val passId = started.id
        PassJournal.markInFlight(app, passId)
        try {
            // r61-D test seam: inside the protected block so callback failure still cleans up.
            afterStartForTests?.invoke(app, passId)
            return pass(app, source, passId, boot)
        } finally {
            PassJournal.clearInFlight(app, passId)
        }
    }

    /** No confirmed START ⇒ zero mutations: the pass body never ran. */
    private fun notStarted(
        app: Context,
        source: String,
        reason: String,
        boot: Boolean
    ): PassResult {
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
        markUnsaved(-1L)                             // no durable identity to scope to
        lastPassReport = report
        // Nothing durable can carry this pass, so the boot line is a separate (unbound) entry —
        // the only case where boot output does not ride a pass transaction.
        if (boot) {
            PassJournal.appendUnbound(app, RingLog.line(nowMs(), source, "boot check not recorded", reason))
        }
        publish(app, 0L, source, report, unsaved = true)
        PassJournal.breakStableStreak(app)
        return PassResult.Failed(reason, report)
    }

    /** The pass body. Every exit goes through [deliver], so no path can skip finalization. */
    private fun pass(
        app: Context,
        source: String,
        passId: Long,
        boot: Boolean
    ): PassResult {

        // r54-b: mid-pass evidence is COLLECTED, never pushed: it is committed with the pass.
        val extra = mutableListOf<String>()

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
            extra += RingLog.line(nowMs(), source, unknown.verdict, unknown.blocked.first(), passId)
            // r15: FREEZE + carry this failure's own report — toast/boot render THESE words,
            // never a previous pass's success.
            val report = Reporter.freeze(unknown, null, passId)
            return deliver(app, passId, source, unknown, report, emptyList(), null, true, extra, boot)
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
            extra += RingLog.line(nowMs(), source, "PASS_EXCEPTION", t.javaClass.simpleName, passId)
            val crashed = EnforceOutcome(
                tier = Enforcer.tier(app),
                changed = emptyList(),
                blocked = listOf("repair pass crashed (${t.javaClass.simpleName})"),
                healthyAtStart = before.criticalHealthy,
                verified = false,
                postCheckUnknown = true
            )
            extra += RingLog.line(nowMs(), source, crashed.verdict, crashed.blocked.first(), passId)
            // r15: freeze + carry the crash's own report (same honesty rule as pre-pass).
            val report = Reporter.freeze(crashed, null, passId)
            return deliver(app, passId, source, crashed, report, emptyList(), null, true, extra, boot)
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
            extra += RingLog.line(nowMs(), source, "REVIVE",
                kicked ?: "attempted launch failed — ${Reviver.lastLaunchBlockReason ?: "unknown reason"}", passId)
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
            SelfHide.ensureVisible(app)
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
            extra += RingLog.line(nowMs(), source, "REVIVE",
                if (second != null) "net back — $second"
                else "net back — attempted launch failed — ${Reviver.lastLaunchBlockReason ?: "unknown reason"}", passId)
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
        // r56-A (RC1): the collected mid-pass evidence rides the NORMAL exit too — the old
        // call site dropped `extra` here, so probe/launch evidence vanished on every regular
        // completion instead of being committed with its own pass.
        return deliver(app, passId, source, finalized, passReport, harden, finalSnapshotOrAdjusted,
            boot = boot, extra = extra)
    }

    /**
     * P0-04: the ONE finalization path. Builds the summary, decides (transition-aware) whether
     * the line is recorded, commits the pass atomically, and only then publishes.
     *
     * A rejected commit keeps the current failure visible and returns the report flagged
     * [Reporter.PassReport.saved] = false — no credit, no "saved" claim.
     *
     * r56-A (RC1): the completion ([PassJournal.finish]) is the SOLE writer of pass-bound
     * history/boot lines — there is NO fallback append for the non-success branches (the old
     * independent appender persisted a boot line with no completion behind a selectively
     * rejected pass commit, and duplicated it after a lost read-back). Duplicate and conflict
     * payloads are never republished: the STORED record wins and [publish] is not re-invoked
     * for them. Uncertain commits are reconciled by id before anything is claimed.
     */
    private fun deliver(
        app: Context,
        passId: Long,
        source: String,
        finalized: EnforceOutcome,
        report: Reporter.PassReport,
        harden: List<String>,
        after: Health?,
        forceLog: Boolean = false,
        extra: List<String> = emptyList(),
        boot: Boolean = false
    ): PassResult {
        val summary = summarize(source, finalized, harden, after, report, passId)
        val healthClass = healthClassOf(report)
        val credit = report.action == Reporter.Action.BUMP_AND_ALERT
        val bootLine = if (boot) report.bootLine else null
        val result = PassJournal.finish(
            app,
            PassJournal.Finish(
                passId, nowMs(), source, report, summary, healthClass, credit,
                log = true, force = forceLog, extra = extra, bootLine = bootLine
            )
        )

        Log.i(TAG, summary)
        return when (result) {
            is PassJournal.FinishResult.Saved -> {
                markUnsaved(0L)                               // recorded; no uncertainty left
                lastPassReport = report
                publish(app, passId, source, report, unsaved = false)
                PassResult.Completed(finalized, report)
            }
            // Same pass finalized twice (retrigger, recovery): the FIRST record stands — its
            // stored payload, not this call's. Nothing is republished (the original alert, if
            // any, was published with the stored record; recovery re-posts undelivered alerts
            // from the journal, not from here).
            // r57-A (D7): when only ADOPTED legacy evidence exists for the id, the incoming
            // payload is NOT available as the record — the answer says so explicitly instead of
            // re-labeling the incoming report as the saved truth.
            is PassJournal.FinishResult.Duplicate -> {
                Log.i(TAG, "duplicate finalization of #$passId — the stored record stands")
                val storedReport = reportFromStored(result.completion, report, saved = true)
                markUnsaved(0L)                               // the record exists — reconcile done
                lastPassReport = storedReport
                PassResult.Completed(null, storedReport)
            }
            // Same id, different payload: the stored record wins, nothing changes, and the
            // incoming payload is never published as if it had been recorded.
            is PassJournal.FinishResult.Conflict -> {
                Log.w(TAG, "result conflicts with the stored record for #$passId")
                val conflicted = reportFromStored(result.completion, report, saved = false)
                markUnsaved(passId)
                lastPassReport = conflicted
                PassJournal.breakStableStreak(app)
                PassResult.Completed(null, conflicted)
            }
            is PassJournal.FinishResult.NotStarted -> {
                Log.w(TAG, "result not recorded (${(result as PassJournal.FinishResult.NotStarted).reason})")
                val unsavedReport = report.copy(saved = false)
                markUnsaved(passId)
                lastPassReport = unsavedReport
                PassJournal.breakStableStreak(app)
                publish(app, passId, source, unsavedReport, unsaved = true)
                PassResult.Completed(finalized, unsavedReport)
            }
            is PassJournal.FinishResult.Rejected -> {
                Log.w(TAG, "result not saved (${(result as PassJournal.FinishResult.Rejected).reason})")
                val unsavedReport = report.copy(saved = false)
                markUnsaved(passId)
                lastPassReport = unsavedReport
                PassJournal.breakStableStreak(app)
                publish(app, passId, source, unsavedReport, unsaved = true)
                PassResult.Completed(finalized, unsavedReport)
            }
            // The write may have landed but was not acknowledged: reconcile by id BEFORE
            // deciding what was recorded (r56-A RC1) — then keep the honest caveat and publish
            // nothing: a re-read/recovery carries the durable alert if the write did land.
            // r56-B (RM8): when the reconcile FINDS THIS PASS durably recorded, the uncertainty
            // is cleared (saved = true, unsaved mark withdrawn) — "not saved" may only be
            // claimed while the matching completion is genuinely absent.
            is PassJournal.FinishResult.Indeterminate -> {
                // r59-B (F10): reconcile against STORED identity AND comparable payload.
                // r61-A (H2): the typed cause rides the reconcile — an unconfirmed durability
                // barrier never becomes a saved verdict merely because the bytes are readable.
                val reconcile = PassJournal.reconcileRecorded(app, passId, report, result.cause)
                val log = when (reconcile) {
                    is PassJournal.StoredReconcile.Match -> "found durable (stored payload matches)"
                    is PassJournal.StoredReconcile.Stored -> "found durable (stored payload differs)"
                    is PassJournal.StoredReconcile.EvidenceOnly -> "found durable (payload unavailable)"
                    is PassJournal.StoredReconcile.Absent -> "still unrecorded (no matching id)"
                    is PassJournal.StoredReconcile.Unconfirmed -> "durability unconfirmed (${reconcile.reason})"
                    PassJournal.StoredReconcile.Unavailable -> "save status unknown (unreadable)"
                }
                Log.w(TAG, "result unconfirmed (${result.reason}, ${result.cause}); reconcile by id: $log")
                val outReport = when (reconcile) {
                    is PassJournal.StoredReconcile.Match ->
                        reportFromStored(reconcile.completion, report, saved = true)
                    is PassJournal.StoredReconcile.Stored ->
                        reportFromStored(reconcile.completion, report, saved = true)
                    is PassJournal.StoredReconcile.EvidenceOnly ->
                        reportFromStored(null, report, saved = true)
                    is PassJournal.StoredReconcile.Absent -> report.copy(saved = false)
                    is PassJournal.StoredReconcile.Unconfirmed -> reportFromStored(
                        reconcile.completion, report, saved = false
                    ).copy(durabilityUnconfirmed = true)
                    PassJournal.StoredReconcile.Unavailable -> {
                        synchronized(lock) {
                            lastUnsavedPassId = 0L
                            lastDurabilityUnconfirmedPassId = 0L
                            awaitingReadId = passId
                            lastPassReport = null
                        }
                        PassJournal.breakStableStreak(app)
                        return PassResult.Unavailable(
                            "pass #$passId: its durable record could not be read", null
                        )
                    }
                }
                if (reconcile is PassJournal.StoredReconcile.Unconfirmed) {
                    markDurabilityUnconfirmed(passId)
                    PassJournal.breakStableStreak(app)
                    lastPassReport = outReport
                    publish(app, passId, source, outReport, unsaved = true,
                        durabilityUnconfirmed = true)
                    return PassResult.Completed(null, outReport)
                }
                markUnsaved(if (outReport.saved) 0L else passId)
                if (!outReport.saved) PassJournal.breakStableStreak(app)
                lastPassReport = outReport
                PassResult.Completed(if (outReport.saved) null else finalized, outReport)
            }
        }
    }

    /**
     * The report of a duplicate/conflict branch: rebuilt from the STORED completion where one
     * exists (the record — including its kind/title/body — is what stands), falling back to an
     * explicit "payload unavailable" report when the id carries only adopted legacy evidence.
     *
     * r57-A (D7): a duplicate never carries the INCOMING claims. The stored completion has no
     * counts, facts, qualification or boot output of its own, so none of the incoming call's
     * may survive — only what the record proves (kind/action/title/body). An older finalized id
     * (whose stored completion slot was already superseded by a newer record) or an
     * adopted-legacy id answers with the explicit unavailable wording, never with the incoming
     * FIXED_VERIFIED text flagged saved.
     */
    internal fun reportFromStored(
        stored: PassJournal.Completion?,
        incoming: Reporter.PassReport,
        saved: Boolean
    ): Reporter.PassReport {
        val kind = stored?.let { runCatching { Reporter.Kind.valueOf(it.kind) }.getOrNull() }
        val action = stored?.let { runCatching { Reporter.Action.valueOf(it.action) }.getOrNull() }
        // r58-B (E8): a record whose typed enum cannot be parsed is not usable evidence either —
        // it answers with the same explicit unavailable report instead of borrowing the incoming
        // outcome beside stored text the caller cannot classify.
        if (stored == null || kind == null || action == null) return Reporter.PassReport(
            action = Reporter.Action.ALERT_ONLY,
            kind = Reporter.Kind.OTHER,
            title = "Pinardin — earlier pass already recorded",
            body = if (incoming.passId > 0L)
                "Pass #${incoming.passId} was finalized before this result arrived; the original report text is not available."
            else "An earlier pass is already on record; the original report text is not available.",
            passId = incoming.passId,
            saved = saved
        )
        // r58-B (E8): rebuilt from the record FIELD BY FIELD — `incoming.copy` kept the incoming
        // outcome's title-length claims and its identity. The stored record carries none of the
        // counts/facts/qualification/boot output, so an empty value is the honest one.
        return Reporter.PassReport(
            action = action,
            kind = kind,
            title = stored.title,
            body = stored.body,
            passId = stored.id,
            saved = saved
        )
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
     * (recovery, duplicate, unsaved replay) cannot relabel the state a newer pass already
     * published. The ordering check AND the attempt record happen inside the journal lock.
     *
     * r56-A (RC2): publication authorization is MANDATORY — only [PassJournal.DeliveryClaim.Publish]
     * may reach the notifier. An unconfirmed/unreadable claim authorizes nothing (the old code
     * fell through, so a stale pass published over a newer one, a rejected claim commit drove
     * eight dispatches with the durable attempt count still 1, and the notifier was reached
     * with delivery state NONE); the call returns with an explicit unconfirmed diagnostic and
     * the shared alert is never replaced.
     */
    /** r61-B (H6): the publication fence serializes claim/handoff/ack across publishers. */
    private val handoffFence = Any()

    internal fun publish(
        app: Context,
        passId: Long,
        source: String,
        report: Reporter.PassReport,
        unsaved: Boolean,
        durabilityUnconfirmed: Boolean = false
    ) {
        val ticket = synchronized(handoffFence) {
            PassJournal.beginDeliveryTicket(app, passId, unsaved, durabilityUnconfirmed)
        }
        val attempt: Int
        val diagnostic: PassJournal.DiagnosticStamp?
        when (ticket) {
            is PassJournal.DeliveryTicket.Publish -> {
                attempt = ticket.attempt
                diagnostic = ticket.diagnostic
            }
            is PassJournal.DeliveryTicket.Skip -> {
                Log.i(TAG, "publication skipped (#$passId ${ticket.reason})")
                return
            }
            // No durable claim ⇒ no dispatch and no state rewrite; say so and stand down.
            is PassJournal.DeliveryTicket.Indeterminate -> {
                Log.w(TAG, "publication unconfirmed (#$passId ${ticket.reason}) — not dispatched")
                return
            }
            is PassJournal.DeliveryTicket.Unreadable -> {
                Log.w(TAG, "publication unverified (#$passId ${ticket.reason}) — not dispatched")
                return
            }
        }
        val body = buildString {
            append(report.body)
            if (durabilityUnconfirmed) {
                append(" · Result durability unconfirmed (storage durability barrier failed)")
            } else if (unsaved) {
                append(" · Result not saved (storage unavailable)")
            }
            append(" · ").append(source)
        }
        // r54-b/M11: a quiet pass with no accepted submission does not CANCEL anything — the
        // cancel call itself can fail and would hide the failure behind a quiet action.
        val cancels = report.action == Reporter.Action.CANCEL_AND_QUIET &&
            !unsaved && !durabilityUnconfirmed
        if (!cancels) {
            Notifier.alertFenced(app, report.title, body, openSettings = false) { handoff ->
                synchronized(handoffFence) {
                    // Revalidate the exact attempt AFTER the claim and BEFORE the platform
                    // handoff: a newer claim/attempt that completed while this publisher was
                    // paused owns the slot, and a stale diagnostic cannot overwrite it.
                    if (!PassJournal.deliveryStillAuthorized(app, passId, attempt, diagnostic)) null
                    else {
                        val state = handoff()
                        PassJournal.completeDelivery(app, passId, journalState(state), attempt)
                        state
                    }
                }
            }
        } else {
            synchronized(handoffFence) {
                if (PassJournal.deliveryStillAuthorized(app, passId, attempt, diagnostic)) {
                    val state = Notifier.cancelAlert(app)
                    PassJournal.completeDelivery(app, passId, journalState(state), attempt)
                }
            }
        }
    }

    private fun journalState(d: Notifier.Delivery): PassJournal.DeliveryState = when (d) {
        Notifier.Delivery.ACCEPTED -> PassJournal.DeliveryState.ACCEPTED
        Notifier.Delivery.UNCONFIRMED -> PassJournal.DeliveryState.UNCONFIRMED
        Notifier.Delivery.FAILED -> PassJournal.DeliveryState.FAILED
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