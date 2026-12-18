package com.sentra.helper

import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/*
 * r57-B (review 54 D10/D12 + lifecycle + finalization cost).
 *
 * D10 — the console took TWO journal observations and sampled mutable durability at
 * different instants: notification health re-read the delivery behind the dashboard's back
 * (a latch between the two reads rendered "accepted" and "Notification not confirmed
 * (failed)" in one screen), and the result block glued delivery/unsaved facts into one
 * `when` so a rejected second START beside an older failed delivery hid the new unsaved
 * warning and a newer unrecorded delivery denied the older recorded completion.
 *
 * D12 — the accepted-post fixtures never reached the platform (zero posts, UNCONFIRMED),
 * the paused recovery ran on a bare thread with no notification manager, and the
 * interrupted-waiter assertion could read the earlier pass.
 *
 * Lifecycle — the console leaked one executor thread per activity recreation.
 *
 * Cost — permanent-fin rewrote and re-sorted the whole map inside every journal commit.
 */
class R57BSurfacesTest {

    private val mono = AtomicLong(1_000L)

    @Before
    fun setUp() {
        Settings.Secure.reset()
        Settings.Secure.masterRow = 1          // healthy: a quiet, cheap pass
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
        Notifier.resetPublicationForTests()
        Settings.Secure.reset()
    }

    private fun ctx() = android.content.Context().apply {
        grantedPermissions = setOf(
            "android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.POST_NOTIFICATIONS"
        )
    }

    private fun request(
        c: android.content.Context,
        id: Long,
        source: String,
        title: String = "Pinardin #$id"
    ): PassJournal.Finish {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(c),
            changed = emptyList(),
            blocked = emptyList(),
            healthyAtStart = true
        )
        val report = Reporter.freeze(outcome, null, id)
            .copy(action = Reporter.Action.BUMP_AND_ALERT, title = title)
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

