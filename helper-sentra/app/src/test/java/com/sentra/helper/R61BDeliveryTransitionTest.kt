package com.sentra.helper

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * r61-B (review 58 H5): ONE enforced delivery transition model across decode, migration,
 * claim, acknowledgement and recovery; identity-less/unsaved diagnostics have a separate
 * truthful representation; acknowledgements must reference a real durable claim.
 */
class R61BDeliveryTransitionTest : R60AHarness() {

    private fun other(c: Context) = Context(c.prefs).apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun recording(c: Context): android.app.NotificationManager =
        android.app.NotificationManager().also { c.notifications = it }

    private fun predecessorBlob(
        delivery: String,
        alertPosted: String = "0",
        alertState: String? = null
    ): Pair<String, Long> {
        val source = ctx()
        val id = committed(source, "predecessor-source")
        val realImage = JournalFiles.image(source)!!
        val fin = JournalFiles.dir(source).walkTopDown()
            .first { it.name.startsWith("fin_") }.readText().replace("\n", ",")
        val lines = JournalFiles.image(source)!!.lines().toMutableList()
        lines[0] = PassJournal.MAGIC_V2
        val replaced = lines.map { line ->
            when {
                line.startsWith("finPages=") -> "fin=${fin.replace("\n", ",")}"
                line.startsWith("delivery=") -> "delivery=$delivery"
                line.startsWith("alertPosted=") -> "alertPosted=$alertPosted"
                alertState != null && line.startsWith("alertState=") -> "alertState=$alertState"
                else -> line
            }
        }.joinToString("\n")
        return replaced to id
    }

    private fun migrated(
        delivery: String,
        alertPosted: String = "0",
        alertState: String? = null
    ): Pair<Context, Long> {
        val (blob, id) = predecessorBlob(delivery, alertPosted, alertState)
        val c = ctx()
        JournalFiles.seedPredecessor(c, blob)
        PassJournal.resetProcessForTests()
        return c to id
    }

    /* ================================================================== strict sweep */

    @Test
    fun `h5 - every zero-identity non-NONE delivery tuple is a strict decode refusal`() {
        val states = listOf("ATTEMPTED", "FAILED", "UNCONFIRMED", "ACCEPTED", "NONE")
        for (state in states) {
            for (attempts in listOf(0, 1, 2, 3, 4)) {
                for (posted in listOf("0", "123", "1000001")) {
                    for (alert in listOf("0", "123", "1000001")) {
                        val c = ctx()
                        val id = committed(c, "sweep")
                        edit(c, "delivery", "0:$state:$attempts")
                        edit(c, "alertPosted", posted)
                        edit(c, "alertState", alert)
                        val cold = cold(c)
                        val nm = recording(cold)
                        Remediation.recover(cold)
                        val invalid = state != "NONE" || attempts != 0
                        if (invalid) {
                            assertTrue(
                                "0:$state:$attempts posted=$posted alert=$alert must be refused on load",
                                PassJournal.startPass(cold, 9_000L) is PassJournal.StartResult.Refused
                            )
                            assertTrue("identity-less tuple must not post (${nm.ops})", nm.ops.isEmpty())
                        }
                        assertTrue(id > 0L)
                    }
                }
            }
        }
    }

