package com.sentra.helper

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * r61-B (review 58 H6): the durable claim fences the platform handoff. Independent
 * publishers interleave at the latch before the handoff; an older in-flight handoff must
 * never become the final visible manager state, and the durable ordering must agree with
 * the manager after a cold reload.
 */
class R61BPublicationFenceTest : R60AHarness() {

    private fun other(c: Context) = Context(c.prefs).apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun titled(c: Context, id: Long, source: String, title: String): PassJournal.Finish {
        val req = request(c, id, source)
        return req.copy(
            report = req.report.copy(title = title),
            line = req.line
        )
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

    @Test
    fun `h6 - notify vs notify latch keeps the newer publisher as the final manager object`() {
        val a = ctx()
        val b = other(a)
        val nm = android.app.NotificationManager()
        a.notifications = nm
        b.notifications = nm
        val older = PassJournal.nextId(a)
        assertTrue(PassJournal.finish(a, titled(a, older, "older", "Pinardin older")) is
            PassJournal.FinishResult.Saved)
        val (atEntry, resume) = latchPause()
        val olderReq = request(a, older, "older").report.copy(title = "Pinardin older")
        val olderPublisher = Thread {
            Remediation.publish(a, older, "recovery", olderReq, unsaved = false)
        }.apply { start() }
        assertTrue("the older publisher parked after its durable claim",
            atEntry.await(10, TimeUnit.SECONDS))
        assertEquals("the older claim is durable before the handoff",
            older, PassJournal.delivery(a).id)
        assertEquals(PassJournal.DeliveryState.ATTEMPTED, PassJournal.delivery(a).state)
        // While the older publisher is parked after its claim, a newer pass completes.
        val newer = PassJournal.nextId(a)
        assertTrue(PassJournal.finish(a, titled(a, newer, "newer", "Pinardin newer")) is
            PassJournal.FinishResult.Saved)

        // Independent publisher: newer completion, newer body, same notification id.
        val newerReq = request(b, newer, "newer").report.copy(title = "Pinardin newer")
        Remediation.publish(b, newer, "newer", newerReq, unsaved = false)
        assertEquals("the newer publisher reached the manager first",
            listOf("notify:4102"), nm.ops)
        assertEquals("Pinardin newer", nm.current?.contentTitle)
        assertEquals(newer, PassJournal.delivery(a).id)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(a).state)
        assertEquals(newer, PassJournal.alertPostedId(a))
        assertNull(PassJournal.pendingAlert(a))

        resume.countDown()
        olderPublisher.join(10_000)
        Notifier.onEntry = null
        assertFalse("the older publisher finished", olderPublisher.isAlive)

        assertEquals("the older handoff never overwrote the newer visible alert",
            listOf("notify:4102"), nm.ops)
        assertEquals("the manager's final object is the newer body",
            "Pinardin newer", nm.current?.contentTitle)
        assertEquals("the production handoff record agrees",
            "Pinardin newer", Notifier.lastPosted?.title)
        assertEquals("durable ordering is still the newer pass",
            newer to PassJournal.DeliveryState.ACCEPTED,
            PassJournal.delivery(a).id to PassJournal.delivery(a).state)
        assertEquals(newer, PassJournal.alertPostedId(a))
        assertNull(PassJournal.pendingAlert(a))

        val cold = cold(a)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(cold).state)
        assertEquals(newer, PassJournal.delivery(cold).id)
        assertEquals(newer, PassJournal.alertPostedId(cold))
        assertNull(PassJournal.pendingAlert(cold))
    }

    @Test
    fun `h6 - notify vs cancel latch keeps the newer cancellation as the final manager state`() {
        val a = ctx()
        val b = other(a)
        val nm = android.app.NotificationManager()
        a.notifications = nm
        b.notifications = nm
        val older = PassJournal.nextId(a)
        assertTrue(PassJournal.finish(a, titled(a, older, "older", "Pinardin older")) is
            PassJournal.FinishResult.Saved)

        val (atEntry, resume) = latchPause()
        val olderReq = request(a, older, "older").report.copy(title = "Pinardin older")
        val olderPublisher = Thread {
            Remediation.publish(a, older, "recovery", olderReq, unsaved = false)
        }.apply { start() }
        assertTrue("the older publisher parked after its durable claim",
            atEntry.await(10, TimeUnit.SECONDS))
        // While the older publisher is parked after its claim, a newer quiet pass cancels.
        val newer = PassJournal.nextId(a)
        val cancelTitle = "Pinardin newer"
        val newerFinish = titled(a, newer, "newer", cancelTitle).let {
            it.copy(report = it.report.copy(action = Reporter.Action.CANCEL_AND_QUIET))
        }
        assertTrue(PassJournal.finish(a, newerFinish) is PassJournal.FinishResult.Saved)

        // Independent publisher: newer quiet pass cancels the shared notification.
        val newerReq = request(b, newer, "newer").report.copy(
            title = cancelTitle, action = Reporter.Action.CANCEL_AND_QUIET
        )
        Remediation.publish(b, newer, "newer", newerReq, unsaved = false)
        assertEquals("the newer cancellation reached the manager",
            listOf("cancel:4102"), nm.ops)
        assertNull("the shared slot is cancelled", nm.current)
        assertEquals(0, nm.posted)
        assertEquals(newer, PassJournal.delivery(a).id)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(a).state)
        assertEquals(newer, PassJournal.alertPostedId(a))
        assertNull(PassJournal.pendingAlert(a))

        resume.countDown()
        olderPublisher.join(10_000)
        Notifier.onEntry = null
        assertFalse("the older publisher finished", olderPublisher.isAlive)

        assertEquals("the older alert was not posted after the cancellation",
            listOf("cancel:4102"), nm.ops)
        assertNull("the final manager slot stays cancelled", nm.current)
        assertEquals(0, nm.posted)
        assertEquals(1, nm.cancelled)
        assertEquals(newer to PassJournal.DeliveryState.ACCEPTED,
            PassJournal.delivery(a).id to PassJournal.delivery(a).state)
        assertEquals(newer, PassJournal.alertPostedId(a))
        assertNull(PassJournal.pendingAlert(a))

        val cold = cold(a)
        assertEquals(newer, PassJournal.delivery(cold).id)
        assertEquals(newer, PassJournal.alertPostedId(cold))
        assertNull(PassJournal.pendingAlert(cold))
    }
}
