package com.sentra.helper

import android.app.NotificationManager
import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/** r59-B (review 56 F7-F13): durable ownership, supersession, one durability protocol,
 * stored-evidence reconciliation, the real notification boundary, render generations and
 * instrumented bounded fin work. JVM evidence only; device notification/lifecycle validation
 * remains a separate scope. */
class R59BProcessDurabilityTest {

    private val mono = AtomicLong(1_000L)

    @Before
    fun setUp() {
        android.provider.Settings.Secure.reset()
        android.provider.Settings.Secure.masterRow = 1
        PassFaults.failPoint = null
        Monotonic.source = { mono.get() }
        FileJournal.resetForTests()
        PassJournal.Work.resetForTests()
        Notifier.resetPublicationForTests()
        Remediation.resetForTests()
        PassJournal.resetProcessForTests()
    }

    @After
    fun tearDown() {
        Remediation.drainForTests()
        Notifier.resetPublicationForTests()
        Monotonic.source = { 0L }
        PassFaults.failPoint = null
        FileJournal.resetForTests()
        android.provider.Settings.Secure.reset()
    }

    private fun ctx() = Context().apply {
        grantedPermissions = setOf(
            "android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.POST_NOTIFICATIONS"
        )
    }

    private fun other(c: Context) = Context(c.prefs).apply {
        grantedPermissions = setOf(
            "android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.POST_NOTIFICATIONS"
        )
    }

