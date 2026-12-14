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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * P0-04 regression suite: pass identity, serialized/atomic publication, durable start vs
 * completion, storage-failure and restart honesty, and transition-aware throttling.
 *
 * Everything runs on the REAL production paths ([Remediation.run], [Remediation.publish],
 * [PassJournal], [EventLog.snapshot]) over the JVM doubles. Ordering barriers are latches, never
 * sleeps; the clock is a stepped monotonic source, never the wall clock.
 */
class PassPublicationTest {

    private val mono = AtomicLong(1_000L)

    @Before
    fun setUp() {
        Settings.Secure.reset()
        PassFaults.failPoint = null
        Monotonic.source = { mono.get() }
        FileJournal.resetForTests()
        Notifier.resetPublicationForTests()
        Remediation.resetForTests()
    }

    @After
    fun tearDown() {
        Monotonic.source = { 0L }
        PassFaults.failPoint = null
        Settings.Secure.reset()
    }

    private fun ctx() = android.content.Context().apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun breakSettings() {
        Settings.Secure.masterRow = 0
    }

    private fun healSettings() {
        Settings.Secure.masterRow = 1
        Settings.Secure.serviceRow = Settings.Secure.FLAT_SERVICE
        Settings.Secure.listenerRow = Settings.Secure.FLAT_LISTENER
    }

    private fun passLines(c: android.content.Context): List<String> =
        EventLog.list(c).filter { "#" in it && "REVIVE" !in it && "PASS_EXCEPTION" !in it }

    /** Run one pass with an explicit step of the monotonic clock. */
    private fun stepPass(c: android.content.Context, source: String, byMs: Long = 2_000L) {
        mono.addAndGet(byMs)
        Remediation.run(c, source, force = true)
    }

    /* --------------------------------------------------------------- a) two simultaneous passes */