    @Test
    fun `h5 - invalid positive-identity tuples neither load nor authorize a Publish claim`() {
        val id = 1_000_001L
        val invalid = listOf(
            "NONE with a positive identity" to listOf("delivery" to "$id:NONE:0"),
            "NONE with attempts" to listOf("delivery" to "0:NONE:2"),
            "accepted without attempts" to listOf("delivery" to "$id:ACCEPTED:0"),
            "failed without attempts" to listOf("delivery" to "$id:FAILED:0"),
            "attempts above the cap" to listOf("delivery" to "$id:FAILED:4"),
            "accepted without posted proof" to listOf(
                "delivery" to "$id:ACCEPTED:1", "alertPosted" to "0"),
            "pending attempt already posted" to listOf(
                "delivery" to "$id:FAILED:1", "alertPosted" to id.toString()),
            "unissued delivery identity" to listOf(
                "delivery" to "123:FAILED:1", "alertPosted" to "0"),
            "unissued accepted identity" to listOf(
                "delivery" to "123:ACCEPTED:1", "alertPosted" to "123"),
            "unissued alert intent" to listOf(
                "delivery" to "$id:FAILED:1", "alertState" to "2000000", "alertPosted" to "0",
                "last" to "2000000"),
            "unissued posted watermark" to listOf(
                "delivery" to "0:NONE:0", "alertPosted" to "123"),
            "alert intent below the completion" to listOf(
                "delivery" to "$id:FAILED:1", "alertState" to "0", "alertPosted" to "0"),
            "delivery identity above the floor" to listOf(
                "delivery" to "1000002:FAILED:1", "alertState" to "1000002", "last" to "1000002")
        )
        for ((name, edits) in invalid) {
            val c = ctx()
            committed(c, "sweep-positive")
            edits.forEach { (key, value) -> edit(c, key, value) }
            val cold = cold(c)
            val nm = recording(cold)
            Remediation.recover(cold)
            assertTrue("$name: the invalid tuple must be refused on load",
                PassJournal.startPass(cold, 9_000L) is PassJournal.StartResult.Refused)
            assertTrue("$name: invalid tuple must not publish (${nm.ops})", nm.ops.isEmpty())
            val claim = PassJournal.beginDelivery(cold, id)
            assertFalse("$name: invalid tuple never authorizes Publish: $claim",
                claim is PassJournal.DeliveryClaim.Publish)
        }
    }

    @Test
    fun `h5 - a live record with a reserved-role pending delivery must be marked diagnostic`() {
        val c = ctx()
        val id = PassJournal.nextId(c)                      // reserved, no completion
        edit(c, "delivery", "$id:FAILED:1")
        edit(c, "alertState", id.toString())
        edit(c, "alertPosted", "0")
        assertTrue("reserved-role delivery without the diagnostic marker is refused",
            refusedCold(c))

        // The production claim writes the truthful diagnostic marker itself.
        val valid = ctx()
        val reserved = PassJournal.nextId(valid)
        assertTrue(PassJournal.beginDelivery(valid, reserved) is PassJournal.DeliveryClaim.Publish)
        assertTrue(PassJournal.delivery(valid).unsaved)
        assertTrue("the encoded diagnostic record round-trips",
            PassJournal.startPass(cold(valid), 10_000L) is PassJournal.StartResult.Started ||
                PassJournal.delivery(cold(valid)).id == reserved)
    }

    @Test
    fun `h5 - active and retired pending tuples without the diagnostic marker are refused`() {
        for (retired in listOf(false, true)) {
            for (state in listOf("ATTEMPTED", "FAILED", "UNCONFIRMED")) {
                val c = ctx()
                val id = PassJournal.nextId(c)
                if (retired) {
                    PassJournal.resetProcessForTests()
                    assertTrue("the dead reservation retires",
                        PassJournal.reconcile(c, 5_000L))
                }
                edit(c, "delivery", "$id:$state:1")
                edit(c, "alertState", id.toString())
                edit(c, "alertPosted", "0")
                assertTrue("$state retired=$retired without a diagnostic marker is refused",
                    refusedCold(c))
                val cold = cold(c)
                val nm = recording(cold)
                Remediation.recover(cold)
                assertTrue("$state retired=$retired must not publish (${nm.ops})", nm.ops.isEmpty())
                assertFalse("$state retired=$retired must not authorize Publish",
                    PassJournal.beginDelivery(cold, id) is PassJournal.DeliveryClaim.Publish)
            }
        }
    }

    /* ================================================================== acknowledgement */

