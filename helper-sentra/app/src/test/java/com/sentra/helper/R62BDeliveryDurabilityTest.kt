package com.sentra.helper

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * r62-B (review 59 I4/I5/I6/I7): attempt-specific delivery transition, stale diagnostic
 * publication fence, distinct durability-unconfirmed outcome, and terminal reservation
 * handle cleanup. Every fixture drives the production paths and deterministic latches.
 */
class R62BDeliveryDurabilityTest : R60AHarness() {

    private fun other(c: Context) = Context(c.prefs).apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun recording(c: Context): android.app.NotificationManager =
        android.app.NotificationManager().also { c.notifications = it }

    private fun ownerFiles(c: Context): List<File> =
        File(JournalFiles.dir(c), "owners").listFiles()?.toList() ?: emptyList()

    private fun openOwnerFds(c: Context): Int {
        val owners = File(JournalFiles.dir(c), "owners").canonicalPath
        val fds = File("/proc/self/fd").listFiles() ?: return 0
        return fds.count { fd ->
            try {
                java.nio.file.Files.readSymbolicLink(fd.toPath()).toString().startsWith(owners)
            } catch (_: Throwable) {
                false
            }
        }
    }

    private fun latchPause(): Pair<CountDownLatch, CountDownLatch> {
        val atEntry = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val first = AtomicBoolean(true)
        Notifier.onEntry = {
            if (first.compareAndSet(true, false)) {
                atEntry.countDown()
                resume.await()
            }
        }
        return atEntry to resume
    }

    /* ================================================================== I4 */

