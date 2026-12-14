package com.sentra.helper

import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * r54-b (review 52 M5/M6/M9/M10): one ordering authority for publication and recovery, honest
 * delivery states, journal-owned history/boot output, throttle anchor rules and a single
 * dashboard snapshot.
 *
 * Every assertion here failed (or was impossible) before r54-b:
 *  - boot output was appended by a separate writer AFTER the pass and ignored `saved=false`,
 *  - history could be unreadable yet the pass was still reported Saved and credited,
 *  - a paused recovery of an older pass could relabel a newer publication,
 *  - a suppressed pass still advanced the log anchor, so the next real line was swallowed,
 *  - "posted" was recorded even when no notification manager existed, and a rejected
 *    posted-marker write retried the same alert forever,
 *  - the dashboard read its metadata and its completion in two separate steps.
 */
class JournalOrderingTest {

    private val mono = AtomicLong(1_000L)

    @Before
    fun setUp() {
        Settings.Secure.reset()
        Settings.Secure.masterRow = 1                     // healthy: a quiet, cheap pass
        Monotonic.source = { mono.get() }
        Notifier.resetPublicationForTests()
        Remediation.resetForTests()
    }

    @After
    fun tearDown() {
        Monotonic.source = { 0L }
        Settings.Secure.reset()
    }

    private fun ctx() = android.content.Context().apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun seed(c: android.content.Context, vararg lines: String) {
        c.journal.data[PassJournal.KEY_BLOB] = (listOf("1") + lines).joinToString("\n")
        PassJournal.resetProcessForTests()
    }

    private fun bootLines(c: android.content.Context): List<String> =
        EventLog.list(c).filter { it.contains("boot") && !it.contains("· #") }

