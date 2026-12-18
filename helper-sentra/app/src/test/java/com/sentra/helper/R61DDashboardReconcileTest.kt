package com.sentra.helper

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * r61-D (review 58 H11/H12): dashboard chronology by positive ids in the SAME snapshot,
 * neutral wording when an identity is unavailable, and reconcile never treating an
 * incomplete record as proof of absence.
 */
class R61DDashboardReconcileTest : R60AHarness() {

    private fun other(c: Context) = Context(c.prefs).apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun rejectedThenNewer(finalizeRejected: Boolean): Pair<Context, Pair<Long, Long>> {
        val c = ctx()
        JournalFiles.rejectDoneCommits()
        val rejected = Remediation.run(c, "r61d-rejected", force = true)
        assertTrue("rejected pass returned a result: $rejected", rejected is Remediation.PassResult.Completed)
        assertFalse((rejected as Remediation.PassResult.Completed).report.saved)
        assertEquals("the rejected pass marked its durable identity",
            1_000_001L, PassJournal.dashboard(c).unsavedPassId)
        JournalFiles.allowCommits()
        PassJournal.resetProcessForTests()
        val survivor = other(c)
        if (finalizeRejected) {
            val saved = PassJournal.finish(survivor, request(survivor, 1_000_001L, "finalized"))
            assertTrue("the rejected pass finalized elsewhere: $saved",
                saved is PassJournal.FinishResult.Saved)
        }
        val newer = committed(survivor, "newer")
        assertEquals(1_000_002L, newer)
        return survivor to (1_000_001L to newer)
    }

    /* ================================================================== H11 */

    @Test
    fun `h11 - rejected pass followed by a newer saved pass never calls the completion older`() {
        val (c, ids) = rejectedThenNewer(finalizeRejected = false)
        val (rejected, newer) = ids
        val dash = PassJournal.dashboard(c)
        assertEquals("the newer completion is the display slot", newer, dash.completed?.id)
        assertTrue("the rejected pass's uncertainty is still unresolved", dash.unsaved)
        assertEquals(rejected, dash.unsavedPassId)
        assertEquals("the rejected pass's pending delivery is still the delivery slot",
            rejected, dash.delivery.id)
        assertTrue("evidence is a confirmed absence, not a finalized digest", dash.deliveryEvidence ==
            PassJournal.DeliveryEvidence.CONFIRMED_ABSENT)

        val lines = MainActivity.ConsoleDurability.of(dash).warnLines(dash)
        assertTrue("the rejected pass is named: $lines", lines.any { it.contains("#$rejected") })
        assertFalse("the newer completion below is never called older: $lines",
            lines.any { it.contains("below is older") })
        assertTrue("the unsaved line explains the completion is newer: $lines",
            lines.any { it.contains("newer completed check") })
        assertFalse("no fabricated zero identity: $lines", lines.any { it.contains("check #0") })
    }

    @Test
    fun `h11 - a later finalization of the rejected pass renders finalized evidence cleanly`() {
        val (c, ids) = rejectedThenNewer(finalizeRejected = true)
        val (rejected, newer) = ids
        val dash = PassJournal.dashboard(c)
        assertEquals(newer, dash.completed?.id)
        assertFalse("finalized by another context: no stale unsaved mark", dash.unsaved)
        assertEquals(PassJournal.DeliveryEvidence.FINALIZED_WITHOUT_PAYLOAD, dash.deliveryEvidence)
        assertTrue("the delivery is still historical indexed evidence", dash.deliveryRecorded)

        val lines = MainActivity.ConsoleDurability.of(dash).warnLines(dash)
        assertTrue("the finalized earlier delivery is named: $lines",
            lines.any { it.contains("EARLIER check #$rejected") && it.contains("on record") })
        assertFalse("no unsaved line and no 'below is older': $lines",
            lines.any { it.contains("Result not saved") || it.contains("below is older") })
    }