    @Test
    fun `h5 - an unsolicited acknowledgement never fabricates an attempt or posted watermark`() {
        val c = ctx()
        val id = committed(c, "no-claim")
        val before = JournalFiles.snapshot(c)

        PassJournal.completeDelivery(c, id, PassJournal.DeliveryState.ACCEPTED)
        assertEquals("no claim => no accepted delivery", PassJournal.DeliveryState.NONE,
            PassJournal.delivery(c).state)
        assertEquals(0, PassJournal.delivery(c).attempts)
        assertEquals(0L, PassJournal.alertPostedId(c))
        assertEquals("an unsolicited acknowledgement wrote nothing", before, JournalFiles.snapshot(c))

        // Positive control: after a real durable claim, the acknowledgement records it.
        assertTrue(PassJournal.beginDelivery(c, id) is PassJournal.DeliveryClaim.Publish)
        PassJournal.completeDelivery(c, id, PassJournal.DeliveryState.ACCEPTED)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(c).state)
        assertEquals(1, PassJournal.delivery(c).attempts)
        assertEquals(id, PassJournal.alertPostedId(c))
    }

    @Test
    fun `h5 - a real accepted unsaved diagnostic is recorded truthfully and survives cold load`() {
        val c = ctx()
        val id = PassJournal.nextId(c)                      // reserved: its result never saved
        val nm = recording(c)
        val req = request(c, id, "unsaved")
        Remediation.publish(c, id, "unsaved", req.report, unsaved = true)

        assertEquals("the unsaved diagnostic really posted", listOf("notify:4102"), nm.ops)
        val d = PassJournal.delivery(c)
        assertEquals("accepted unsaved diagnostic is not left ATTEMPTED",
            PassJournal.DeliveryState.ACCEPTED, d.state)
        assertEquals(id, d.id)
        assertEquals(1, d.attempts)
        assertTrue("the unsaved diagnostic is represented separately", d.unsaved)
        assertEquals("its posted proof is truthful", id, PassJournal.alertPostedId(c))
        assertNull("an unsaved pass has no completion to recover", PassJournal.pendingAlert(c))

        val cold = cold(c)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(cold).state)
        assertTrue(PassJournal.delivery(cold).unsaved)
        assertEquals(id, PassJournal.alertPostedId(cold))
    }

    /* ================================================================== migration */

    @Test
    fun `h5 - migration does not turn NONE with an identity into a fabricated failed attempt`() {
        val (c, id) = migrated(delivery = "1000001:NONE:0", alertPosted = "0")
        val d = PassJournal.delivery(c)
        assertEquals("NONE stays NONE", PassJournal.DeliveryState.NONE, d.state)
        assertEquals("no attempt is synthesized", 0, d.attempts)
        assertEquals(0L, PassJournal.alertPostedId(c))
        assertEquals(id, PassJournal.alertStateId(c))
    }

    @Test
    fun `h5 - migration preserves a posted watermark beside a failed tuple and never reposts`() {
        val (c, id) = migrated(delivery = "1000001:FAILED:1", alertPosted = "1000001")
        assertEquals("the posted watermark is never reduced", id, PassJournal.alertPostedId(c))
        assertEquals("posted proof wins over the contradictory failure",
            PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(c).state)
        assertFalse("a posted pass is no longer pending", PassJournal.delivery(c).pending)
        assertNull("nothing is owed once posted", PassJournal.pendingAlert(c))

        val nm = recording(c)
        Remediation.recover(c)
        assertTrue("posted evidence is not reposted (${nm.ops})", nm.ops.isEmpty())
        assertEquals(id, PassJournal.alertPostedId(cold(c)))
    }

    @Test
    fun `h5 - migration keeps identity-less and unissued tuples out of recovery`() {
        for (delivery in listOf(
            "0:FAILED:1", "0:ATTEMPTED:1", "0:UNCONFIRMED:1", "0:ACCEPTED:1",
            "123:FAILED:1", "123:ACCEPTED:1", "123:ATTEMPTED:1", "123:UNCONFIRMED:1"
        )) {
            val posted = if (delivery.contains("ACCEPTED")) "123" else "0"
            val (c, id) = migrated(delivery = delivery, alertPosted = posted)
            val nm = recording(c)
            Remediation.recover(c)
            assertTrue("$delivery: invalid legacy tuple must not post 4102 (${nm.ops})",
                nm.ops.isEmpty())
            assertEquals("$delivery: separated from live delivery state",
                PassJournal.DeliveryState.NONE, PassJournal.delivery(c).state)
            assertEquals("$delivery: no attempt fabricated in live state",
                0, PassJournal.delivery(c).attempts)
            assertNull("$delivery: invalid diagnostic authorizes no recovery",
                PassJournal.pendingAlert(c))
            assertNotNull("$delivery: diagnostic representation is kept",
                PassJournal.deliveryDiagnostic(c))
            // Cold reload must accept the migrated record (the diagnostic round-trips).
            val cold = cold(c)
            assertNotNull("$delivery: diagnostic survives the cold load",
                PassJournal.deliveryDiagnostic(cold))
            assertEquals(id, PassJournal.alertStateId(cold))
        }
    }

    @Test
    fun `h5 - an unissued alert intent is normalized so recovery and claim agree`() {
        val (c, id) = migrated(
            delivery = "1000001:FAILED:1",
            alertPosted = "0",
            alertState = "2000000"
        )
        assertEquals("the unissued intent watermark is replaced by a real issued intent",
            id, PassJournal.alertStateId(c))
        val pending = PassJournal.pendingAlert(c)
        assertNotNull("a valid completion with a real intent is recoverable", pending)
        assertEquals(id, pending!!.id)
        val claim = PassJournal.beginDelivery(c, id)
        assertTrue("the claim agrees with recovery: $claim",
            claim is PassJournal.DeliveryClaim.Publish)
        val nm = recording(c)
        Remediation.recover(c)
        assertEquals("one truthful publication", listOf("notify:4102"), nm.ops)
    }

    @Test
    fun `h5 - every invalid migration tuple is safe through recover with a recording manager`() {
        val cases = listOf(
            "0:FAILED:1" to "0",
            "0:ATTEMPTED:2" to "0",
            "0:UNCONFIRMED:3" to "0",
            "0:ACCEPTED:1" to "0",
            "123:FAILED:1" to "0",
            "123:ATTEMPTED:1" to "0",
            "123:UNCONFIRMED:1" to "0",
            "123:ACCEPTED:1" to "123",
            "1000001:FAILED:1" to "1000001",      // posted proof supersedes failure
            "1000001:ACCEPTED:99" to "1000001",   // attempts clamped, posted preserved
            "1000001:NONE:0" to "0"
        )
        for ((delivery, posted) in cases) {
            val (c, id) = migrated(delivery = delivery, alertPosted = posted)
            val nm = recording(c)
            val before = PassJournal.delivery(c)
            val postedBefore = PassJournal.alertPostedId(c)
            Remediation.recover(c)
            if (delivery.contains("1000001:FAILED:1")) {
                assertTrue("posted proof beside a failure must not repost (${nm.ops})",
                    nm.ops.isEmpty())
                assertEquals(id, postedBefore)
                assertEquals(id, PassJournal.alertPostedId(c))
            } else if (delivery == "1000001:NONE:0") {
                assertEquals("NONE child stays NONE without a fabricated attempt",
                    PassJournal.DeliveryState.NONE, before.state)
                assertEquals(0, before.attempts)
                assertEquals("the genuine alert intent is published once", listOf("notify:4102"), nm.ops)
                assertEquals("the recovery claim is a real attempt, not a migrated one",
                    1, PassJournal.delivery(c).attempts)
            } else if (delivery == "1000001:ACCEPTED:99") {
                assertEquals("posted proof is kept and attempts capped",
                    id, postedBefore)
                assertTrue("clamped attempts are not above the cap",
                    PassJournal.delivery(c).attempts <= PassJournal.MAX_DELIVERY_ATTEMPTS)
            } else {
                assertTrue("$delivery -> $posted must not dispatch (${nm.ops})", nm.ops.isEmpty())
                assertEquals(PassJournal.DeliveryState.NONE, PassJournal.delivery(c).state)
                assertNull(PassJournal.pendingAlert(c))
            }
            assertNotNull("the migrated record stays loadable", PassJournal.delivery(c))
            val expectedPosted = if (posted == "1000001" || delivery == "1000001:NONE:0") id else 0L
            assertEquals("$delivery -> $posted posted watermark after cold load",
                expectedPosted, PassJournal.alertPostedId(cold(c)))
        }
    }
}
