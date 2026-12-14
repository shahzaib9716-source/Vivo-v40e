package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * r60-A (review 57 G7): ONE enforced delivery transition model at every boundary.
 *
 * Every tuple below is a READABLE, re-vouched generation (never a decode error), driven through
 * the real [Remediation.recover] with a recording NotificationManager: an invalid or unreadable
 * tuple must produce ZERO platform calls, while the valid control really posts 4102. Migration
 * may keep only the evidence that exists — it never invents an attempt or a posted watermark —
 * and an accepted acknowledgement is monotonic.
 */
class R60ADeliveryModelTest : R60AHarness() {

    /** A completed pass whose alert is still owed: one durable attempt, nothing posted. */
    private fun pendingCompletion(source: String): android.content.Context {
        val c = ctx()
        val id = committed(c, source)
        edit(c, "delivery", "$id:ATTEMPTED:1")
        edit(c, "alertPosted", "0")
        assertEquals(id, PassJournal.alertStateId(c))
        return c
    }

    private fun recording(c: android.content.Context): android.app.NotificationManager =
        android.app.NotificationManager().also { c.notifications = it }

    @Test
    fun `g7 - control - a genuinely pending alert is recovered through the Publish-only guard`() {
        val c = pendingCompletion("control")
        val nm = recording(c)
        PassJournal.resetProcessForTests()

        Remediation.recover(c)
        assertEquals("the valid pending record really reaches the platform",
            listOf("notify:4102"), nm.ops)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(c).state)
    }

    @Test
    fun `g7 - recovery publishes nothing for identity and watermark contradictions`() {
        val cases = linkedMapOf(
            "zero identity with a failed attempt" to listOf(
                "delivery" to "0:FAILED:1"),
            "zero identity with an accepted state" to listOf(
                "delivery" to "0:ACCEPTED:1"),
            "an identity this store never issued" to listOf(
                "delivery" to "123:FAILED:1"),
            "an accepted identity this store never issued" to listOf(
                "delivery" to "123:ACCEPTED:1", "alertPosted" to "123"),
            "posted watermark beside a pending attempt" to listOf(
                "delivery" to "1000001:FAILED:1", "alertPosted" to "1000001"),
            "posted watermark beside an unconfirmed attempt" to listOf(
                "delivery" to "1000001:UNCONFIRMED:2", "alertPosted" to "1000001"),
            "posted watermark that was never issued" to listOf(
                "delivery" to "0:NONE:0", "alertPosted" to "123"),
            "an accepted state with no attempt evidence" to listOf(
                "delivery" to "1000001:ACCEPTED:0", "alertPosted" to "0"),
            "attempts above the cap" to listOf(
                "delivery" to "1000001:FAILED:99", "alertPosted" to "0")
        )
        for ((name, edits) in cases) {
            val c = pendingCompletion(name)
            edits.forEach { (key, value) -> edit(c, key, value) }
            val nm = recording(c)
            PassJournal.resetProcessForTests()

            Remediation.recover(c)
            assertEquals("$name: recovery must not touch the platform (${nm.ops})",
                emptyList<String>(), nm.ops)
            assertEquals("$name: no notification was posted", 0, nm.posted)
        }
    }

    @Test
    fun `g7 - recovery publishes nothing without complete history`() {
        for ((name, history) in listOf(
            "separator-only history" to "",
            "explicitly unknown history" to ""
        )) {
            val c = pendingCompletion(name)
            if (name.startsWith("separator")) edit(c, "history", history)
            else edit(c, "historyKnown", "0")
            val nm = recording(c)
            PassJournal.resetProcessForTests()

            Remediation.recover(c)
            assertEquals("$name: incomplete history authorizes no recovery publication (${nm.ops})",
                emptyList<String>(), nm.ops)
            assertTrue("$name: a claim on incomplete evidence is unreadable",
                PassJournal.beginDelivery(c, 1_000_001L) is PassJournal.DeliveryClaim.Unreadable)
        }
    }

    @Test
    fun `g7 - an accepted acknowledgement is monotonic against a later failure`() {
        val c = ctx()
        val id = committed(c, "monotonic")
        val other = android.content.Context(c.prefs)

        assertTrue(PassJournal.beginDelivery(c, id) is PassJournal.DeliveryClaim.Publish)
        assertTrue("a second concurrent claimant records its own durable attempt",
            PassJournal.beginDelivery(other, id) is PassJournal.DeliveryClaim.Publish)
        PassJournal.completeDelivery(c, id, PassJournal.DeliveryState.ACCEPTED)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(c).state)

        PassJournal.completeDelivery(other, id, PassJournal.DeliveryState.FAILED)
        assertEquals("a later failure cannot relabel an accepted delivery",
            PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(c).state)
        assertEquals("both attempts remain recorded", 2, PassJournal.delivery(c).attempts)
        assertEquals(id, PassJournal.alertPostedId(c))

        val cold = cold(c)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(cold).state)
        assertEquals(id, PassJournal.alertPostedId(cold))
    }

    @Test
    fun `g7 - migration invents neither an attempt nor a posted watermark`() {
        val source = ctx()
        val id = committed(source, "migration")
        val realImage = JournalFiles.image(source)!!
        val fin = JournalFiles.dir(source).walkTopDown().first { it.name.startsWith("fin_") }.readText().replace("\n", ",")
        val predecessor = Regex("^3\n").replace(realImage, "1\n")
            .replace(Regex("(?m)^finPages=.*$"), "fin=$fin")
            .replace(Regex("(?m)^delivery=.*$"), "delivery=$id:ACCEPTED:0")
            .replace(Regex("(?m)^alertPosted=.*$"), "alertPosted=0")

        val c = ctx()
        JournalFiles.seedPredecessor(c, predecessor)
        PassJournal.resetProcessForTests()

        val d = PassJournal.delivery(c)
        assertEquals("no attempts and no posted evidence means no accepted delivery",
            PassJournal.DeliveryState.NONE, d.state)
        assertEquals("no attempt was fabricated", 0, d.attempts)
        assertEquals("no posted watermark was fabricated", 0L, PassJournal.alertPostedId(c))
        assertEquals("the completion itself is still adopted", 1, PassJournal.state(c).fixCount)
        assertTrue("the alert intent survives, so a genuine publication is still possible",
            PassJournal.pendingAlert(c)?.id == id)
    }

    @Test
    fun `g7 - migration keeps posted evidence without inventing a new attempt count source`() {
        val source = ctx()
        val id = committed(source, "migration2")
        val realImage = JournalFiles.image(source)!!
        val fin = JournalFiles.dir(source).walkTopDown().first { it.name.startsWith("fin_") }.readText().replace("\n", ",")
        val predecessor = Regex("^3\n").replace(realImage, "1\n")
            .replace(Regex("(?m)^finPages=.*$"), "fin=$fin")
            .replace(Regex("(?m)^delivery=.*$"), "delivery=$id:FAILED:1")

        val c = ctx()
        JournalFiles.seedPredecessor(c, predecessor)
        PassJournal.resetProcessForTests()

        val d = PassJournal.delivery(c)
        assertEquals("the recorded failure is kept as a failure, never promoted to accepted",
            PassJournal.DeliveryState.FAILED, d.state)
        assertEquals(1, d.attempts)
        assertEquals("a pending attempt cannot sit on top of the posted watermark",
            0L, PassJournal.alertPostedId(c))
        assertTrue("the owed alert is still recoverable", PassJournal.pendingAlert(c)?.id == id)
    }
}