    @Test
    fun `h11 - zero-identity historical delivery never renders check zero`() {
        val c = ctx()
        committed(c, "seed")
        val blank = PassJournal.dashboard(c)
        val zero = blank.copy(
            delivery = PassJournal.Delivery(id = 0L, state = PassJournal.DeliveryState.UNCONFIRMED,
                attempts = 1),
            deliveryRecorded = false,
            deliveryEvidence = PassJournal.DeliveryEvidence.UNREADABLE
        )
        val model = MainActivity.ConsoleDurability.of(zero)
        assertFalse("zero identity is not an 'older' check", model.deliveryOlder)
        assertFalse("zero identity is not a matching check", model.deliveryPendingMatching)
        assertFalse("zero identity is not a newer positive check", model.deliveryPendingNewer)
        val lines = model.warnLines(zero)
        assertFalse("never manufactures check #0: $lines", lines.any { it.contains("#0") })
        assertTrue("still reports the unconfirmed delivery neutrally: $lines",
            lines.any { it.contains("Notification not confirmed") &&
                it.contains("identity", ignoreCase = true) })
        assertFalse("neutral wording does not call an older check: $lines",
            lines.any { it.contains("EARLIER") || it.contains("below is older") })
    }

    @Test
    fun `h11 - an unsaved pass with an unavailable identity gets neutral chronology`() {
        val c = ctx()
        val newer = committed(c, "newer")
        Remediation.markUnsavedForTests(-1L)
        val dash = PassJournal.dashboard(c)
        assertEquals(newer, dash.completed?.id)
        assertTrue(dash.unsaved)
        assertEquals(-1L, dash.unsavedPassId)
        val lines = MainActivity.ConsoleDurability.of(dash).warnLines(dash)
        assertTrue("reports the unsaved pass: $lines",
            lines.any { it.contains("Result not saved") && it.contains("the last check") })
        assertFalse("unavailable identity is not compared as older: $lines",
            lines.any { it.contains("below is older") })
        assertTrue("neutral wording says a completed check is shown: $lines",
            lines.any { it.contains("completed check is shown below") })
    }

    @Test
    fun `h12 - after-start callback failure still releases the reservation`() {
        val c = ctx()
        Remediation.afterStartForTests = { _, _ -> throw RuntimeException("callback failure") }
        try {
            Remediation.run(c, "r61d-callback", force = true)
        } finally {
            Remediation.afterStartForTests = null
        }
        assertFalse("the failed callback leaves no live inFlight marker",
            PassJournal.dashboard(c).inFlight)
        assertTrue("the abandoned reservation reconciles", PassJournal.reconcile(c, Long.MAX_VALUE))
    }

    /* ================================================================== H12 */

    private data class IncompleteRun(
        val context: Context,
        val result: Remediation.PassResult,
        val passId: Long
    )

    private fun incompleteDuringPass(key: String, value: String): IncompleteRun {
        val c = ctx()
        var passId = 0L
        Remediation.afterStartForTests = { app, id ->
            passId = id
            edit(app, key, value)
        }
        val result = try {
            Remediation.run(c, "r61d-$key", force = true)
        } finally {
            Remediation.afterStartForTests = null
        }
        assertTrue("the pass started: $passId", passId > 0L)
        return IncompleteRun(c, result, passId)
    }

    @Test
    fun `h12 - dedup-incomplete reconcile is Unavailable and preserves the unresolved pass`() {
        val run = incompleteDuringPass("dedup", "0")
        assertTrue("incomplete identity evidence is explicit Unavailable: ${run.result}",
            run.result is Remediation.PassResult.Unavailable)
        assertNull("no saved/unsaved report may be claimed", Remediation.lastPassReport)
        assertEquals("the unresolved identity is preserved", run.passId, Remediation.statusPassId)
        val dash = PassJournal.dashboard(run.context)
        assertEquals("an unresolved read has no definite unsaved identity", 0L, dash.unsavedPassId)
        assertFalse("incomplete evidence stays neutral instead of declaring loss", dash.unsaved)
        assertFalse(MainActivity.ConsoleDurability.of(dash).warnLines(dash)
            .any { it.contains("Result not saved") || it.contains("never recorded its result") })
        assertFalse("never claims an incoming outcome", run.result is Remediation.PassResult.Completed)
    }