    private fun request(
        c: android.content.Context,
        id: Long,
        source: String,
        kind: Reporter.Kind = Reporter.Kind.FIXED_VERIFIED
    ): PassJournal.Finish {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(c),
            changed = listOf("accessibility master ON"),
            blocked = emptyList(),
            healthyAtStart = false
        )
        val report = Reporter.freeze(outcome, null, id)
            .copy(kind = kind, action = Reporter.Action.BUMP_AND_ALERT, title = "Pinardin $kind")
        return PassJournal.Finish(
            id = id,
            completedMs = 1_700_000_000_000L + id,
            source = source,
            report = report,
            line = RingLog.line(mono.get(), source, kind.name, null, id),
            healthClass = if (kind == Reporter.Kind.OK_HEALTHY) PassJournal.HealthClass.HEALTHY
            else PassJournal.HealthClass.WARNING,
            creditEligible = kind != Reporter.Kind.OK_HEALTHY,
            log = true
        )
    }

    /* ------------------------------------------------------------------ M5: boot output */

    @Test
    fun `the boot line is written by the pass transaction, not by a second writer`() {
        val c = ctx()

        val result = Remediation.run(c, "boot:TEST", force = true, boot = true)

        assertTrue("a healthy boot pass completes: $result", result is Remediation.PassResult.Completed)
        val frozen = (result as Remediation.PassResult.Completed).report.bootLine
        val lines = bootLines(c)
        assertEquals("exactly one boot line: $lines", 1, lines.size)
        assertEquals("the line is the pass's own frozen boot text", frozen, lines.single())
        assertEquals("and it is the newest line the pass wrote", 0, EventLog.list(c).indexOf(lines.single()))
    }

    @Test
    fun `a rejected pass commit records neither its boot line nor a completion`() {
        val c = ctx()
        // r56-B (RM10): the fault is SELECTIVE — only the completion commit (whose record
        // carries KEY_DONE_ID) dies. Earlier and later writes survive, so the fixture really
        // isolates "the completion could not land" instead of switching storage off entirely.
        c.journal.failWriteForKeys = setOf(PassJournal.KEY_DONE_ID)

        val result = Remediation.run(c, "boot:TEST", force = true, boot = true)

        assertTrue("a rejected commit is still a completed attempt: $result",
            result is Remediation.PassResult.Completed)
        assertTrue(PassJournal.readCompletion(c) is PassJournal.Read.Absent)
        assertEquals("no boot line may outlive the completion it describes", 0, bootLines(c).size)
        assertFalse((result as Remediation.PassResult.Completed).report.saved)
        assertTrue("the START survived the completion rejection",
            PassJournal.readStart(c) is PassJournal.Read.Present)

        // The fault was real, not a storage blackout: once cleared, the next boot pass
        // records normally — including its pass-owned boot line.
        c.journal.failWriteForKeys = emptySet()
        mono.addAndGet(2_000L)
        val next = Remediation.run(c, "boot:TEST-2", force = true, boot = true)
        assertTrue("storage recovered ⇒ the retry completes: $next",
            next is Remediation.PassResult.Completed && next.report.saved)
        assertEquals("exactly the retry's boot line", 1, bootLines(c).size)
    }

    @Test
    fun `unreadable history is never credited`() {
        val c = ctx()
        // historyKnown=0 with a readable finish elsewhere: the record can be written but the
        // history it should carry cannot be trusted.
        seed(c, "boot=1", "seq=0", "last=1000001", "schema=1", "legacy=", "legacyKnown=1",
            "count=3", "countEver=1", "dedup=1", "fin=", "noted=0", "alertPosted=0",
            "delivery=0:NONE:0", "lastRunMs=0", "creditId=0", "logMono=0",
            "pending=1000002:1", "historyKnown=0", "history=")
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "3"

        val res = PassJournal.finish(c, request(c, 1000002, "unreadable-history"))

        assertTrue("credit without a durable history record is a lie: $res",
            res is PassJournal.FinishResult.Indeterminate)
        assertEquals("the confirmed total does not move", 3, PassJournal.state(c).fixCount)
        assertTrue(PassJournal.readCompletion(c) is PassJournal.Read.Absent)
    }

    /* ------------------------------------------------------- M6: ordering / delivery states */

    @Test
    fun `a paused recovery of an older pass cannot replace a newer publication`() {
        val c = ctx()
        val older = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, older, "older")) is PassJournal.FinishResult.Saved)

        // r56-B (RM10): the paused recovery is a REAL interleaving now. The recovery claims
        // #older (the newest pass at claim time), PARKS at notifier entry — and only while it
        // sits there does a newer pass complete, claim and publish.
        val atEntry = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val firstIn = AtomicBoolean(true)
        val entryState = arrayOfNulls<String>(1)
        Notifier.onEntry = {
            if (firstIn.compareAndSet(true, false)) {
                // RM10: the durable delivery state AT notifier entry — the claim went first.
                val d = PassJournal.delivery(c)
                entryState[0] = "${d.id}:${d.state.name}:${d.attempts}"
                atEntry.countDown()
                resume.await()
            }
        }
        val recovery = Thread {
            Remediation.publish(c, older, "recovery", request(c, older, "recovery").report, unsaved = false)
        }.apply { start() }
        assertTrue("the recovery never reached the notifier", atEntry.await(10, TimeUnit.SECONDS))

        val newer = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, newer, "newer")) is PassJournal.FinishResult.Saved)
        Remediation.publish(c, newer, "newer", request(c, newer, "newer").report, unsaved = false)

        resume.countDown()
        recovery.join(10_000)
        assertFalse("the paused recovery finished", recovery.isAlive)
        Notifier.onEntry = null

        assertEquals("at notifier entry the attempt was durably recorded first: ${entryState[0]}",
            "$older:ATTEMPTED:1", entryState[0])
        assertEquals("the alert slot still belongs to the newer pass", newer, PassJournal.alertStateId(c))
        assertEquals("the paused (older, failed) completion must not relabel the newer claim: ${PassJournal.delivery(c)}",
            newer, PassJournal.delivery(c).id)
    }

    @Test
    fun `an unsaved older publication also obeys the ordering guard`() {
        val c = ctx()
        val older = PassJournal.nextId(c)
        val newer = PassJournal.nextId(c)
        Remediation.publish(c, newer, "newer", request(c, newer, "newer").report, unsaved = false)
        Notifier.resetPublicationForTests()

        // The unsaved path used to bypass the guard entirely and relabel the state.
        Remediation.publish(c, older, "older", request(c, older, "older").report, unsaved = true)

        assertNull(Notifier.lastAttemptedAlert)
        assertEquals(newer, PassJournal.delivery(c).id)
    }

    @Test
    fun `a one-shot read fault cannot let an older pass replace a newer one`() {
        val c = ctx()
        val older = PassJournal.nextId(c)
        val newer = PassJournal.nextId(c)
        Remediation.publish(c, newer, "newer", request(c, newer, "newer").report, unsaved = false)
        Notifier.resetPublicationForTests()

        // r56-B (RM10): the fault must be REAL and CONSUMED. A warm confirmed cache bypasses
        // storage entirely — the fault would stay armed forever and the guard's retry-once
        // contract would go untested. Cool the journal first, then arm exactly one read fault.
        PassJournal.resetProcessForTests()
        val readsBefore = c.journal.reads
        c.journal.failNextReadOnce = true
        Remediation.publish(c, older, "older", request(c, older, "older").report, unsaved = false)

        assertFalse("the one-shot fault really fired and was consumed", c.journal.failNextReadOnce)
        assertTrue("the guard read storage (fault + retry), not its cache: ${c.journal.reads - readsBefore}",
            c.journal.reads - readsBefore >= 2)
        assertNull("the retried read still sees the newer pass", Notifier.lastAttemptedAlert)
        assertEquals(newer, PassJournal.delivery(c).id)
    }

    @Test
    fun `the attempt is durable before the platform call`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, id, "attempt")) is PassJournal.FinishResult.Saved)

        assertEquals(PassJournal.DeliveryClaim.Publish, PassJournal.beginDelivery(c, id))
        // A crash right here must not look delivered: the claim is already on disk.
        val pending = PassJournal.delivery(c)
        assertEquals(PassJournal.DeliveryState.ATTEMPTED, pending.state)
        assertEquals(1, pending.attempts)
        assertEquals(0L, PassJournal.alertPostedId(c))
        // r56-B (RM10): a REAL assertion instead of the old takeIf { false } mask — an
        // attempted-but-unposted alert IS recoverable.
        assertNotNull("nothing is recoverable for an unposted alert", PassJournal.pendingAlert(c))

        // And the platform call sees exactly that durable state at notifier entry.
        val entryStates = mutableListOf<PassJournal.Delivery>()
        Notifier.onEntry = { synchronized(entryStates) { entryStates += PassJournal.delivery(c) } }
        Remediation.publish(c, id, "attempt", request(c, id, "attempt").report, unsaved = false)
        Notifier.onEntry = null
        assertEquals("the notifier entered with the durable ATTEMPTED record: $entryStates",
            1, entryStates.size)
        assertEquals(id, entryStates[0].id)
        assertEquals(PassJournal.DeliveryState.ATTEMPTED, entryStates[0].state)
    }

    @Test
    fun `a rejected posted-marker write stops retrying after the cap`() {
        val c = ctx()
        // r56-B (RM10), r57-B (D12): the platform genuinely ACCEPTS every post (the manager's
        // post count moves — asserted below); what keeps failing is the posted-marker commit
        // after each call (alternate writes: the attempt claim lands, its confirmation never
        // does). The rejected acknowledgement op is completeDelivery(ACCEPTED) — the marker
        // never persists and the posted count keeps climbing while the cap holds the loop.
        val nm = android.app.NotificationManager()
        c.notifications = nm
        Notifier.postHook = { _, _, _ ->
            nm.notify(Notifier.ALERT_ID, null)
            Notifier.Delivery.ACCEPTED
        }
        val id = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, id, "retry")) is PassJournal.FinishResult.Saved)

        c.journal.failAlternateWritesFrom = c.journal.writes + 1
        repeat(PassJournal.MAX_DELIVERY_ATTEMPTS + 2) { Remediation.recover(c) }

        assertEquals("the cap counts the DURABLE attempt claims, unconfirmed posts included",
            PassJournal.MAX_DELIVERY_ATTEMPTS, PassJournal.delivery(c).attempts)
        assertEquals("every accepted post really reached the platform",
            PassJournal.MAX_DELIVERY_ATTEMPTS, nm.posted)
        assertEquals("a posted marker that never persisted is never claimed posted",
            0L, PassJournal.alertPostedId(c))
        assertNull("exhausted — no further repost", PassJournal.pendingAlert(c))
    }

    /* ---------------------------------------------------------------- M9: throttle anchor */

    @Test
    fun `a suppressed pass does not advance the log anchor`() {
        val c = ctx()
        mono.addAndGet(2_000L)
        assertTrue(Remediation.run(c, "first") is Remediation.PassResult.Completed)
        assertEquals(1, EventLog.list(c).size)

        // Five quiet passes over 50 s: the anchor stays at the first line, so nothing logs.
        repeat(5) {
            mono.addAndGet(10_000L)
            Remediation.run(c, "quiet-$it")
        }
        assertEquals("suppressed passes write no line", 1, EventLog.list(c).size)

        // The next pass is past the 60 s window measured from the LOGGED line (with the bug the
        // anchor had been dragged along by every suppression and nothing ever logged).
        mono.addAndGet(10_000L)
        Remediation.run(c, "after-window")
        assertTrue("the pass after the window logs: ${EventLog.list(c)}",
            EventLog.list(c).any { it.contains("after-window") })

        // …and the anchor moved to THAT line: the following quiet passes are suppressed again.
        val logged = EventLog.list(c).size
        repeat(3) {
            mono.addAndGet(10_000L)
            Remediation.run(c, "quiet2-$it")
        }
        assertEquals("the anchor is the persisted line, not the last invocation", logged, EventLog.list(c).size)
    }

    @Test
    fun `an interruption breaks the stable streak`() {
        val c = ctx()
        mono.addAndGet(2_000L)
        Remediation.run(c, "first")
        assertEquals(1, EventLog.list(c).size)

        // An interrupted check (START without completion) is not a stable delivery.
        mono.addAndGet(2_000L)
        assertTrue(PassJournal.startPass(c, mono.get()) is PassJournal.StartResult.Started)
        // A dying process: the START stays uncompleted and is no longer "in flight".
        PassJournal.resetProcessForTests()
        assertTrue(PassJournal.reconcile(c, mono.get()))

        mono.addAndGet(2_000L)
        Remediation.run(c, "after-interruption")

        assertTrue("the recovery line must survive the throttle: ${EventLog.list(c)}",
            EventLog.list(c).any { it.contains("after-interruption") })
        // the interruption line stays as its own evidence
        assertTrue(EventLog.list(c).any { it.contains("INTERRUPTED") })
    }

    @Test
    fun `an unsaved pass breaks the stable streak`() {
        val c = ctx()
        mono.addAndGet(2_000L)
        Remediation.run(c, "first")
        val lines = EventLog.list(c).size

        // A rejected commit: the pass produced a result the store never took.
        c.journal.failWriteForKeys = setOf(PassJournal.KEY_DONE_ID)
        mono.addAndGet(2_000L)
        Remediation.run(c, "unsaved")
        c.journal.failWriteForKeys = emptySet()

        mono.addAndGet(2_000L)
        Remediation.run(c, "after-unsaved")

        assertTrue("an unrecorded result must not be throttled away: ${EventLog.list(c)}",
            EventLog.list(c).size > lines)
    }

    /* ------------------------------------------------------------- M10: dashboard snapshot */

    @Test
    fun `the dashboard takes one consistent snapshot`() {
        val c = ctx()
        mono.addAndGet(2_000L)
        Remediation.run(c, "first")

        val dash = PassJournal.dashboard(c)

        val completion = dash.completed
        assertNotNull(completion)
        assertEquals("the count and the stamp come from the same record",
            completion!!.completedMs, dash.lastRunMs)
        assertEquals("and the rendered line carries that record's own source",
            "first", completion.source)
        assertTrue(dash.completionState == EventLog.FieldState.PRESENT)
    }

    @Test
    fun `a dashboard snapshot survives a pass landing right after it`() {
        val c = ctx()
        mono.addAndGet(2_000L)
        Remediation.run(c, "first")
        val dash = PassJournal.dashboard(c)

        // A newer pass lands after the snapshot was taken: the snapshot must not change.
        Settings.Secure.masterRow = 0
        mono.addAndGet(2_000L)
        Remediation.run(c, "second")

        assertEquals("first", dash.completed!!.source)
        assertEquals("second", PassJournal.dashboard(c).completed!!.source)
    }

    /* --------------------------------------------------------------- M10: distinct results */

    @Test
    fun `skipped, interrupted, failed and completed are distinct results`() {
        val c = ctx()
        mono.addAndGet(2_000L)
        val first = Remediation.run(c, "first")
        assertTrue(first is Remediation.PassResult.Completed)

        val skipped = Remediation.run(c, "debounced")
        assertEquals(Remediation.PassResult.Skipped, skipped)

        // r56-B (RM10), r57-B (D12): a REAL interrupted waiter and a REAL parked pass,
        // IDENTIFIED INDEPENDENTLY: each thread's own returned result is captured, so the
        // parked pass's Completed can never be confused with (or read as) the waiter's
        // Interrupted — and the queue drains before any teardown/assertion.
        val gate = CountDownLatch(1)
        Remediation.passGate = gate
        val parkedResult = arrayOfNulls<Remediation.PassResult>(1)
        val parked = Thread { parkedResult[0] = Remediation.run(c, "parked", force = true) }
        parked.start()
        awaitState(parked, Thread.State.WAITING)          // admitted, parked before its START
        val waiterResult = arrayOfNulls<Remediation.PassResult>(1)
        val waiter = Thread {
            waiterResult[0] = Remediation.run(c, "waiter", force = true)
        }
        waiter.start()
        awaitState(waiter, Thread.State.WAITING, Thread.State.TIMED_WAITING) // queued in .get()
        waiter.interrupt()
        waiter.join(10_000)
        gate.countDown()
        parked.join(10_000)
        Remediation.drainForTests()
        Remediation.passGate = null

        val wr = waiterResult[0]
        assertTrue("a genuinely interrupted waiter is Interrupted: $wr", wr is Remediation.PassResult.Interrupted)
        assertEquals("waiter", (wr as Remediation.PassResult.Interrupted).source)
        val pr = parkedResult[0]
        assertTrue("the parked pass itself completed: $pr", pr is Remediation.PassResult.Completed)
        assertTrue("and its own report is the saved one",
            (pr as Remediation.PassResult.Completed).report.saved)
        // The two results are INDEPENDENT objects with independent identities: nothing of the
        // parked pass leaked into the waiter's answer (nor vice versa).
        assertNotEquals(pr, wr)
        // Drain semantics: the interrupted waiter LEFT ITS CALLABLE QUEUED — after the drain
        // it has legitimately run too (r56-B RM10), and no in-flight uncertainty remains.
        assertFalse("a drained queue settles all durability marks", Remediation.lastPassUnsaved)

        // Not started (no durable START) is a FAILED pass, not a completed one and not a skip.
        c.journal.failWriteForKeys = setOf(PassJournal.KEY_START_ID)
        val failed = Remediation.run(c, "nostart", force = true)
        assertTrue("a refused START is failed: $failed", failed is Remediation.PassResult.Failed)
        assertNotNull("a failed pass still has words to show", failed.report)
    }

    /** r56-B: wait (bounded) for a thread to park in one of the given states. */
    private fun awaitState(t: Thread, vararg states: Thread.State) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (System.nanoTime() < deadline) {
            if (t.state in states) return
            Thread.sleep(20)
        }
        fail("thread ${t.name} never reached $states (now: ${t.state})")
    }

    /* ----------------------------------------------------- RM9 remainder (r56-B) */

    @Test
    fun `an ordinary service request stays debounced (non-forced)`() {
        val c = ctx()
        // RM9a: Remediation.request defaulted to force=true, which silenced the debounce for
        // every ordinary watcher/service trigger. The default is non-forced again.
        val results = mutableListOf<Remediation.PassResult>()
        val done = CountDownLatch(2)
        Remediation.request(c, "service-one") { synchronized(results) { results += it }; done.countDown() }
        Remediation.request(c, "service-two") { synchronized(results) { results += it }; done.countDown() }
        assertTrue("both calls returned", done.await(10, TimeUnit.SECONDS))
        assertTrue("the first request runs: ${results[0]}", results[0] is Remediation.PassResult.Completed)
        assertEquals("the second request is debounced away, not forced through",
            Remediation.PassResult.Skipped, results[1])
    }

    @Test
    fun `an unstartable check persists its streak break across a process reset`() {
        val c = ctx()
        mono.addAndGet(2_000L)
        assertTrue(Remediation.run(c, "anchor") is Remediation.PassResult.Completed)
        val anchored = EventLog.list(c).size

        // RM9b, real consumer chain: the START cannot be reserved (selective, later-writable
        // fault — not a storage blackout), the pass reports failed/unsaved, and it is DELIVER
        // itself that calls the durable breakStableStreak(app).
        c.journal.failWriteForKeys = setOf(PassJournal.KEY_START_ID, PassJournal.KEY_START_MS)
        mono.addAndGet(2_000L)
        val failed = Remediation.run(c, "unstartable", force = true)
        assertTrue("a refused START is a failed pass: $failed", failed is Remediation.PassResult.Failed)
        assertFalse((failed as Remediation.PassResult.Failed).report!!.saved)
        assertTrue(Remediation.lastPassUnsaved)
        c.journal.failWriteForKeys = emptySet()

        PassJournal.resetProcessForTests()                      // every in-process flag dies
        mono.addAndGet(10_000L)                                 // inside the throttle window
        assertTrue("the persisted break survives the process reset (RM9)",
            PassJournal.shouldLog(c, PassJournal.HealthClass.HEALTHY))

        // Consumed by the next recorded line; the steady-state throttle holds afterwards.
        Settings.Secure.masterRow = 1
        mono.addAndGet(2_000L)
        Remediation.run(c, "recovery", force = true)
        assertTrue("the recovery line landed: ${EventLog.list(c)}", EventLog.list(c).size > anchored)
        val afterRecovery = EventLog.list(c).size
        mono.addAndGet(5_000L)
        Remediation.run(c, "steady2", force = true)
        assertEquals("once THIS process has recorded, the throttle anchors again (r57-B D11)",
            afterRecovery, EventLog.list(c).size)

        // r57-B (D11): a bare process restart can no longer keep the window silent — what
        // happened between the durable anchor and now is unprovable, so the FIRST healthy
        // decision of the new process is recorded. (Previously: assertFalse.)
        PassJournal.resetProcessForTests()
        mono.addAndGet(10_000L)
        assertTrue("conservative first record after restart",
            PassJournal.shouldLog(c, PassJournal.HealthClass.HEALTHY))
    }
}
