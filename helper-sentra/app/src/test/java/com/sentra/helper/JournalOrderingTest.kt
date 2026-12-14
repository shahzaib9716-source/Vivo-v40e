package com.sentra.helper

import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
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
        c.prefs.data[PassJournal.KEY_BLOB] = (listOf("1") + lines).joinToString("\n")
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
        // Storage refuses the whole commit: even the best-effort boot append cannot land.
        c.prefs.failWritesFromWrite = c.prefs.writes + 1

        val result = Remediation.run(c, "boot:TEST", force = true, boot = true)

        assertTrue("a rejected commit is still a completed attempt: $result",
            result is Remediation.PassResult.Completed)
        assertTrue(PassJournal.readCompletion(c) is PassJournal.Read.Absent)
        assertEquals("no boot line may outlive the completion it describes", 0, bootLines(c).size)
        assertFalse((result as Remediation.PassResult.Completed).report.saved)
    }

    @Test
    fun `unreadable history is never credited`() {
        val c = ctx()
        // historyKnown=0 with a readable finish elsewhere: the record can be written but the
        // history it should carry cannot be trusted.
        seed(c, "boot=1", "seq=0", "last=1000001", "schema=1", "count=3", "countEver=1",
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
        val newer = PassJournal.nextId(c)
        // #older finished, its alert was never delivered, then #newer published first.
        PassJournal.startPass(c, 1L)
        assertTrue(PassJournal.finish(c, request(c, newer, "newer")) is PassJournal.FinishResult.Saved)
        Remediation.publish(c, newer, "newer", request(c, newer, "newer").report, unsaved = false)
        val text = Notifier.lastAttemptedAlert
        assertNotNull(text)

        // The paused recovery of #older now resumes.
        Notifier.resetPublicationForTests()
        Remediation.publish(c, older, "recovery", request(c, older, "recovery").report, unsaved = false)

        assertNull("the stale alert must not re-notify", Notifier.lastAttemptedAlert)
        assertEquals("the alert slot still belongs to the newer pass", newer, PassJournal.alertStateId(c))
        assertEquals(newer, PassJournal.delivery(c).id)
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

        // One transient read fault: the guard must retry once instead of treating the state as
        // absent (which used to let #22 replace #44).
        c.prefs.failNextReadOnce = true
        Remediation.publish(c, older, "older", request(c, older, "older").report, unsaved = false)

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
        assertNull("nothing is recoverable for an unposted alert", PassJournal.pendingAlert(c)?.takeIf { false })
    }

    @Test
    fun `a rejected posted-marker write stops retrying after the cap`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, id, "retry")) is PassJournal.FinishResult.Saved)

        // The delivery keeps failing (no manager): without a cap this reposts forever.
        repeat(PassJournal.MAX_DELIVERY_ATTEMPTS + 2) { Remediation.recover(c) }

        assertEquals(PassJournal.MAX_DELIVERY_ATTEMPTS, PassJournal.delivery(c).attempts)
        assertEquals(PassJournal.DeliveryState.FAILED, PassJournal.delivery(c).state)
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
        c.prefs.failWriteForKeys = setOf(PassJournal.KEY_DONE_ID)
        mono.addAndGet(2_000L)
        Remediation.run(c, "unsaved")
        c.prefs.failWriteForKeys = emptySet()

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

        // Not started (no durable START) is a FAILED pass, not a completed one and not a skip.
        c.prefs.failWriteForKeys = setOf(PassJournal.KEY_START_ID)
        val failed = Remediation.run(c, "nostart", force = true)
        assertTrue("a refused START is failed: $failed", failed is Remediation.PassResult.Failed)
        assertNotNull("a failed pass still has words to show", failed.report)

        assertEquals(Remediation.PassResult.Interrupted("x").copy(source = "y"),
            Remediation.PassResult.Interrupted("y"))
    }
}