    @Test
    fun `two simultaneous finalizations both credit and both keep their own line`() {
        val c = ctx()
        val id1 = PassJournal.nextId(c)
        val id2 = PassJournal.nextId(c)
        assertTrue("ids must be monotonic", id2 > id1)

        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        val results = CopyOnWriteArrayList<PassJournal.FinishResult>()
        fun worker(id: Long, at: Long) {
            Thread {
                start.await()
                results += PassJournal.finish(c, request(c, id, "concurrent", at))
                done.countDown()
            }.start()
        }
        worker(id1, 111L)
        worker(id2, 222L)
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))

        assertEquals("results=$results", 2, EventLog.fixCount(c))
        val lines = passLines(c)
        assertEquals("lines=$lines results=$results", 2, lines.size)
        assertEquals(2, results.count { it is PassJournal.FinishResult.Saved })
        // the newest completion record is the higher id, never the slower thread's
        val stored = (PassJournal.readCompletion(c) as PassJournal.Read.Present).value
        assertEquals(id2, stored.id)
        assertEquals(2, EventLog.list(c).size)
    }

    @Test
    fun `two triggers on one healthy transition log the transition once`() {
        val c = ctx()

        stepPass(c, "warm")                              // healthy, first line
        breakSettings()
        stepPass(c, "broken")                            // warning transition, credited
        healSettings()
        assertEquals(1, EventLog.fixCount(c))

        mono.addAndGet(500L)                             // well inside the 60 s throttle
        val start = CountDownLatch(1)
        val done = CountDownLatch(2)
        repeat(2) { i ->
            Thread {
                start.await()
                Remediation.run(c, "heal$i", force = true)
                done.countDown()
            }.start()
        }
        start.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))

        // healthy → broken → healthy, the return is a transition, the duplicate is throttled
        val lines = passLines(c)
        assertEquals(lines.toString(), 3, lines.size)
        assertTrue(lines[0].contains("#") && lines[0].contains("OK"))
        assertEquals(1, EventLog.fixCount(c))
        // final alert state: the quiet healthy pass cancelled it (no warning left standing)
        assertTrue("healthy must clear the alert", Notifier.cancelAttempts >= 1)
        assertFalse(Notifier.lastAttemptedAlert?.first?.contains("critical") == true &&
            PassJournal.state(c).completed?.healthClass == PassJournal.HealthClass.WARNING)
    }

    /* --------------------------------------------------------------- b) duplicate finalization */

    @Test
    fun `duplicate finalization of one pass credits once and writes one line`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        val req = request(c, id, "dup", 5_000L)

        assertTrue(PassJournal.finish(c, req) is PassJournal.FinishResult.Saved)
        val second = PassJournal.finish(c, req)

        assertTrue(second is PassJournal.FinishResult.Duplicate)
        assertEquals(1, EventLog.fixCount(c))
        assertEquals(1, passLines(c).size)
        assertEquals(id, (PassJournal.readCompletion(c) as PassJournal.Read.Present).value.id)
    }

    /* --------------------------------------------------------------- c) older completion, newer alert */

    @Test
    fun `an older completion arriving after a newer warning cannot relabel it`() {
        val c = ctx()
        val older = PassJournal.nextId(c)
        val newer = PassJournal.nextId(c)

        // newer warning pass is durable and published
        val warning = request(c, newer, "newer", 9_000L, kind = Reporter.Kind.PROTECTION_OFF)
        assertTrue(PassJournal.finish(c, warning) is PassJournal.FinishResult.Saved)
        Remediation.publish(c, newer, "newer", warning.report, unsaved = false)
        val publishedTitle = Notifier.lastAttemptedAlert?.first
        assertNotNull(publishedTitle)
        val alertIdAfterWarning = PassJournal.alertStateId(c)

        // older credited completion finalizes late
        val late = request(c, older, "older", 8_000L, kind = Reporter.Kind.FIXED_VERIFIED)
        val res = PassJournal.finish(c, late)
        assertTrue(res is PassJournal.FinishResult.Saved)

        // both passes are history and both credited …
        assertEquals(2, EventLog.fixCount(c))
        assertEquals(2, passLines(c).size)
        // … but the completion record and the alert intent still belong to the NEWER pass
        assertEquals(newer, (PassJournal.readCompletion(c) as PassJournal.Read.Present).value.id)
        assertEquals(alertIdAfterWarning, PassJournal.alertStateId(c))
        // r54-b: no manager in JVM ⇒ FAILED, and the older pass must not become the delivery owner
        assertEquals(newer, PassJournal.delivery(c).id)

        // and publishing the late one does not overwrite the newer alert text
        Notifier.resetPublicationForTests()
        Remediation.publish(c, older, "older", late.report, unsaved = false)
        assertNull("stale publish must not re-alert", Notifier.lastAttemptedAlert)
        // r54-b: the marker only advances on an accepted call — with no manager in JVM the
        // delivery stays an unattempted-by-platform FAILED claim, not "posted".
        assertEquals(0L, PassJournal.alertPostedId(c))
        assertEquals(newer, PassJournal.delivery(c).id)
        assertEquals(PassJournal.DeliveryState.FAILED, PassJournal.delivery(c).state)
    }

    /* --------------------------------------------------------------- d) rejected commit */

    @Test
    fun `a rejected commit is never reported as saved and never credited`() {
        val c = ctx()
        breakSettings()
        // r57-A (D1): the completion commit rides the journal's OWN store — the fault aims there.
        JournalFiles.rejectDoneCommits()   // the START still lands

        val report = Remediation.run(c, "reject", force = true)!!.report!!

        assertFalse("must not claim the result was saved", report.saved)
        assertTrue(Remediation.lastPassUnsaved)
        assertEquals(0, EventLog.fixCount(c))
        assertTrue("no result line without a commit", passLines(c).isEmpty())
        // the START survived (it was committed before the failure): the check is interrupted
        assertTrue(PassJournal.readStart(c) is PassJournal.Read.Present)
        assertTrue(PassJournal.readCompletion(c) is PassJournal.Read.Absent)
        // r54-b: no notification manager in JVM ⇒ the delivery is ATTEMPTED, not "posted".
        val delivery = PassJournal.delivery(c)
        assertEquals(PassJournal.DeliveryState.FAILED, delivery.state)
        assertEquals(1, delivery.attempts)
        assertEquals("no accepted call may advance the posted marker", 0L, PassJournal.alertPostedId(c))
        assertTrue(
            "alert body must say the result is not saved",
            Notifier.lastAttemptedAlert?.second?.contains("Result not saved (storage unavailable)") == true
        )
        assertTrue(PassJournal.state(c).interrupted)
    }

    @Test
    fun `a corrupt total blocks credit without resetting it or losing the pass`() {
        val c = ctx()
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "seventeen"
        breakSettings()

        val report = Remediation.run(c, "corrupt", force = true)!!.report!!

        assertTrue("the pass itself is still durably saved", report.saved)
        assertEquals("seventeen", c.prefs.data[EventLog.KEY_FIX_COUNT])
        assertTrue(EventLog.fixCountReadable(c))
        val stored = (PassJournal.readCompletion(c) as PassJournal.Read.Present).value
        assertFalse("no credit from an unusable total", stored.credited)
        assertTrue(EventLog.list(c).isNotEmpty())
    }

    @Test
    fun `a malformed start marker is invalid, never a fake interruption`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_START_ID] = "abc"

        val state = PassJournal.state(c)

        assertEquals(EventLog.FieldState.INVALID, state.startState)
        assertFalse(state.interrupted)
        Remediation.recover(c)                       // must not throw
        assertEquals(EventLog.FieldState.INVALID, PassJournal.state(c).startState)
    }

    /* --------------------------------------------------------------- f) restart at each boundary */

    @Test
    fun `restart with only a start marker is interrupted and keeps the prior result historical`() {
        val c = ctx()
        breakSettings()
        stepPass(c, "prior", 3_000L)                 // a credited warning completion
        healSettings()
        val prior = (PassJournal.readCompletion(c) as PassJournal.Read.Present).value
        assertEquals(1, EventLog.fixCount(c))
        val startMs = 77_000L

        // crash right after the START: identity is forgotten, no completion follows
        PassJournal.begin(c, prior.id + 1, startMs)
        PassJournal.resetIdentityForTests()
        Remediation.recover(c)

        val state = PassJournal.state(c)
        // r57-A (D2): recovery RETIRES the interrupted pass — the START is acknowledged
        // historical evidence, not an active marker.
        assertTrue("the interruption was acknowledged: ${EventLog.list(c)}",
            EventLog.list(c).first().contains("INTERRUPTED"))
        assertTrue("no active START remains", PassJournal.readStart(c) is PassJournal.Read.Absent)
        assertFalse("the interruption no longer blocks the journal", state.interrupted)
        assertEquals(EventLog.FieldState.PRESENT, state.completionState)
        assertEquals("prior result stays the completion", prior.id, state.completed?.id)
        assertEquals("the START time must never become a completion stamp",
            prior.completedMs, state.completed?.completedMs)
        assertEquals(1, EventLog.fixCount(c))

        // recovery is idempotent: a second start does not duplicate the notice
        Remediation.recover(c)
        assertEquals(1, EventLog.list(c).count { it.contains("INTERRUPTED") })
    }

    @Test
    fun `restart between commit and post reposts once with no second credit`() {
        val c = ctx()
        breakSettings()
        val id = PassJournal.nextId(c)
        // commit happened …
        assertTrue(PassJournal.finish(c, request(c, id, "crash-post", 4_000L)) is PassJournal.FinishResult.Saved)
        assertEquals(1, EventLog.fixCount(c))
        assertTrue(Notifier.lastAttemptedAlert == null)      // … publishing never ran

        PassJournal.resetIdentityForTests()
        Notifier.resetPublicationForTests()
        Remediation.recover(c)

        assertNotNull("the stored alert must be reposted", Notifier.lastAttemptedAlert)
        assertEquals("recovery must not credit twice", 1, EventLog.fixCount(c))
        // r54-b: no manager in JVM ⇒ the repost is recorded as a FAILED attempt, not "posted".
        assertEquals(PassJournal.DeliveryState.FAILED, PassJournal.delivery(c).state)
        assertEquals(1, PassJournal.delivery(c).attempts)

        // An additional recovery retries the undelivered alert — but only a bounded number of
        // times (a store whose delivered-marker write keeps failing used to retry forever).
        Notifier.resetPublicationForTests()
        Remediation.recover(c)
        assertNotNull(Notifier.lastAttemptedAlert)
        assertEquals(2, PassJournal.delivery(c).attempts)
        Remediation.recover(c)
        assertEquals(PassJournal.MAX_DELIVERY_ATTEMPTS, PassJournal.delivery(c).attempts)
        Notifier.resetPublicationForTests()
        // r58-B (E10): the rejected unit must attempt NOTHING — no platform post and no editor
        // write — not merely leave the soft counter alone.
        val writesBefore = Settings.Secure.writes
        Remediation.recover(c)
        assertNull("attempts are exhausted — no more reposts", Notifier.lastAttemptedAlert)
        assertEquals("the refused recovery wrote nothing", writesBefore, Settings.Secure.writes)
        assertEquals(PassJournal.MAX_DELIVERY_ATTEMPTS, PassJournal.delivery(c).attempts)
    }

    @Test
    fun `restart after a completed pass recovers nothing`() {
        val c = ctx()
        stepPass(c, "fine")

        PassJournal.resetIdentityForTests()
        Notifier.resetPublicationForTests()
        Remediation.recover(c)

        assertFalse(PassJournal.state(c).interrupted)
        assertNull(Notifier.lastAttemptedAlert)
        assertEquals(1, EventLog.list(c).size)
    }

    /* --------------------------------------------------------------- g) identity + debounce */

    @Test
    fun `ids stay monotonic across a simulated restart and a wall-clock rollback`() {
        val c = ctx()
        val a = PassJournal.nextId(c)
        val b = PassJournal.nextId(c)
        assertTrue(b > a)

        PassJournal.resetIdentityForTests()
        val afterRestart = PassJournal.nextId(c)
        assertTrue("a new boot seeds above the old ids", afterRestart > b)
    }

    @Test
    fun `debounce uses elapsed time so a clock rollback cannot jam it`() {
        val c = ctx()
        mono.set(10_000L)
        assertNotNull(Remediation.run(c, "first"))

        mono.set(10_500L)                       // 500 ms later → debounced
        assertEquals(Remediation.PassResult.Skipped, Remediation.run(c, "too-soon"))

        mono.set(1L)                            // reboot: monotonic reset
        assertNotNull(Remediation.run(c, "after-reboot"))
    }

    @Test
    fun `the first non-forced call is never debounced by an elapsed-zero anchor`() {
        val c = ctx()
        // M9: lastRunMono started at 0, so a first non-forced call within 1500 ms of the
        // monotonic epoch read "0 elapsed" and was swallowed as a duplicate.
        mono.set(500L)
        val first = Remediation.run(c, "first")
        assertTrue("first call must run: $first", first is Remediation.PassResult.Completed)

        // …and right after it the debounce is genuinely armed.
        mono.set(900L)
        assertEquals(Remediation.PassResult.Skipped, Remediation.run(c, "too-soon"))
    }

    /* --------------------------------------------------------------- h) migration */

    @Test
    fun `a legacy total stays counted but is separated and never re-verified`() {
        val c = ctx()
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "17"
        breakSettings()

        Remediation.run(c, "migrate", force = true)

        assertEquals("legacy value keeps counting", "18", c.prefs.data[EventLog.KEY_FIX_COUNT])
        assertEquals(17, PassJournal.state(c).legacyCount)
        assertTrue("schema is carried in the v3 image",
            JournalFiles.image(c)!!.lines().any { it == "schema=1" })
    }

    /* --------------------------------------------------------------- helpers */

    private fun request(
        c: android.content.Context,
        id: Long,
        source: String,
        at: Long,
        kind: Reporter.Kind = Reporter.Kind.FIXED_VERIFIED,
        action: Reporter.Action = Reporter.Action.BUMP_AND_ALERT
    ): PassJournal.Finish {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(c),
            changed = listOf("accessibility master ON"),
            blocked = emptyList(),
            healthyAtStart = false
        )
        val frozen = Reporter.freeze(outcome, null, id)
        val report = frozen.copy(kind = kind, action = action, title = "Pinardin $kind", body = "$source body")
        val line = RingLog.line(at, source, kind.name, null, id)
        return PassJournal.Finish(
            id = id,
            completedMs = 1_700_000_000_000L + at,
            source = source,
            report = report,
            line = line,
            healthClass = if (kind == Reporter.Kind.OK_HEALTHY) PassJournal.HealthClass.HEALTHY
            else PassJournal.HealthClass.WARNING,
            creditEligible = kind != Reporter.Kind.OK_HEALTHY,
            log = true
        )
    }
}
