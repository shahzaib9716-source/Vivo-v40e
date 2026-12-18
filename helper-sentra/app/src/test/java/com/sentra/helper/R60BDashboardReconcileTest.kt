package com.sentra.helper

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * r60-B (review 57 G10 + G11): the dashboard classifies the delivery target's OWN durable
 * evidence (never ordering, never a stale process-local mark), and an indeterminate finish
 * reconciles to a STORED outcome (or a structurally unavailable one), never to the incoming
 * EnforceOutcome re-labelled "not saved".
 */
class R60BDashboardReconcileTest : R60AHarness() {

    private fun other(c: Context) = Context(c.prefs).apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    /* ================================================================== G10 */

    @Test
    fun `g10 - another context's finalization clears the mark and classifies the delivery`() {
        val c = ctx()
        // A real rejected completion: its delivery is unconfirmed AND its unsaved mark stands.
        JournalFiles.rejectDoneCommits()
        val rejected = Remediation.run(c, "r60b-rejected", force = true)
        assertTrue("the rejected pass left its mark", PassJournal.dashboard(c).unsaved)
        val id = PassJournal.dashboard(c).unsavedPassId
        assertTrue("the mark names a durable pass id", id > 0L)
        JournalFiles.allowCommits()
        PassJournal.resetProcessForTests()                   // the first owner dies

        val other = other(c)
        val saved = PassJournal.finish(other, request(other, id, "finalized elsewhere"))
        assertTrue("the dead owner's pass was finalized by the survivor: $saved",
            saved is PassJournal.FinishResult.Saved)
        val newer = committed(other, "newer")                // and a NEWER id is on record

        val dash = PassJournal.dashboard(other)
        assertFalse("a durably finalized pass is not 'unsaved' any more", dash.unsaved)
        assertEquals("finalized payload superseded by the newer record: digest evidence only",
            PassJournal.DeliveryEvidence.FINALIZED_WITHOUT_PAYLOAD, dash.deliveryEvidence)
        val lines = MainActivity.ConsoleDurability.of(dash).warnLines(dash)
        assertFalse("no 'never saved' line beside durable evidence: $lines",
            lines.any { it.contains("not saved") || it.contains("NOT recorded") })
        assertTrue("the finalized record is named as such: $lines",
            lines.single().contains("on record"))
        assertTrue("the older check is still identified: $lines", lines.single().contains("#$id"))
        assertTrue(newer > id)

        // A genuinely unrecorded delivery target still says NOT recorded (positive control).
        val c2 = ctx()
        val pending = PassJournal.nextId(c2)
        assertTrue(PassJournal.beginDelivery(c2, pending) is PassJournal.DeliveryClaim.Publish)
        committed(c2, "newer")
        val bad = PassJournal.dashboard(c2)
        assertEquals(PassJournal.DeliveryEvidence.CONFIRMED_ABSENT, bad.deliveryEvidence)
        assertTrue(MainActivity.ConsoleDurability.of(bad).warnLines(bad).single()
            .contains("NOT recorded"))
    }

    @Test
    fun `g10 - the formatter renders each evidence class, never inferring from ordering`() {
        val c = ctx()
        val blank = PassJournal.dashboard(c)                 // empty store, no claims
        for ((evidence, mustContain, mustNotContain) in listOf(
            Triple(PassJournal.DeliveryEvidence.CONFIRMED_COMPLETION,
                "the result is still recorded", "never recorded"),
            Triple(PassJournal.DeliveryEvidence.FINALIZED_WITHOUT_PAYLOAD,
                "on record", "never recorded"),
            Triple(PassJournal.DeliveryEvidence.UNREADABLE,
                "could not be read", "never recorded"),
            Triple(PassJournal.DeliveryEvidence.CONFIRMED_ABSENT,
                "never recorded its result", "on record (finalized)")
        )) {
            val dash = blank.copy(
                completed = null,
                delivery = PassJournal.Delivery(id = 7L, state = PassJournal.DeliveryState.UNCONFIRMED),
                deliveryRecorded = false,
                deliveryEvidence = evidence
            )
            val lines = MainActivity.ConsoleDurability.of(dash).warnLines(dash)
            assertTrue("$evidence renders its own verdict: $lines",
                lines.any { it.contains(mustContain) })
            assertFalse("$evidence never borrows another class's wording: $lines",
                lines.any { it.contains(mustNotContain) })
        }
        // A legacy finalized id with no payload is never "never recorded".
        val legacy = blank.copy(
            completed = null,
            delivery = PassJournal.Delivery(id = 7L, state = PassJournal.DeliveryState.UNCONFIRMED),
            deliveryEvidence = PassJournal.DeliveryEvidence.FINALIZED_WITHOUT_PAYLOAD
        )
        assertFalse(MainActivity.ConsoleDurability.of(legacy).warnLines(legacy)
            .any { it.contains("never recorded") })
    }

    @Test
    fun `g10 - an unreadable store is UNREADABLE evidence, not a verdict`() {
        val c = ctx()
        committed(c, "seed")
        FileJournal.faults.failImageRead = true
        try {
            assertEquals(PassJournal.DeliveryEvidence.UNREADABLE,
                PassJournal.dashboard(c).deliveryEvidence)
        } finally {
            FileJournal.resetForTests()
        }
    }