    @Test
    fun `h12 - history-incomplete reconcile is Unavailable and preserves the unresolved pass`() {
        val run = incompleteDuringPass("historyKnown", "0")
        assertTrue("incomplete history evidence is explicit Unavailable: ${run.result}",
            run.result is Remediation.PassResult.Unavailable)
        assertNull(Remediation.lastPassReport)
        assertEquals(run.passId, Remediation.statusPassId)
        val dash = PassJournal.dashboard(run.context)
        assertEquals("an unresolved read has no definite unsaved identity", 0L, dash.unsavedPassId)
        assertFalse("incomplete evidence stays neutral instead of declaring loss", dash.unsaved)
        assertFalse(MainActivity.ConsoleDurability.of(dash).warnLines(dash)
            .any { it.contains("Result not saved") || it.contains("never recorded its result") })
        assertFalse(run.result is Remediation.PassResult.Completed)
    }

    @Test
    fun `h12 - production reconcile matching returns the stored record`() {
        val c = ctx()
        // The durable write landed, read-back failed; deliver must return the STORED record.
        FileJournal.faults.failVerifyFromCommit = 2
        val result = try { Remediation.run(c, "r61d-match", force = true) }
        finally { FileJournal.resetForTests() }
        assertTrue("matching reconciles to stored Completed: $result",
            result is Remediation.PassResult.Completed)
        result as Remediation.PassResult.Completed
        assertNull("incoming outcome does not ride beside stored evidence", result.outcome)
        assertTrue(result.report.saved)
        assertFalse(PassJournal.dashboard(c).unsaved)
    }

    @Test
    fun `h12 - production reconcile different returns explicit Stored evidence`() {
        val c = ctx()
        val id = committed(c, "stored")
        val incoming = request(c, id, "different-payload").report
        val rec = PassJournal.reconcileRecorded(c, id, incoming)
        assertTrue("different stored payload is explicit Stored: $rec",
            rec is PassJournal.StoredReconcile.Stored)
        assertEquals(id, (rec as PassJournal.StoredReconcile.Stored).completion.id)
    }

    @Test
    fun `h12 - production reconcile absent keeps the honest unsaved completed outcome`() {
        val c = ctx()
        // START succeeds; finish's read fails; reconcile reads the absent state.
        FileJournal.faults.failImageReadsFromAttempt = 1
        FileJournal.faults.imageReadFailureBudget = 1
        val result = try { Remediation.run(c, "r61d-absent", force = true) }
        finally { FileJournal.resetForTests() }
        assertTrue("absent reconciles to honest unsaved Completed: $result",
            result is Remediation.PassResult.Completed)
        assertFalse((result as Remediation.PassResult.Completed).report.saved)
        assertTrue(PassJournal.dashboard(c).unsaved)
    }

    @Test
    fun `h12 - production reconcile unreadable is structural Unavailable`() {
        val c = ctx()
        FileJournal.faults.failImageReadsFromAttempt = 1
        FileJournal.faults.imageReadFailureBudget = Int.MAX_VALUE
        val result = try { Remediation.run(c, "r61d-unavailable", force = true) }
        finally { FileJournal.resetForTests() }
        assertTrue("unreadable reconciles to Unavailable: $result",
            result is Remediation.PassResult.Unavailable)
        assertNull(Remediation.lastPassReport)
        assertNotNull("an unresolved id is retained", Remediation.statusPassId.takeIf { it > 0L })
    }
}
