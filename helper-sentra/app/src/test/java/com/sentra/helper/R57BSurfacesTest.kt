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
        Notifier.postHook = hook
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
            c.notifications!!.notify(Notifier.ALERT_ID, null)
            Notifier.Delivery.ACCEPTED
        }
        assertEquals(PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(c).state)

        // The tearing interleave: health reads FIRST (delivery accepted)… 
        PassJournal.resetProcessForTests()                       // the health read touches storage
        val readsBefore = c.journal.reads
        val healthyAtFirstRead = NotificationHealth.snapshot(c)
        assertEquals(NotificationHealth.State.OK, healthyAtFirstRead.state)
        assertTrue("the health read really touched the journal: ${c.journal.reads}",
            c.journal.reads > readsBefore)

        // …the latch lets a NEWER pass record a FAILED delivery…
        val mutated = CountDownLatch(1)
        val interleave = Thread {
            val newer = PassJournal.nextId(c)
            assertTrue(PassJournal.finish(c, request(c, newer, "newer")) is PassJournal.FinishResult.Saved)
            // Deterministic platform refusal: this pass's post attempt fails (no dependency
            // on the mockable jar's ability to run the real decoration path).
            Notifier.postHook = { _, _, _ -> Notifier.Delivery.FAILED }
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
        val model = MainActivity.ConsoleDurability.of(
            tornDash, Remediation.unsavedFor(tornDash.completed?.id).first)
        val pairedHealth = NotificationHealth.snapshot(c, tornDash.delivery)
        assertEquals("coherent pair: the display pairs each fact with its own pass",
            NotificationHealth.classify(true, null, null, tornDash.delivery.state), pairedHealth.state)
        assertTrue(model.deliveryPendingMatching)
        assertTrue(model.deliveryRecorded)
        assertFalse(model.deliveryPendingNewer)
        assertFalse(model.deliveryOlder)
        assertEquals(
            listOf("⚠ Notification not confirmed (failed) — the result is still recorded."),
            model.warnLines(tornDash))

        // Classifying from the dashboard's own delivery performs NO second journal read.
        val readsAfterMutation = c.journal.reads
        NotificationHealth.snapshot(c, tornDash.delivery)
        assertEquals("no second read behind the dashboard", readsAfterMutation, c.journal.reads)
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

        val model = MainActivity.ConsoleDurability.of(dash, unsaved = false)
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
            c.notifications!!.notify(Notifier.ALERT_ID, null)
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

        val model = MainActivity.ConsoleDurability.of(dash, unsaved = false)
        assertTrue(model.deliveryPendingNewer)
        assertFalse(model.deliveryRecorded)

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
        c.journal.failWriteForKeys = setOf(PassJournal.KEY_BLOB)
        val refused = Remediation.run(c, "rejected-second", force = true)
        c.journal.failWriteForKeys = emptySet()
        assertTrue(refused is Remediation.PassResult.Failed)
        assertTrue(Remediation.lastPassUnsaved)

        val dash = PassJournal.dashboard(c)
        assertEquals(newer, dash.completed?.id)
        assertEquals(older, dash.delivery.id)

        // Matching-completion scoping: #newer is completed, the unsaved mark (-1) must survive.
        val (unsaved, _) = Remediation.unsavedFor(dash.completed?.id)
        assertTrue(unsaved)

        val model = MainActivity.ConsoleDurability.of(dash, unsaved)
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
        c.journal.failWriteForKeys = setOf(PassJournal.KEY_BLOB)
        mono.addAndGet(2_000L)
        val failed = Remediation.run(c, "unstartable", force = true)
        c.journal.failWriteForKeys = emptySet()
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
        c.journal.failWrites = true
        mono.addAndGet(2_000L)
        val failed = Remediation.run(c, "blackout", force = true)
        assertTrue("a blacked-out pass is failed: $failed", failed is Remediation.PassResult.Failed)
        c.journal.failWrites = false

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

        val accId = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, accId, "acc")) is PassJournal.FinishResult.Saved)
        Notifier.postHook = { _, _, _ ->
            nm.notify(Notifier.ALERT_ID, null)
            Notifier.Delivery.ACCEPTED
        }
        Remediation.publish(c, accId, "acc", request(c, accId, "acc").report, unsaved = false)

        assertEquals("the platform recorded the accepted post", 1, nm.posted)
        val d = PassJournal.delivery(c)
        assertEquals(accId, d.id)
        assertEquals("accepted is recorded as accepted", PassJournal.DeliveryState.ACCEPTED, d.state)
        assertEquals("the acknowledgement persisted its own op", accId, PassJournal.alertPostedId(c))

        // Control: a THROWN platform call is an unconfirmed acknowledgement op — never accepted.
        val thrId = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, thrId, "thr")) is PassJournal.FinishResult.Saved)
        Notifier.postHook = { _, _, _ -> throw IllegalStateException("platform refused") }
        Remediation.publish(c, thrId, "thr", request(c, thrId, "thr").report, unsaved = false)
        Notifier.postHook = null
        assertEquals("the thrown post did not move the post count", 1, nm.posted)
        val thr = PassJournal.delivery(c)
        assertEquals(thrId, thr.id)
        assertEquals(PassJournal.DeliveryState.UNCONFIRMED, thr.state)
        assertEquals("an unconfirmed op never claims posted", accId, PassJournal.alertPostedId(c))

        // Control: no notification service at all → FAILED, also before any platform call.
        val noMgrId = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, noMgrId, "nomgr")) is PassJournal.FinishResult.Saved)
        c.notifications = null
        Remediation.publish(c, noMgrId, "nomgr", request(c, noMgrId, "nomgr").report, unsaved = false)
        assertEquals(PassJournal.DeliveryState.FAILED, PassJournal.delivery(c).state)
        assertEquals(1, nm.posted)
    }

    @Test
    fun `d12 - the queued paused recovery cannot displace the final shared notification`() {
        val c = ctx()
        val nm = android.app.NotificationManager()
        c.notifications = nm
        val postedTitles = ArrayList<String>()

        val older = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, older, "older", "Pinardin older")) is
            PassJournal.FinishResult.Saved)                                     // alert never posted

        // The recovery runs ON THE QUEUE and parks INSIDE the notifier (a real paused post
        // against a real notification manager), while — under the same latch — a newer pass
        // records. The recovery's post then completes FIRST; the newer pass's publication
        // supersedes claim, journal AND shade afterwards.
        val atEntry = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val firstIn = AtomicBoolean(true)
        val entryFacts = ArrayList<String>()
        Notifier.onEntry = {
            val d = PassJournal.delivery(c)
            synchronized(entryFacts) {
                entryFacts += "${d.id}:${d.state.name}:${d.attempts}"
            }
            if (firstIn.compareAndSet(true, false)) {
                atEntry.countDown()
                gate.await()
            }
        }
        Notifier.postHook = { _, title, _ ->
            nm.notify(Notifier.ALERT_ID, null)
            synchronized(postedTitles) { postedTitles += title }
            Notifier.Delivery.ACCEPTED
        }
        val recoveryDone = CountDownLatch(1)
        Thread {
            Remediation.recover(c)                         // queued recovery unit
            recoveryDone.countDown()
        }.start()
        assertTrue("the queued recovery never reached the notifier", atEntry.await(10, TimeUnit.SECONDS))
        assertEquals("the claim was durable BEFORE the platform call: $entryFacts",
            "$older:ATTEMPTED:1", entryFacts[0])

        // While the recovery sits INSIDE the platform call, the newer pass's record lands.
        val newer = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, newer, "newer", "Pinardin newer")) is
            PassJournal.FinishResult.Saved)

        gate.countDown()
        assertTrue(recoveryDone.await(10, TimeUnit.SECONDS))
        Remediation.drainForTests()
        Notifier.onEntry = null                                // the entry seam ends here…

        assertEquals("the recovery's own post went out with the durable attempt behind it",
            "Pinardin older", postedTitles.first())
        assertEquals("the journal momentarily acknowledges the recovery's op",
            older, PassJournal.delivery(c).id)

        // The newer publication then supersedes EVERYTHING — the FINAL shared notification,
        // not just journal ownership, belongs to the newer pass.
        Remediation.publish(c, newer, "newer", request(c, newer, "newer", "Pinardin newer").report,
            unsaved = false)
        Remediation.drainForTests()
        Notifier.postHook = null                               // …the platform seam ends here

        assertEquals("both posts reached the platform", 2, nm.posted)
        assertEquals("the shade shows the NEWER alert", "Pinardin newer", postedTitles.last())
        assertEquals("the journal delivery belongs to the newer pass",
            newer, PassJournal.delivery(c).id)
        assertEquals(newer, PassJournal.alertStateId(c))
        assertEquals(newer, PassJournal.alertPostedId(c))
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
        c.journal.data[PassJournal.KEY_BLOB] as? String ?: ""

    @Test
    fun `cost - permanent fin evidence leaves the journal blob bounded`() {
        val c = ctx()
        val id1 = PassJournal.nextId(c)
        val req1 = request(c, id1, "p$id1")
        assertTrue(PassJournal.finish(c, req1) is PassJournal.FinishResult.Saved)
        finishMany(c, 49)                                   // the visible ring saturates early
        val early = blob(c).length
        finishMany(c, 100)

        val late = blob(c).length
        assertTrue("the blob grew with the fin map ($early → $late)", late < early + 200)
        assertTrue("the finalization evidence lives outside the blob: ${c.journal.data.keys}",
            c.journal.data.keys.any { it.startsWith(PassJournal.FIN_SHARD_PREFIX) })
        assertTrue("the evidence is non-trivial",
            c.journal.data.entries.any {
                it.key.startsWith(PassJournal.FIN_SHARD_PREFIX) && (it.value as String).length > 200
            })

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
        val shardsBefore = c.journal.data.entries
            .filter { it.key.startsWith(PassJournal.FIN_SHARD_PREFIX) }
            .associate { it.key to it.value }
        assertTrue(shardsBefore.isNotEmpty())

        val id6 = PassJournal.nextId(c)
        val req6 = request(c, id6, "p$id6")
        c.journal.failWriteForKeys = setOf(PassJournal.KEY_BLOB)
        assertTrue(PassJournal.finish(c, req6) is PassJournal.FinishResult.Rejected)
        c.journal.failWriteForKeys = emptySet()
        assertEquals("a rejected commit stages nothing durable", shardsBefore,
            c.journal.data.entries
                .filter { it.key.startsWith(PassJournal.FIN_SHARD_PREFIX) }
                .associate { it.key to it.value })

        assertTrue(PassJournal.finish(c, req6) is PassJournal.FinishResult.Saved)
        assertEquals(6, PassJournal.state(c).fixCount)
        PassJournal.resetProcessForTests()
        assertEquals("cold decode agrees", 6, PassJournal.state(c).fixCount)
        assertTrue(PassJournal.finish(c, req6) is PassJournal.FinishResult.Duplicate)
    }
}