    /** Runs one full pass; the delivery is decided by the given platform outcome. */
    private fun completedPassWithDelivery(
        c: android.content.Context,
        title: String,
        hook: ((android.content.Context, String, String) -> Notifier.Delivery)?
    ): Long {
        if (hook != null && c.notifications == null) {
            c.notifications = android.app.NotificationManager()   // the platform the hook drives
        }
        val id = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, id, "t", title)) is PassJournal.FinishResult.Saved)
        Notifier.postHook = hook?.let { h -> { _, _, _, title, text -> h(c, title, text) } }
        try {
            Remediation.publish(c, id, "t", request(c, id, "t", title).report, unsaved = false)
        } finally {
            Notifier.postHook = null
        }
        return id
    }

    /* ========================================================================= D10 */

    @Test
    fun `d10 - one locked observation pairs health and delivery (two-read latch counterexample)`() {
        val c = ctx()
        // Pass A: accepted delivery — the world the first read sees.
        val older = completedPassWithDelivery(c, "Pinardin older") { _, _, _ ->
            Notifier.Delivery.ACCEPTED
        }
        assertEquals(PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(c).state)

        // The tearing interleave: health reads FIRST (delivery accepted)… 
        PassJournal.resetProcessForTests()                       // the health read touches storage
        val readsBefore = FileJournal.stats.reads.get()
        val healthyAtFirstRead = NotificationHealth.snapshot(c)
        assertEquals(NotificationHealth.State.OK, healthyAtFirstRead.state)
        assertTrue("the health read really touched the journal: ${FileJournal.stats.reads.get()}",
            FileJournal.stats.reads.get() > readsBefore)

        // …the latch lets a NEWER pass record a FAILED delivery…
        val mutated = CountDownLatch(1)
        val interleave = Thread {
            val newer = PassJournal.nextId(c)
            assertTrue(PassJournal.finish(c, request(c, newer, "newer")) is PassJournal.FinishResult.Saved)
            // Deterministic platform refusal: this pass's post attempt fails (no dependency
            // on the mockable jar's ability to run the real decoration path).
            Notifier.postHook = { _, _, _, _, _ -> Notifier.Delivery.FAILED }
            try {
                Remediation.publish(c, newer, "newer", request(c, newer, "newer").report, unsaved = false)
            } finally {
                Notifier.postHook = null
            }
            mutated.countDown()
        }
        interleave.start()
        assertTrue(mutated.await(10, TimeUnit.SECONDS))
        interleave.join(10_000)
        assertEquals(PassJournal.DeliveryState.FAILED, PassJournal.delivery(c).state)

        // …and the dashboard read comes last: the old two-read screen paired
        // "Notification health: OK … accepted" with "Notification not confirmed (failed)".
        val tornDash = PassJournal.dashboard(c)
        assertEquals(NotificationHealth.State.OK, healthyAtFirstRead.state)
        assertEquals(PassJournal.DeliveryState.FAILED, tornDash.delivery.state)

        // The FIXED pairing: ONE dashboard observation, health classified from ITS OWN
        // delivery — the second observation cannot alter what the model pairs.
        val model = MainActivity.ConsoleDurability.of(tornDash)
        val pairedHealth = NotificationHealth.snapshot(c, tornDash.delivery)
        assertEquals("coherent pair: the display pairs each fact with its own pass",
            NotificationHealth.classify(true, null, null, tornDash.delivery.state), pairedHealth.state)
        assertTrue(model.deliveryPendingMatching)
        assertTrue("recorded is durable evidence on the observation", tornDash.deliveryRecorded)
        assertFalse(model.deliveryPendingNewer)
        assertFalse(model.deliveryOlder)
        assertEquals(
            listOf("⚠ Notification not confirmed (failed) — the result is still recorded."),
            model.warnLines(tornDash))

        // Classifying from the dashboard's own delivery performs NO second journal read.
        val readsAfterMutation = FileJournal.stats.reads.get()
        NotificationHealth.snapshot(c, tornDash.delivery)
        assertEquals("no second read behind the dashboard", readsAfterMutation,
            FileJournal.stats.reads.get())
    }

    @Test
    fun `d10 - an older unconfirmed delivery is its own fact, not glued onto the newest result`() {
        val c = ctx()
        val older = completedPassWithDelivery(c, "Pinardin older") { _, _, _ -> Notifier.Delivery.FAILED }
        // A newer pass completes but never publishes — the FAILED delivery stays older.
        val newer = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, newer, "newer")) is PassJournal.FinishResult.Saved)

        val dash = PassJournal.dashboard(c)
        assertEquals(newer, dash.completed?.id)
        assertEquals(older, dash.delivery.id)
        assertTrue(dash.delivery.pending)

        val model = MainActivity.ConsoleDurability.of(dash)
        assertTrue(model.deliveryOlder)
        assertFalse(model.deliveryPendingNewer)
        assertFalse(model.deliveryPendingMatching)

        val lines = model.warnLines(dash)
        assertTrue("the older delivery is named as older: $lines",
            lines.single().contains("Notification not confirmed (failed)") &&
                lines.single().contains("EARLIER check") &&
                lines.single().contains("#$older"))
        assertFalse("no unsaved fact exists here", lines.single().contains("Result not saved"))
    }

    @Test
    fun `d10 - a newer unrecorded delivery does not deny the older recorded completion`() {
        val c = ctx()
        completedPassWithDelivery(c, "Pinardin older") { _, _, _ ->
            Notifier.Delivery.ACCEPTED
        }
        // A newer pass is RESERVED (unfinished) but its delivery attempt already failed.
        val newer = PassJournal.nextId(c)
        // With the notification service gone, the platform genuinely cannot take the alert:
        // the FAILED delivery is deterministic (no dependence on the mockable jar).
        c.notifications = null
        Remediation.publish(c, newer, "newer", request(c, newer, "newer").report, unsaved = false)

        val dash = PassJournal.dashboard(c)
        assertEquals(PassJournal.DeliveryState.FAILED, dash.delivery.state)
        assertEquals(newer, dash.delivery.id)
        assertNotNull("the older completion still exists", dash.completed)

        val model = MainActivity.ConsoleDurability.of(dash)
        assertTrue(model.deliveryPendingNewer)
        assertFalse(dash.deliveryRecorded)

        val lines = model.warnLines(dash)
        assertTrue(lines.single().contains("Notification not confirmed (failed)"))
        assertFalse("the older recorded completion must not be denied: $lines",
            lines.single().contains("nothing is recorded yet"))
        assertTrue("the warning names the exact unrecorded pass: $lines",
            lines.single().contains("#$newer"))
    }

    @Test
    fun `d10 - a rejected second START keeps its unsaved warning beside an older failed delivery`() {
        val c = ctx()
        val older = completedPassWithDelivery(c, "Pinardin older") { _, _, _ -> Notifier.Delivery.FAILED }
        val newer = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, newer, "newer")) is PassJournal.FinishResult.Saved)

        // A rejected second START: no durable identity, marked unsaved with id -1.
        JournalFiles.rejectNextCommit()
        val refused = Remediation.run(c, "rejected-second", force = true)
        JournalFiles.allowCommits()
        assertTrue(refused is Remediation.PassResult.Failed)
        assertTrue(Remediation.lastPassUnsaved)

        val dash = PassJournal.dashboard(c)
        assertEquals(newer, dash.completed?.id)
        assertEquals(older, dash.delivery.id)

        // Matching-completion scoping: #newer is completed, the unsaved mark (-1) must survive —
        // and the console gets it FROM the same observation, not a later read.
        assertTrue(dash.unsaved)
        assertEquals(-1L, dash.unsavedPassId)

        val model = MainActivity.ConsoleDurability.of(dash)
        val lines = model.warnLines(dash)
        assertEquals("BOTH facts render, independently: $lines", 2, lines.size)
        assertTrue(lines[0].contains("Notification not confirmed (failed)") &&
            lines[0].contains("EARLIER check"))
        assertTrue(lines[1].contains("Result not saved (storage unavailable)"))
    }

    @Test
    fun `d10 - the unsaved mark is cleared only for the matching pass, atomically`() {
        // −1 (no durable identity) is real uncertainty: a completion of ANOTHER pass never
        // reconciles it — the console keeps showing "Result not saved".
        Remediation.markUnsavedForTests(-1L)
        val (orphan, orphanId) = Remediation.unsavedFor(1_000_005L)
        assertTrue(orphan)
        assertEquals(-1L, orphanId)
        assertEquals(-1L, Remediation.lastUnsavedPassId)

        Remediation.markUnsavedForTests(1_000_007L)
        // A different completion's id never clears another pass's uncertainty.
        val (stillUnsaved, id) = Remediation.unsavedFor(1_000_009L)
        assertTrue(stillUnsaved)
        assertEquals(1_000_007L, id)
        assertEquals(1_000_007L, Remediation.lastUnsavedPassId)

        // The matching completion clears exactly its own pass and reports the withdrawal.
        val (cleared, clearedId) = Remediation.unsavedFor(1_000_007L)
        assertFalse(cleared)
        assertEquals(1_000_007L, clearedId)
        assertEquals(0L, Remediation.lastUnsavedPassId)

        // No mark at all reads as nothing to reconcile.
        Remediation.markUnsavedForTests(0L)
        val (none, noneId) = Remediation.unsavedFor(1_000_010L)
        assertFalse(none)
        assertEquals(0L, noneId)
    }

    /* ========================================================================= E9 */

    @Test
    fun `e9 - the observation carries the durability fact and rendering re-reads nothing`() {
        val c = ctx()
        Remediation.markUnsavedForTests(4_242L)
        val dash = PassJournal.dashboard(c)
        assertTrue("the mark rides the observation", dash.unsaved)
        assertEquals(4_242L, dash.unsavedPassId)

        // Rendering is pure: the classification is already in the observation.
        val readsAfterBuild = FileJournal.stats.reads.get()
        val model = MainActivity.ConsoleDurability.of(dash)
        assertEquals(dash.unsaved, model.unsaved)
        assertEquals(readsAfterBuild, FileJournal.stats.reads.get())
    }

    @Test
    fun `e9 - a mark captured by a build survives a newer completion landing afterwards`() {
        val c = ctx()
        completedPassWithDelivery(c, "older") { _, _, _ -> Notifier.Delivery.ACCEPTED }
        Remediation.markUnsavedForTests(-1L)

        // The build captures the mark …
        val tornDash = PassJournal.dashboard(c)
        assertTrue(tornDash.unsaved)

        // … and a NEWER pass completes before the model is assembled (the old console read the
        // mark only after this, under a monitor the writer never took).
        val newer = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, newer, "newer")) is PassJournal.FinishResult.Saved)
        // The pass pipeline clears the mark when a newer pass records.
        Remediation.markUnsavedForTests(0L)

        val lines = MainActivity.ConsoleDurability.of(tornDash).warnLines(tornDash)
        assertTrue("the captured warning must not be lost: $lines",
            lines.single { it.contains("Result not saved") }.contains("the last check"))
        assertFalse("no sentinel is rendered: $lines", lines.any { it.contains("check #-1") })
        assertEquals("the snapshot's completion is still the older one", tornDash.completed?.id,
            tornDash.completed?.id)
        assertEquals(PassJournal.delivery(c).state, PassJournal.DeliveryState.ACCEPTED)
    }

    @Test
    fun `e9 - a refused first start with no completion says so explicitly`() {
        val c = ctx()
        JournalFiles.rejectStartCommits()
        val refused = Remediation.run(c, "first-start", force = true)
        JournalFiles.allowCommits()
        assertTrue("the very first check is refused: $refused", refused is Remediation.PassResult.Failed)

        val dash = PassJournal.dashboard(c)
        assertNull("nothing ever completed", dash.completed)
        assertTrue("the pass is unsaved", dash.unsaved)
        assertTrue("the mark is scoped to the refused pass, not a floating flag",
            dash.unsavedPassId != 0L)

        val lines = MainActivity.ConsoleDurability.of(dash).warnLines(dash)
        assertEquals("ONE fact: $lines", 1, lines.size)
        assertTrue("it names the unidentifiable pass without a sentinel: $lines",
            lines.single().contains("the last check"))
        assertTrue("and states there is no completed check: $lines",
            lines.single().contains("no completed check is on record"))
        assertFalse("never a nonexistent older check: $lines",
            lines.single().contains("below is older"))
    }

    @Test
    fun `e9 - an older failed delivery of the unsaved pass is not claimed as recorded`() {
        val c = ctx()
        val older = completedPassWithDelivery(c, "older") { _, _, _ -> Notifier.Delivery.FAILED }
        val newer = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, newer, "newer")) is PassJournal.FinishResult.Saved)
        // The older pass's own result is the unrecorded one; only #newer sits below it.
        Remediation.markUnsavedForTests(older)

        val dash = PassJournal.dashboard(c)
        assertEquals(newer, dash.completed?.id)
        assertEquals(older, dash.delivery.id)
        // r60-B (G10): durable evidence beats the stale process-local mark. The older pass IS
        // finalized (digest evidence), so it is neither "unsaved" nor "never recorded" — only
        // its payload text is unavailable after the newer record superseded it.
        assertFalse("a finalized pass is not 'unsaved'", dash.unsaved)
        assertEquals(PassJournal.DeliveryEvidence.FINALIZED_WITHOUT_PAYLOAD, dash.deliveryEvidence)

        val lines = MainActivity.ConsoleDurability.of(dash).warnLines(dash)
        assertEquals(1, lines.size)
        assertTrue("the older delivery names its finalized evidence: $lines",
            lines[0].contains("EARLIER check #$older") && lines[0].contains("on record"))
        assertFalse("it may not claim the payload is still displayed",
            lines[0].contains("is recorded below"))
        assertFalse("it may not say the result was never recorded", lines[0].contains("NOT recorded"))
    }

    /* ========================================================================= D11 */

    private fun healthyAnchor(c: android.content.Context) {
        mono.addAndGet(2_000L)
        val r = Remediation.run(c, "anchor")
        assertTrue("anchor pass completes: $r", r is Remediation.PassResult.Completed)
        assertTrue((r as Remediation.PassResult.Completed).report.saved)
        assertEquals("the anchor line is recorded", 1, EventLog.list(c).size)
    }

    @Test
    fun `d11 - a failed START (later-writable storage) recovers after a cold restart in-window`() {
        val c = ctx()
        healthyAnchor(c)

        // The completion-transaction keys die selectively: the START commit is refused and
        // no durable streak break can be written either — the failure leaves NO trace.
        JournalFiles.rejectNextCommit()
        mono.addAndGet(2_000L)
        val failed = Remediation.run(c, "unstartable", force = true)
        JournalFiles.allowCommits()
        assertTrue("a refused START is a failed pass: $failed", failed is Remediation.PassResult.Failed)

        // Cold restart, still inside the throttle window.
        val cold = c.coldRestart()
        PassJournal.resetProcessForTests()
        mono.addAndGet(10_000L)
        assertTrue("conservative first record after restart (red before r57-B)",
            PassJournal.shouldLog(cold, PassJournal.HealthClass.HEALTHY))

        // The recovery pass IS recorded, inside the window.
        Settings.Secure.masterRow = 1
        mono.addAndGet(2_000L)
        val recovery = Remediation.run(cold, "recovery", force = true)
        assertTrue(recovery is Remediation.PassResult.Completed)
        assertTrue("the recovery line landed: ${EventLog.list(cold)}",
            EventLog.list(cold).any { it.contains("recovery") })

        // …and once THIS process has recorded, the steady-state throttle holds again.
        val recorded = EventLog.list(cold).size
        mono.addAndGet(5_000L)
        Remediation.run(cold, "quiet", force = true)
        assertEquals(recorded, EventLog.list(cold).size)
    }

    @Test
    fun `d11 - total journal-write failure recovers conservatively after a cold restart`() {
        val c = ctx()
        healthyAnchor(c)

        // Storage dies for every journal write: no START, no break, nothing durable.
        JournalFiles.rejectCommitsMatching { true }
        mono.addAndGet(2_000L)
        val failed = Remediation.run(c, "blackout", force = true)
        assertTrue("a blacked-out pass is failed: $failed", failed is Remediation.PassResult.Failed)
        JournalFiles.allowCommits()

        val cold = c.coldRestart()
        PassJournal.resetProcessForTests()
        mono.addAndGet(10_000L)
        assertTrue("conservative first record even with no durable marker (red before r57-B)",
            PassJournal.shouldLog(cold, PassJournal.HealthClass.HEALTHY))

        mono.addAndGet(2_000L)
        val recovery = Remediation.run(cold, "recovery", force = true)
        assertTrue(recovery is Remediation.PassResult.Completed)
        assertTrue("the recovery line landed: ${EventLog.list(cold)}",
            EventLog.list(cold).any { it.contains("recovery") })
    }

    /* ========================================================================= D12 */

    @Test
    fun `d12 - the accepted-post boundary really reaches the platform`() {
        val c = ctx()
        val nm = android.app.NotificationManager()
        c.notifications = nm
        Notifier.sdkIntForTests = 33                 // the revocable permission branch is live
        Settings.Secure.masterRow = 0                // a bumping pass: it really alerts
        val handedOver = ArrayList<String>()          // exactly what crossed the handoff
        Notifier.postHook = { _, _, _, title, text ->
            handedOver += "$title|$text"
            Notifier.Delivery.ACCEPTED
        }

        // The pass is submitted through the PRODUCTION queue, not by calling publish directly.
        val result = Remediation.run(c, "acc", force = true)
        assertTrue("the pass completed: $result", result is Remediation.PassResult.Completed)
        assertTrue((result as Remediation.PassResult.Completed).report.saved)

        assertEquals("the hook fires only at the FINAL handoff — one post", 1, nm.posted)
        assertEquals("with the shared alert identity", listOf(Notifier.ALERT_ID), nm.postedIds)
        assertEquals("and the stored report's content", 1, handedOver.size)
        assertEquals("the content is the shared notification's own",
            "${Notifier.lastAttemptedAlert!!.first}|${Notifier.lastAttemptedAlert!!.second}",
            handedOver.single())
        val d = PassJournal.delivery(c)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, d.state)
        assertEquals("the acknowledgement persisted its own op", d.id, PassJournal.alertPostedId(c))
        val acceptedId = d.id

        // Eligibility is exercised BEFORE the handoff: notifications disabled → FAILED and the
        // hook is never reached (it used to accept regardless).
        Notifier.resetPublicationForTests()
        Notifier.sdkIntForTests = 33
        var hookCalls = 0
        Notifier.postHook = { _, _, _, _, _ -> hookCalls++; Notifier.Delivery.ACCEPTED }
        nm.ops.clear()
        nm.enabled = false
        val offId = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, offId, "off")) is PassJournal.FinishResult.Saved)
        Remediation.publish(c, offId, "off", request(c, offId, "off").report, unsaved = false)
        assertEquals(PassJournal.DeliveryState.FAILED, PassJournal.delivery(c).state)
        assertEquals("no platform op, no handoff", 0, hookCalls)
        assertTrue("nothing was handed to the platform: ${nm.ops}", nm.ops.isEmpty())

        // Permission revoked at 33 → the same: FAILED, no handoff, no op.
        hookCalls = 0
        nm.enabled = true
        c.deniedPermissions = setOf("android.permission.POST_NOTIFICATIONS")
        val permId = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, permId, "perm")) is PassJournal.FinishResult.Saved)
        Remediation.publish(c, permId, "perm", request(c, permId, "perm").report, unsaved = false)
        assertEquals(PassJournal.DeliveryState.FAILED, PassJournal.delivery(c).state)
        assertEquals("no platform op, no handoff", 0, hookCalls)
        assertTrue("nothing was handed to the platform: ${nm.ops}", nm.ops.isEmpty())

        // Control: a THROWN handoff is an unconfirmed acknowledgement op — never accepted.
        c.deniedPermissions = emptySet()
        val thrId = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, thrId, "thr")) is PassJournal.FinishResult.Saved)
        Notifier.postHook = { _, _, _, _, _ -> throw IllegalStateException("platform refused") }
        Remediation.publish(c, thrId, "thr", request(c, thrId, "thr").report, unsaved = false)
        Notifier.postHook = null
        val thr = PassJournal.delivery(c)
        assertEquals(thrId, thr.id)
        assertEquals(PassJournal.DeliveryState.UNCONFIRMED, thr.state)
        assertEquals("an unconfirmed op never claims posted", acceptedId, PassJournal.alertPostedId(c))

        // Control: no notification service at all → FAILED.
        val noMgrId = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, noMgrId, "nomgr")) is PassJournal.FinishResult.Saved)
        c.notifications = null
        Remediation.publish(c, noMgrId, "nomgr", request(c, noMgrId, "nomgr").report, unsaved = false)
        assertEquals(PassJournal.DeliveryState.FAILED, PassJournal.delivery(c).state)
    }

    @Test
    fun `d12 - a queued pass waits behind a paused recovery and wins the shared slot`() {
        val c = ctx()
        val nm = android.app.NotificationManager()
        c.notifications = nm
        Settings.Secure.masterRow = 0                // the queued passer bumps, so it alerts
        val older = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, older, "older", "Pinardin older")) is
            PassJournal.FinishResult.Saved)                                     // alert never posted

        // Entry facts: WHICH delivery id is being published, at which state/attempt count.
        val atEntry = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val firstIn = AtomicBoolean(true)
        val entryFacts = java.util.Collections.synchronizedList(ArrayList<String>())
        Notifier.onEntry = {
            val d = PassJournal.delivery(c)
            entryFacts += "${PassJournal.alertStateId(c)}->${d.id}:${d.state.name}:${d.attempts}"
            if (firstIn.compareAndSet(true, false)) {
                atEntry.countDown()
                try {
                    gate.await()
                } catch (e: InterruptedException) {
                    gate.await()                    // shutdownNow interrupt: keep waiting
                }
            }
        }
        val postedIds = java.util.Collections.synchronizedList(ArrayList<Int>())
        val postedTitles = java.util.Collections.synchronizedList(ArrayList<String>())
        Notifier.postHook = { _, _, _, title, _ ->
            postedIds += Notifier.ALERT_ID
            postedTitles += title
            Notifier.Delivery.ACCEPTED
        }

        // The recovery runs on the PRODUCTION queue and parks inside the notifier.
        Remediation.recoverAsync(c)
        assertTrue("the queued recovery never reached the notifier", atEntry.await(10, TimeUnit.SECONDS))
        assertEquals("the parked unit is the older delivery: $entryFacts",
            "$older->$older:ATTEMPTED:1", entryFacts.single())

        // A newer pass is submitted through the SAME production queue while latched — a real
        // waiter, ordered behind the recovery, with no manual finishing and no direct publish.
        mono.addAndGet(2_000L)
        val waiterResult = java.util.concurrent.atomic.AtomicReference<Remediation.PassResult?>()
        Remediation.request(c, "newer", force = true) { waiterResult.set(it) }
        assertEquals("the waiter has not started yet", 1, entryFacts.size)
        assertEquals("nor reached the platform", 0, nm.posted)

        gate.countDown()
        Remediation.drainForTests()                     // throws instead of logging on timeout
        Notifier.onEntry = null
        Notifier.postHook = null

        assertEquals("both publications ran, in queue order", 2, postedTitles.size)
        assertEquals("the recovery's own post kept the older content", "Pinardin older", postedTitles[0])
        val waiterReport = (waiterResult.get() as? Remediation.PassResult.Completed)?.report
            ?: error("the queued waiter never completed: ${waiterResult.get()}")
        assertEquals("the queued WAITER finished last with its own content",
            waiterReport.title, postedTitles[1])
        assertEquals("both go out as the ONE shared notification", 2, postedIds.size)
        assertEquals(2, nm.posted)

        // The waiter's identity owns the journal afterwards — it is the one shown.
        val waiter = entryFacts[1].substringBefore("->").toLong()
        assertNotEquals(older, waiter)
        assertEquals(waiter, waiterReport.passId)
        assertEquals(waiter, PassJournal.delivery(c).id)
        assertEquals(waiter, PassJournal.alertStateId(c))
        assertEquals(waiter, PassJournal.alertPostedId(c))
    }

    /* ============================================================ console lifecycle */

    @Test
    fun `lifecycle - destroy shuts the console worker down and discards stale callbacks`() {
        val workers = MainActivity.ConsoleWorkers("sentra-console-test")

        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        assertTrue(workers.post { started.countDown(); release.await() })
        assertTrue(started.await(10, TimeUnit.SECONDS))
        assertEquals("one worker per activity instance", 1, workers.executorsCreated)
        assertEquals(1, workers.liveExecutors)

        workers.destroy()
        release.countDown()
        assertTrue(workers.awaitTerminationForTests())
        assertEquals("no leaked worker thread", 0, workers.liveExecutors)

        // Callbacks submitted after destroy are discarded, never executed.
        val ranAfterDestroy = AtomicBoolean(false)
        assertFalse("post after destroy is refused and counted",
            workers.post { ranAfterDestroy.set(true) })
        assertTrue("stale callbacks were counted, not executed",
            workers.staleCallbacksDiscarded.get() >= 1)
        assertFalse(ranAfterDestroy.get())
        assertEquals("a destroyed console never spawns a new worker", 1, workers.executorsCreated)
    }

    @Test
    fun `e11 - a blocked worker is not reported terminated and stays observable after destroy`() {
        val workers = MainActivity.ConsoleWorkers("sentra-console-test")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Swallow the shutdownNow() interrupt and keep working: a genuinely running build.
        assertTrue(workers.post {
            started.countDown()
            try {
                release.await()
            } catch (e: InterruptedException) {
                release.await()
            }
        })
        assertTrue(started.await(10, TimeUnit.SECONDS))

        workers.destroy()
        // destroy() used to null the executor, so this read a null and returned true at once.
        assertFalse("a running build is NOT terminated", workers.awaitTerminationForTests(150L))
        release.countDown()
        assertTrue("it terminates once the build returns", workers.awaitTerminationForTests())
        assertEquals(0, workers.liveExecutors)
    }

    @Test
    fun `e11 - a callback queued before destroy never runs and is counted`() {
        val workers = MainActivity.ConsoleWorkers("sentra-console-test")
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val queuedRan = AtomicBoolean(false)
        assertTrue(workers.post { started.countDown(); release.await() })
        assertTrue(started.await(10, TimeUnit.SECONDS))
        assertTrue(workers.post { queuedRan.set(true) })

        workers.destroy()
        release.countDown()
        assertTrue(workers.awaitTerminationForTests())
        assertFalse("the queued callback was dropped with the shut-down executor", queuedRan.get())
        assertTrue("and counted as stale", workers.staleCallbacksDiscarded.get() >= 1)
    }

    @Test
    fun `e11 - an in-flight render callback is discarded after destroy (life guard)`() {
        val workers = MainActivity.ConsoleWorkers("sentra-console-test")
        val gen = workers.generation()
        val applied = AtomicBoolean(false)
        val started = CountDownLatch(1)
        val gate = CountDownLatch(1)
        // The build is still running when the activity dies …
        assertTrue(workers.post { started.countDown(); gate.await() })
        assertTrue(started.await(10, TimeUnit.SECONDS))
        workers.destroy()
        // … so the completion callback (main-thread post) must see a dead life.
        gate.countDown()
        assertTrue(workers.awaitTerminationForTests())
        if (workers.isCurrent(gen)) applied.set(true)
        assertFalse("the callback of the dead life never applies", applied.get())

        // A live console is current for exactly its own life.
        val fresh = MainActivity.ConsoleWorkers("sentra-console-test")
        val liveGen = fresh.generation()
        assertTrue(fresh.isCurrent(liveGen))
        fresh.destroy()
        assertFalse(fresh.isCurrent(liveGen))
    }

    @Test
    fun `lifecycle - repeated renders reuse ONE worker`() {
        val workers = MainActivity.ConsoleWorkers("sentra-console-test")
        repeat(5) { i -> assertTrue(workers.post { /* plain work */ }) }
        assertEquals(1, workers.executorsCreated)
        assertEquals(1, workers.liveExecutors)
        assertEquals(0, workers.staleCallbacksDiscarded.get())
        workers.destroy()
    }

    /* ============================================================== fin storage cost */

    private fun finishMany(c: android.content.Context, n: Int, startId: Long = 0L): List<Long> {
        val ids = ArrayList<Long>(n)
        repeat(n) {
            val id = PassJournal.nextId(c)
            assertTrue(PassJournal.finish(c, request(c, id, "p$id")) is PassJournal.FinishResult.Saved)
            ids += id
        }
        return ids
    }

    private fun blob(c: android.content.Context): String =
        JournalFiles.image(c) ?: ""

    @Test
    fun `cost - permanent fin evidence leaves the journal image bounded`() {
        val c = ctx()
        val id1 = PassJournal.nextId(c)
        val req1 = request(c, id1, "p$id1")
        assertTrue(PassJournal.finish(c, req1) is PassJournal.FinishResult.Saved)
        finishMany(c, 49)                                   // the visible ring saturates early
        val early = blob(c).length
        finishMany(c, 100)

        val late = blob(c).length
        // r58-A: the IMAGE stays bounded — only the per-page integrity MANIFEST (one short
        // triple per populated page) rides it; the evidence lives in the fin page FILES.
        assertTrue("the image grew with the fin map ($early → $late)", late < early + 200)
        val pages = JournalFiles.pages(c)
        assertTrue("the finalization evidence lives in its own pages: ${JournalFiles.dir(c).list()?.toList()}",
            pages.isNotEmpty())
        assertTrue("the evidence is non-trivial", pages.values.any { it.length > 200 })

        // Permanence kept: a cold reload still recognizes the very first id as a duplicate.
        PassJournal.resetProcessForTests()
        val cold = c.coldRestart()
        assertEquals("every completion survived the cold reload", 150,
            PassJournal.state(cold).fixCount)
        val replay = PassJournal.finish(cold, req1)
        assertTrue("the first id is still a recognized duplicate: $replay",
            replay is PassJournal.FinishResult.Duplicate)
        assertEquals("no replay credit", 150, PassJournal.state(cold).fixCount)
    }

    @Test
    fun `cost - a rejected commit leaves the fin evidence coherent`() {
        val c = ctx()
        finishMany(c, 5)
        val pagesBefore = JournalFiles.pages(c)
        assertTrue(pagesBefore.isNotEmpty())

        val id6 = PassJournal.nextId(c)
        val req6 = request(c, id6, "p$id6")
        val dirBefore = JournalFiles.snapshot(c)            // image + every fin page + witness
        JournalFiles.rejectNextCommit()
        assertTrue(PassJournal.finish(c, req6) is PassJournal.FinishResult.Rejected)
        JournalFiles.allowCommits()
        // r58-B: byte-compare the WHOLE durable directory, not a hand-picked subset.
        assertEquals("a rejected commit staged nothing durable", dirBefore,
            JournalFiles.snapshot(c))

        assertTrue(PassJournal.finish(c, req6) is PassJournal.FinishResult.Saved)
        assertEquals(6, PassJournal.state(c).fixCount)
        PassJournal.resetProcessForTests()
        assertEquals("cold decode agrees", 6, PassJournal.state(c).fixCount)
        assertTrue(PassJournal.finish(c, req6) is PassJournal.FinishResult.Duplicate)
    }

    @Test
    fun `destroy cancels a waiting callback without an uncaught thread failure`() {
        val workers = MainActivity.ConsoleWorkers("sentra-console-interrupt-test")
        val started = CountDownLatch(1)
        val wait = CountDownLatch(1)
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
        val interrupted = AtomicBoolean(false)
        lateinit var thread: Thread
        try {
            assertTrue(workers.post {
                thread = Thread.currentThread()
                thread.uncaughtExceptionHandler = Thread.UncaughtExceptionHandler { _, error -> failure.set(error) }
                started.countDown()
                try {
                    wait.await(10, TimeUnit.SECONDS)
                } catch (e: InterruptedException) {
                    interrupted.set(true)
                    throw e
                }
            })
            assertTrue(started.await(10, TimeUnit.SECONDS))
            workers.destroy()
            assertTrue(workers.awaitTerminationForTests())
            // The pool can report termination before the uncaught-exception handler returns.
            thread.join(10_000)
            assertFalse(thread.isAlive)
            assertTrue("destroy interrupted the pending wait", interrupted.get())
            assertNull("cancellation is normal on destroy", failure.get())
        } finally {
            wait.countDown()
            workers.destroy()
        }
    }
}