    private fun request(c: Context, id: Long, source: String, title: String = "Pinardin #$id"): PassJournal.Finish {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(c), changed = emptyList(), blocked = emptyList(), healthyAtStart = true
        )
        val report = Reporter.freeze(outcome, null, id).copy(
            kind = Reporter.Kind.FIXED_VERIFIED,
            action = Reporter.Action.BUMP_AND_ALERT,
            title = title
        )
        return PassJournal.Finish(
            id = id,
            completedMs = 1_700_000_000_000L + id,
            source = source,
            report = report,
            line = RingLog.line(mono.get(), source, "FIXED_VERIFIED", null, id),
            healthClass = PassJournal.HealthClass.HEALTHY,
            creditEligible = true,
            log = true
        )
    }

    /* ================================================================== F7 */

    @Test
    fun `f7 - durable ownership survives an observer and dies with its owner`() {
        val owner = ctx()
        val observer = other(owner)                 // independent instance, same durable directory
        val id = PassJournal.nextId(owner)
        assertTrue(id > 0L)
        assertTrue("the durable START carries an owner lease",
            (JournalFiles.image(owner) ?: "").contains("owners=$id:"))
        assertFalse("a live owner is not an interruption to another process",
            PassJournal.dashboard(observer).interrupted)

        // Owner termination removes only ITS token's lease; the observer now reconciles it.
        assertTrue(PassJournal.releaseOwnership(owner, id))
        assertTrue("a terminated owner leaves an observable interruption",
            PassJournal.dashboard(observer).interrupted)
    }

    @Test
    fun `f7 - competing finishes and the delivery cap use durable evidence`() {
        val owner = ctx()
        val observer = other(owner)
        val id = PassJournal.nextId(owner)
        PassJournal.resetProcessForTests()          // owner dies after START; its local token dies
        assertTrue(PassJournal.dashboard(observer).interrupted)

        val first = PassJournal.finish(observer, request(observer, id, "race"))
        assertTrue("the surviving writer finalizes the reserved id: $first",
            first is PassJournal.FinishResult.Saved)
        val replay = PassJournal.finish(owner, request(owner, id, "race"))
        assertTrue("a competing identical finish is a duplicate: $replay",
            replay is PassJournal.FinishResult.Duplicate)

        repeat(PassJournal.MAX_DELIVERY_ATTEMPTS) {
            assertTrue(PassJournal.beginDelivery(observer, id) is PassJournal.DeliveryClaim.Publish)
        }
        assertTrue("the next independent claimant sees the same cap",
            PassJournal.beginDelivery(owner, id) is PassJournal.DeliveryClaim.Skip)
    }

    /* ================================================================== F8 */

    @Test
    fun `f8 - a valid new completion supersedes malformed legacy markers, cold too`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        val image = Regex("(?m)^pending=.*$").replace(JournalFiles.image(c)!!, "pending=") +
            "\nstartMalformed=1\ndoneMalformed=1"
        JournalFiles.write(c, image)
        val finished = PassJournal.finish(c, request(c, id, "valid"))
        assertTrue("a valid completion supersedes stale legacy markers: $finished " +
            (finished as? PassJournal.FinishResult.Indeterminate)?.reason,
            finished is PassJournal.FinishResult.Saved)

        val dash = PassJournal.dashboard(c)
        assertEquals(EventLog.FieldState.PRESENT, dash.completionState)
        assertNotEquals(EventLog.FieldState.INVALID, dash.startState)
        PassJournal.resetProcessForTests()
        val cold = c.coldRestart()
        assertEquals(EventLog.FieldState.PRESENT, PassJournal.dashboard(cold).completionState)
        assertNotEquals(EventLog.FieldState.INVALID, PassJournal.dashboard(cold).startState)
    }

    @Test
    fun `f8 - strict decode rejects a validated group beside its malformed marker`() {
        val c = ctx()
        val done = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, done, "done")) is PassJournal.FinishResult.Saved)
        JournalFiles.write(c, JournalFiles.image(c)!! + "\ndoneMalformed=1")
        assertTrue("doneMalformed beside a valid completion is impossible",
            PassJournal.startPass(c, 9_000L) is PassJournal.StartResult.Refused)

        val c2 = ctx()
        val pending = PassJournal.nextId(c2)
        JournalFiles.write(c2, JournalFiles.image(c2)!! + "\nstartMalformed=1")
        assertTrue("startMalformed beside a valid pending marker is impossible",
            PassJournal.startPass(c2, 9_000L) is PassJournal.StartResult.Refused)
        assertTrue("the contradictory pending group is not silently repaired",
            (JournalFiles.image(c2) ?: "").contains("pending=$pending:"))
    }

    /* ================================================================== F9 */

    @Test
    fun `f9 - rejected then successful passes latch one durability protocol, after reset too`() {
        val c = ctx()
        android.provider.Settings.Secure.masterRow = 0
        JournalFiles.rejectDoneCommits()
        val rejected = Remediation.run(c, "rejected", force = true)
        JournalFiles.allowCommits()
        assertTrue("a real rejected pass with an unsaved report: $rejected",
            rejected is Remediation.PassResult.Completed && rejected.report?.saved == false)
        val badDash = PassJournal.dashboard(c)
        assertTrue(badDash.unsaved)
        val badLines = MainActivity.ConsoleDurability.of(badDash).warnLines(badDash)
        assertTrue(badLines.any { it.contains("Result not saved") })
        assertFalse(badLines.any { it.contains("check #-1") })

        val ok = Remediation.run(c, "saved", force = true)
        assertTrue("the next real pass saves: $ok", ok is Remediation.PassResult.Completed)
        assertTrue(ok.report!!.saved)
        assertFalse(PassJournal.dashboard(c).unsaved)

        PassJournal.resetProcessForTests()
        Remediation.resetForTests()                 // a real process restart drops the volatile mark
        val cold = c.coldRestart()
        assertFalse("the rejected mark is process-local, not durable", PassJournal.dashboard(cold).unsaved)
        val again = Remediation.run(cold, "saved-after-reset", force = true)
        assertTrue(again is Remediation.PassResult.Completed)
        assertFalse(PassJournal.dashboard(cold).unsaved)
        assertFalse(MainActivity.ConsoleDurability.of(PassJournal.dashboard(cold))
            .warnLines(PassJournal.dashboard(cold)).any { it.contains("check #-1") })
    }

    @Test
    fun `f9 - historical delivery without durable completion is never called recorded below`() {
        val c = ctx()
        val older = PassJournal.nextId(c)            // reserved, never completed
        assertTrue(PassJournal.beginDelivery(c, older) is PassJournal.DeliveryClaim.Publish)
        PassJournal.completeDelivery(c, older, PassJournal.DeliveryState.FAILED)
        val newer = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, newer, "newer")) is PassJournal.FinishResult.Saved)

        fun assertWording(context: Context) {
            val dash = PassJournal.dashboard(context)
            val model = MainActivity.ConsoleDurability.of(dash)
            assertTrue(model.deliveryOlder)
            assertFalse(dash.deliveryRecorded)
            val lines = model.warnLines(dash)
            assertTrue("the older pass is named: $lines", lines.single().contains("EARLIER check #$older"))
            assertTrue("matching durable evidence, not absence of a warning: $lines",
                lines.single().contains("NOT recorded"))
            assertFalse(lines.single().contains("recorded below"))
        }
        assertWording(c)
        PassJournal.resetProcessForTests()
        assertWording(c.coldRestart())
    }

    /* ================================================================== F10 */

    @Test
    fun `f10 - first-read failure is explicit unavailable and different payload returns stored`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        val storedReq = request(c, id, "stored", title = "Pinardin stored")
        assertTrue(PassJournal.finish(c, storedReq) is PassJournal.FinishResult.Saved)
        val incoming = request(c, id, "incoming", title = "Pinardin incoming").report

        FileJournal.faults.failNextImageReadOnce = true
        assertEquals("an unreadable first read never promotes the incoming report",
            PassJournal.StoredReconcile.Unavailable,
            PassJournal.reconcileRecorded(c, id, incoming))

        val found = PassJournal.reconcileRecorded(c, id, incoming)
        assertTrue("same id, different content is STORED evidence: $found",
            found is PassJournal.StoredReconcile.Stored)
        assertEquals("the stored payload, not the incoming outcome",
            "Pinardin stored", (found as PassJournal.StoredReconcile.Stored).completion.title)
    }

    /* ================================================================== F11 */

    @Test
    fun `f11 - decoration failure is unconfirmed before any acceptance seam`() {
        val c = ctx()
        val nm = NotificationManager()
        c.notifications = nm
        Notifier.sdkIntForTests = 33
        var hookCalls = 0
        Notifier.decorateForTests = { _, _, _, _ -> null }
        Notifier.postHook = { _, _, _, _, _ -> hookCalls++; Notifier.Delivery.ACCEPTED }
        assertEquals(Notifier.Delivery.UNCONFIRMED,
            Notifier.alert(c, "Pinardin failed decoration", "body", false))
        assertEquals("decoration failed before acceptance", 0, hookCalls)
        assertEquals("nothing reached the platform", 0, nm.posted)
        assertNull(Notifier.lastPosted)

        Notifier.decorateForTests = { _, _, _, _ -> error("decoration exploded") }
        assertEquals("a thrown decoration is also unconfirmed", Notifier.Delivery.UNCONFIRMED,
            Notifier.alert(c, "Pinardin throwing decoration", "body", false))
        assertEquals(0, hookCalls)
        assertEquals(0, nm.posted)
    }

    @Test
    fun `f11 - the production handoff carries its own id and the frozen stored content`() {
        val c = ctx()
        val nm = NotificationManager()
        c.notifications = nm
        Notifier.sdkIntForTests = 33
        val id = PassJournal.nextId(c)
        val req = request(c, id, "boundary", title = "Pinardin frozen stored report")
        assertTrue(PassJournal.finish(c, req) is PassJournal.FinishResult.Saved)
        var handedNotification: android.app.Notification? = null
        Notifier.postHook = { _, selectedId, notification, title, text ->
            assertEquals("the id is selected by production, not supplied by the test",
                Notifier.ALERT_ID, selectedId)
            assertEquals(req.report.title, title)
            assertTrue(text.contains(req.report.body))
            handedNotification = notification
            Notifier.Delivery.ACCEPTED
        }
        Remediation.publish(c, id, "boundary", req.report, unsaved = false)
        assertEquals(listOf(Notifier.ALERT_ID), nm.postedIds)
        assertEquals(req.report.title, Notifier.lastPosted!!.title)
        assertTrue(Notifier.lastPosted!!.text.contains(req.report.body))
        assertSame("the platform fake received the same notification object",
            handedNotification, nm.postedPayloads.single())
        assertSame("the notification at the platform boundary is the decorated one",
            handedNotification, Notifier.lastPosted!!.notification)
        // r60-B (G12): the CONTENT of that exact object, not just its identity — swapping the
        // title/body setters, dropping the expanded text or posting an empty object fails here.
        val posted = nm.postedPayloads.single()!!
        assertEquals("the posted title is the frozen stored title", req.report.title, posted.contentTitle)
        assertTrue("the posted body carries the frozen stored body",
            posted.contentText.toString().contains(req.report.body))
        assertTrue("the EXPANDED body carries the frozen stored body",
            posted.bigText.toString().contains(req.report.body))
        assertTrue(posted.bigTextStyled)
        assertNotNull("the tap destination is attached", posted.contentIntent)
    }

    @Test
    fun `f11 - mutation of the decorated object cannot bypass the handoff`() {
        val c = ctx()
        val nm = NotificationManager()
        c.notifications = nm
        Notifier.sdkIntForTests = 33
        val replacement = android.app.Notification()
        Notifier.decorateForTests = { _, _, _, _ -> replacement }
        Notifier.postHook = { _, selectedId, notification, _, _ ->
            assertEquals(Notifier.ALERT_ID, selectedId)
            assertSame("the acceptance seam receives the exact decorated object", replacement, notification)
            Notifier.Delivery.ACCEPTED
        }
        assertEquals(Notifier.Delivery.ACCEPTED, Notifier.alert(c, "mutation", "body", false))
        assertEquals(listOf(Notifier.ALERT_ID), nm.postedIds)
        assertSame(replacement, Notifier.lastPosted!!.notification)
    }

    /* ================================================================== F12 */

    @Test
    fun `f12 - destruction between submission and delivery drops toast and view application`() {
        val workers = MainActivity.ConsoleWorkers("r59b-destroy")
        val stamp = workers.newRender()
        workers.destroy()
        var toasts = 0
        var applications = 0
        val delivered = ManualCompletion.deliver(workers, stamp, "done",
            showToast = { toasts++ }, rerender = { applications++ })
        assertFalse(delivered)
        assertEquals("no toast", 0, toasts)
        assertEquals("no view application", 0, applications)
        assertEquals(1, workers.staleCallbacksDiscarded.get())
        workers.awaitTerminationForTests()
    }

    @Test
    fun `f12 - a newer render generation invalidates an older completion in the same life`() {
        val workers = MainActivity.ConsoleWorkers("r59b-generation")
        val old = workers.newRender()
        workers.newRender()
        var toasts = 0
        assertFalse(ManualCompletion.deliver(workers, old, "stale", { toasts++ }, {}))
        assertEquals(0, toasts)
        workers.destroy()
        workers.awaitTerminationForTests()
    }

    /* ================================================================== F13 */

    @Test
    fun `f13 - dashboard parses each fin entry once and every named operation is measured`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, id, "cost")) is PassJournal.FinishResult.Saved)
        PassJournal.Work.resetForTests()

        PassJournal.dashboard(c)
        assertEquals("one entry parsed, not parsed again by fromPagePayloads",
            1L, PassJournal.Work.entriesParsed.get())
        assertEquals("a canonical page needs no second sort", 0L, PassJournal.Work.entriesSorted.get())
        assertEquals(1L, PassJournal.Work.pagesLoaded.get())
        assertTrue(PassJournal.Work.bytesRead.get() > 0L)
        assertTrue(PassJournal.Work.digests.get() > 0L)
        assertEquals(1L, PassJournal.Work.calls.getValue("dashboard").get())
        assertTrue(PassJournal.Work.latencyNanos.getValue("dashboard").get() > 0L)

        PassJournal.Work.resetForTests()
        val next = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, next, "cost")) is PassJournal.FinishResult.Saved)
        PassJournal.beginDelivery(c, next)
        PassJournal.completeDelivery(c, next, PassJournal.DeliveryState.FAILED)
        listOf("start", "finish", "claim", "ack").forEach { op ->
            assertTrue("$op was timed", PassJournal.Work.calls.getValue(op).get() > 0L)
            assertTrue("$op latency was recorded", PassJournal.Work.latencyNanos.getValue(op).get() > 0L)
        }
        assertTrue(PassJournal.Work.bytesWritten.get() > 0L)
    }

    @Test
    fun `f13 - id-block pages stay bounded instead of one shard growing forever`() {
        val c = ctx()
        assertEquals(0, PassJournal.finShardOf(1L))
        assertEquals(0, PassJournal.finShardOf(PassJournal.FIN_PAGE_MAX.toLong()))
        assertEquals(1, PassJournal.finShardOf(PassJournal.FIN_PAGE_MAX + 1L))

        repeat(PassJournal.FIN_PAGE_MAX + 1) {
            val id = PassJournal.nextId(c)
            assertTrue(PassJournal.finish(c, request(c, id, "bound")) is PassJournal.FinishResult.Saved)
        }
        val pages = JournalFiles.pages(c)
        val sizes = pages.mapValues { (_, payload) -> payload.lines().count { it.isNotEmpty() } }
        assertEquals("all completed ids remain in bounded pages", PassJournal.FIN_PAGE_MAX + 1,
            sizes.values.sum())
        assertTrue("the id space needs more than one bounded page: $sizes", sizes.size > 1)
        assertTrue("every page is bounded: $sizes", sizes.values.all { it <= PassJournal.FIN_PAGE_MAX })

        PassJournal.resetProcessForTests()
        val cold = c.coldRestart()
        assertEquals("the bounded evidence survives a cold reload",
            PassJournal.FIN_PAGE_MAX + 1, PassJournal.state(cold).fixCount)
    }
}