    @Test
    fun `i4 - a consumed failed attempt neither authorizes handoff nor accepts an unsolicited ack`() {
        val c = ctx()
        val id = committed(c, "i4-consumed")
        assertTrue(PassJournal.beginDelivery(c, id) is PassJournal.DeliveryClaim.Publish)
        PassJournal.completeDelivery(c, id, PassJournal.DeliveryState.FAILED)
        assertEquals(PassJournal.DeliveryState.FAILED, PassJournal.delivery(c).state)

        assertFalse("a failed, consumed attempt no longer authorizes a handoff",
            PassJournal.deliveryStillAuthorized(c, id))

        val before = JournalFiles.snapshot(c)
        PassJournal.completeDelivery(c, id, PassJournal.DeliveryState.ACCEPTED)
        assertEquals("an unsolicited ACCEPTED cannot consume a failed attempt again",
            PassJournal.DeliveryState.FAILED, PassJournal.delivery(c).state)
        assertEquals("posted proof does not advance from a consumed attempt",
            0L, PassJournal.alertPostedId(c))
        assertEquals("the consumed attempt stays byte-immutable", before, JournalFiles.snapshot(c))
        assertEquals("pending recovery remains", id, PassJournal.pendingAlert(c)?.id)

        // A NEW durable claim is the only way the same id can be acknowledged again.
        assertTrue(PassJournal.beginDelivery(c, id) is PassJournal.DeliveryClaim.Publish)
        assertEquals(2, PassJournal.delivery(c).attempts)
        assertTrue(PassJournal.deliveryStillAuthorized(c, id))
        PassJournal.completeDelivery(c, id, PassJournal.DeliveryState.ACCEPTED)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(c).state)
        assertEquals(id, PassJournal.alertPostedId(c))
    }

    @Test
    fun `i4 - pending recovery agrees with claim eligibility when a newer active id owns alertState`() {
        val c = ctx()
        val older = committed(c, "i4-older")
        edit(c, "delivery", "$older:FAILED:1")
        edit(c, "alertPosted", "0")
        val newer = PassJournal.nextId(c)                  // reserved active identity
        edit(c, "alertState", newer.toString())

        val claim = PassJournal.beginDelivery(c, older)
        assertTrue("a newer issued identity supersedes the older claim: $claim",
            claim is PassJournal.DeliveryClaim.Skip)
        assertNull("pending recovery must not offer what a claim rejects",
            PassJournal.pendingAlert(c))
    }

    /* ================================================================== I5 */

    @Test
    fun `i5 - paused identity-less diagnostic never replaces a newer accepted publication`() {
        val c = ctx()
        val nm = recording(c)
        val newer = committed(c, "i5-newer")
        val newerReq = request(c, newer, "newer").report.copy(
            title = "Pinardin newer", body = "newer accepted body"
        )
        val (atEntry, resume) = latchPause()
        val diagReport = request(c, 0L, "diag").report.copy(
            title = "Pinardin old diagnostic", body = "old unsaved body", saved = false
        )
        val diag = Thread {
            Remediation.publish(c, 0L, "diag", diagReport, unsaved = true)
        }.apply { start() }
        assertTrue("the identity-less diagnostic parked at notifier entry",
            atEntry.await(10, TimeUnit.SECONDS))

        Remediation.publish(c, newer, "newer", newerReq, unsaved = false)
        assertEquals("Pinardin newer", nm.current?.contentTitle)
        assertEquals(newer, PassJournal.delivery(c).id)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(c).state)

        resume.countDown()
        diag.join(10_000)
        Notifier.onEntry = null
        assertFalse("the diagnostic publisher finished", diag.isAlive)

        assertEquals("the diagnostic did not overwrite the visible newer alert",
            "Pinardin newer", nm.current?.contentTitle)
        assertEquals("the production handoff record still names the newer alert",
            "Pinardin newer", Notifier.lastPosted?.title)
        assertEquals("only the newer publication reached the platform",
            listOf("notify:4102"), nm.ops)
        assertEquals("durable delivery still reports the newer accepted pass",
            newer to PassJournal.DeliveryState.ACCEPTED,
            PassJournal.delivery(c).id to PassJournal.delivery(c).state)
    }

    @Test
    fun `i5 - paused same-id publisher cannot acknowledge a newer failed retry`() {
        val c = ctx()
        val nm = recording(c)
        val older = committed(c, "i5-older")
        Remediation.publish(c, older, "older", request(c, older, "older").report.copy(
            title = "Pinardin older", body = "older accepted body"
        ), unsaved = false)
        assertEquals("Pinardin older", nm.current?.contentTitle)

        val id = committed(c, "i5-retry")
        val retryReport = request(c, id, "retry").report.copy(
            title = "Pinardin retry", body = "retry body"
        )
        val (atEntry, resume) = latchPause()
        val first = AtomicInteger(0)
        Notifier.postHook = { _, _, _, _, _ ->
            when (first.incrementAndGet()) {
                1 -> Notifier.Delivery.FAILED
                else -> Notifier.Delivery.ACCEPTED
            }
        }
        val paused = Thread {
            Remediation.publish(c, id, "attempt-1", retryReport, unsaved = false)
        }.apply { start() }
        assertTrue("the first attempt parked before its handoff",
            atEntry.await(10, TimeUnit.SECONDS))
        assertEquals(1, PassJournal.delivery(c).attempts)
        assertEquals(PassJournal.DeliveryState.ATTEMPTED, PassJournal.delivery(c).state)

        // The second claim for the SAME id fails at the platform while the first is parked.
        Remediation.publish(c, id, "attempt-2", retryReport, unsaved = false)
        assertEquals("the second attempt reached the platform and failed",
            1, first.get())
        assertEquals(PassJournal.DeliveryState.FAILED, PassJournal.delivery(c).state)
        assertEquals(2, PassJournal.delivery(c).attempts)
        assertEquals("the failed retry did not replace the older visible alert",
            "Pinardin older", nm.current?.contentTitle)

        resume.countDown()
        paused.join(10_000)
        Notifier.onEntry = null
        Notifier.postHook = null
        assertFalse("the paused publisher finished", paused.isAlive)

        assertEquals("the stale attempt did not reach the platform after the failed retry",
            1, first.get())
        assertEquals("the final manager object stays the older accepted alert",
            "Pinardin older", nm.current?.contentTitle)
        assertEquals("the failed second attempt stays FAILED and unconsumed by the stale ack",
            id to PassJournal.DeliveryState.FAILED,
            PassJournal.delivery(c).id to PassJournal.delivery(c).state)
        assertEquals("both claims remain counted", 2, PassJournal.delivery(c).attempts)
        assertEquals("no posted proof was fabricated for the retried pass",
            older, PassJournal.alertPostedId(c))
        assertEquals("recovery still offers the failed pass", id, PassJournal.pendingAlert(c)?.id)
    }

    /* ================================================================== I6 */

    @Test
    fun `i6 - durability-unconfirmed finish stays distinct in report notification delivery and dashboard`() {
        val c = ctx()
        val nm = recording(c)
        val armed = AtomicBoolean(true)
        FileJournal.faults.onStagingForTests = { staged ->
            val image = File(staged, FileJournal.IMAGE_NAME)
            if (image.isFile && image.readText().contains("\ndoneId=") &&
                armed.compareAndSet(true, false)
            ) {
                FileJournal.faults.failParentDirFsyncOnce = true
            }
        }
        val result = try {
            Remediation.run(c, "r62b-barrier", force = true)
        } finally {
            FileJournal.faults.onStagingForTests = null
            FileJournal.faults.failParentDirFsyncOnce = false
        }
        assertTrue("the completion path returns a completed attempt: $result",
            result is Remediation.PassResult.Completed)
        val completed = result as Remediation.PassResult.Completed
        assertFalse("durability-unconfirmed is not confirmed saved", completed.report.saved)
        assertTrue("the report carries the distinct unconfirmed outcome",
            completed.report.durabilityUnconfirmed)
        val id = completed.report.passId
        assertTrue(id > 0L)
        assertEquals("the readable completion is still present", id,
            PassJournal.state(c).completed?.id)

        val alert = Notifier.lastAttemptedAlert
        assertNotNull("the production path published the outcome", alert)
        assertTrue("the alert says durability is unconfirmed: ${alert!!.second}",
            alert.second.contains("durability unconfirmed"))
        assertFalse("the alert does not claim certain absence: ${alert.second}",
            alert.second.contains("Result not saved"))

        val d = PassJournal.delivery(c)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, d.state)
        assertTrue("the delivery record keeps the uncertainty", d.unsaved)
        assertTrue("the delivery record carries the distinct unconfirmed fact",
            d.durabilityUnconfirmed)

        val dash = PassJournal.dashboard(c)
        assertTrue("the dashboard keeps the uncertainty instead of clearing it on a readable record",
            dash.unsaved)
        assertTrue("the dashboard exposes the distinct unconfirmed outcome",
            dash.durabilityUnconfirmed)
        assertEquals(id, dash.unsavedPassId)
        val lines = MainActivity.ConsoleDurability.of(dash).warnLines(dash)
        assertTrue("the dashboard wording says unconfirmed: $lines",
            lines.any { it.contains("durability unconfirmed") })
        assertFalse("the dashboard wording does not claim certain absence: $lines",
            lines.any { it.contains("Result not saved") })
        assertFalse("the dashboard wording does not claim confirmed durability: $lines",
            lines.any { it.contains("still recorded") || it.contains("is on record") })

        val cold = cold(c)
        val cd = PassJournal.delivery(cold)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, cd.state)
        assertTrue("unconfirmed delivery survives cold reload", cd.durabilityUnconfirmed)
        assertTrue("unsaved delivery fact survives cold reload", cd.unsaved)
        val coldDash = PassJournal.dashboard(cold)
        assertTrue("cold dashboard preserves the distinct unconfirmed outcome",
            coldDash.durabilityUnconfirmed && coldDash.unsaved)
    }

    /* ================================================================== I7 */

    @Test
    fun `i7 - indeterminate finish closes its concluded local owner handle on replay`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        FileJournal.faults.failParentDirFsyncOnce = true
        val result = PassJournal.finish(c, request(c, id, "i7-indeterminate"))
        FileJournal.faults.failParentDirFsyncOnce = false
        assertTrue("the barrier fault leaves the finish indeterminate: $result",
            result is PassJournal.FinishResult.Indeterminate)
        assertEquals("the published completion is readable", id,
            PassJournal.state(c).completed?.id)
        assertTrue("the durable reservation concluded",
            JournalFiles.image(c)!!.lineSequence().single { it.startsWith("res=") } == "res=")
        assertFalse("no ownership entry survives", JournalFiles.image(c)!!.lineSequence()
            .any { it.startsWith("owners=") && it.substringAfter("owners=").isNotBlank() })
        assertEquals("the concluded local owner handle is closed immediately", 0, ownerFiles(c).size)
        assertFalse("inFlight is cleared for the concluded pass", PassJournal.dashboard(c).inFlight)
        assertEquals("no owner descriptor remains open", 0, openOwnerFds(c))

        assertTrue("a duplicate replay is answered from the durable record",
            PassJournal.finish(c, request(c, id, "i7-indeterminate")) is
                PassJournal.FinishResult.Duplicate)
        assertEquals("duplicate replay leaves no owner handle", 0, ownerFiles(c).size)
        assertFalse(PassJournal.dashboard(c).inFlight)

        assertTrue(PassJournal.reconcile(c, Long.MAX_VALUE))
        assertEquals("reconcile leaves no owner handle", 0, ownerFiles(c).size)
        assertEquals("reconcile leaves no owner descriptor", 0, openOwnerFds(c))
        assertFalse(PassJournal.dashboard(c).inFlight)
    }

    @Test
    fun `i7 - repeated indeterminate finishes never accumulate owner handles`() {
        val c = ctx()
        repeat(5) { i ->
            val id = PassJournal.nextId(c)
            FileJournal.faults.failParentDirFsyncOnce = true
            val result = PassJournal.finish(c, request(c, id, "i7-repeat-$i"))
            FileJournal.faults.failParentDirFsyncOnce = false
            assertTrue("finish $i is indeterminate: $result",
                result is PassJournal.FinishResult.Indeterminate)
            assertEquals("finish $i closed its owner handle", 0, ownerFiles(c).size)
            assertFalse("finish $i cleared inFlight", PassJournal.dashboard(c).inFlight)
            assertTrue(PassJournal.reconcile(c, Long.MAX_VALUE))
        }
        assertEquals("no owner files accumulated across repetitions", 0, ownerFiles(c).size)
        assertEquals("no owner descriptors accumulated", 0, openOwnerFds(c))
        assertFalse(PassJournal.dashboard(c).inFlight)
    }

    @Test
    fun `i7 - closing a concluded indeterminate handle preserves an unrelated live reservation`() {
        val c = ctx()
        val first = PassJournal.nextId(c)
        val second = PassJournal.nextId(c)
        assertEquals("two live reservations own two handles", 2, ownerFiles(c).size)

        FileJournal.faults.failParentDirFsyncOnce = true
        val result = PassJournal.finish(c, request(c, first, "i7-first"))
        FileJournal.faults.failParentDirFsyncOnce = false
        assertTrue("the first finish is indeterminate: $result",
            result is PassJournal.FinishResult.Indeterminate)

        assertEquals("only the concluded handle is closed", 1, ownerFiles(c).size)
        assertTrue("the unrelated live reservation still has its handle",
            JournalFiles.image(c)!!.lineSequence().single { it.startsWith("owners=") }
                .contains("$second:"))
        assertTrue("the live second reservation is still fenced by its owner",
            PassJournal.finish(other(c), request(other(c), second, "foreign")) is
                PassJournal.FinishResult.NotStarted)
        assertTrue(PassJournal.finish(c, request(c, second, "i7-second")) is
            PassJournal.FinishResult.Saved)
        assertEquals("both handles eventually close", 0, ownerFiles(c).size)
        assertEquals(0, openOwnerFds(c))
    }
}