    /* ================================================================== G11 */

    @Test
    fun `g11 - a published-but-unacknowledged finish reconciles to the STORED outcome`() {
        val c = ctx()
        FileJournal.faults.failVerifyFromCommit = 2          // START lands, finish's read-back fails
        val result = Remediation.run(c, "r60b-match", force = true)
        assertTrue("the reconcile answers Completed(null, storedReport): $result",
            result is Remediation.PassResult.Completed)
        result as Remediation.PassResult.Completed
        assertNull("the incoming EnforceOutcome does not ride beside the stored record",
            result.outcome)
        assertTrue("the durable record is saved", result.report.saved)
        val stored = PassJournal.readCompletion(c)
        assertTrue("the record really landed: $stored", stored is PassJournal.Read.Present)
        stored as PassJournal.Read.Present
        assertEquals("the STORED title stands", stored.value.title, result.report.title)
        assertEquals("the STORED body stands", stored.value.body, result.report.body)
        assertFalse("no unsaved mark survives a matching record", PassJournal.dashboard(c).unsaved)
    }

    @Test
    fun `g11 - an unreadable reconcile is structurally unavailable, repeatedly`() {
        val c = ctx()
        FileJournal.faults.failImageReadsFromAttempt = 1     // the START may still read
        FileJournal.faults.imageReadFailureBudget = Int.MAX_VALUE  // finish AND reconcile unreadable
        try {
            repeat(2) { attempt ->
                val result = Remediation.run(c, "r60b-unavailable-$attempt", force = true)
                // Attempt 0 reaches the reconcile (Unavailable); a later attempt may not even
                // obtain a START (Failed) — neither is ever a Completed pass with saved claims.
                assertFalse("attempt $attempt never completes with incoming claims: $result",
                    result is Remediation.PassResult.Completed)
                assertTrue("attempt $attempt is structurally unavailable: $result",
                    result is Remediation.PassResult.Unavailable || result is Remediation.PassResult.Failed)
                if (result is Remediation.PassResult.Unavailable) {
                    assertNull("no saved or unsaved verdict", result.report)
                    assertNull(Remediation.lastPassReport)
                    assertFalse(Remediation.lastPassUnsaved)
                    val dash = PassJournal.dashboard(c)
                    assertFalse(dash.unsaved)
                    assertFalse(MainActivity.ConsoleDurability.of(dash).warnLines(dash)
                        .any { it.contains("not saved", ignoreCase = true) })
                } else {
                    assertEquals("a refused start has no saved result", false, result.report?.saved)
                }
                if (attempt == 0) {
                    assertTrue("the first failure is the reconcile's unreadability: $result",
                        result is Remediation.PassResult.Unavailable)
                }
            }
        } finally {
            FileJournal.resetForTests()
        }
    }

    @Test
    fun unconfirmedWriteIsResolvedByTheFirstReadableSnapshot() {
        val c = ctx()
        // The write was published. Neither its acknowledgement nor the immediate reread works.
        FileJournal.faults.failVerifyFromCommit = 2
        FileJournal.faults.failImageReadsFromAttempt = 2
        FileJournal.faults.imageReadFailureBudget = Int.MAX_VALUE
        val id = try {
            assertTrue(Remediation.run(c, "published", force = true) is Remediation.PassResult.Unavailable)
            assertFalse(PassJournal.dashboard(c).unsaved)
            Remediation.statusPassId.also { assertTrue(it > 0L) }
        } finally {
            FileJournal.resetForTests()
        }
        val recovered = PassJournal.dashboard(c)
        assertEquals(id, recovered.completed?.id)
        assertFalse(recovered.unsaved)
        assertEquals(0L, Remediation.statusPassId)
    }

    @Test
    fun aMissingResultIsReportedOnlyAfterStorageRecovers() {
        val c = ctx()
        FileJournal.faults.failImageReadsFromAttempt = 1
        FileJournal.faults.imageReadFailureBudget = Int.MAX_VALUE
        val id = try {
            assertTrue(Remediation.run(c, "missing", force = true) is Remediation.PassResult.Unavailable)
            assertFalse(PassJournal.dashboard(c).unsaved)
            Remediation.statusPassId.also { assertTrue(it > 0L) }
        } finally {
            FileJournal.resetForTests()
        }
        val recovered = PassJournal.dashboard(c)
        assertTrue(recovered.unsaved)
        assertEquals(id, recovered.unsavedPassId)
        assertTrue(MainActivity.ConsoleDurability.of(recovered).warnLines(recovered)
            .any { it.contains("Result not saved") })
    }

    @Test
    fun `g11 - a confirmed-absent reconcile keeps the honest unsaved outcome`() {
        val c = ctx()
        FileJournal.faults.failImageReadsFromAttempt = 1     // the START may still read
        FileJournal.faults.imageReadFailureBudget = 1        // finish's read fails; reconcile reads
        val result = Remediation.run(c, "r60b-absent", force = true)
        assertTrue("a genuinely unrecorded pass completes with its own unsaved report: $result",
            result is Remediation.PassResult.Completed)
        result as Remediation.PassResult.Completed
        assertFalse("the report says not saved", result.report.saved)
        assertTrue("the process-local mark names the uncertainty", PassJournal.dashboard(c).unsaved)
    }
}
