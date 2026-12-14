package com.sentra.helper

import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * P0-02 MANDATORY REGRESSION (submission-loss through exceptions), driven END TO END through
 * the production pass pipeline ([Remediation.run] → [Enforcer.enforce] → per-item
 * reconciliation → frozen report → counter), with the OS failures injected BY OPERATION NAME:
 *
 *   master setting starts at 0  →  the fake ACCEPTS the write to 1  →  the next policy lookup
 *   throws  →  the pass must keep the one accepted submission visible as UNRESOLVED, with no
 *   verified or contradicted item, NO counter credit, an explicit failure report and no stale
 *   success left on any surface.
 */
class SubmissionLossRegressionTest {

    private fun newCtx() = android.content.Context().apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    @Before
    fun setUp() {
        Settings.Secure.reset()
        PassFaults.failPoint = null
    }

    /** Expectations shared by both exception scenarios. */
    private fun assertLossAccounting(c: android.content.Context, outcome: EnforceOutcome, report: Reporter.PassReport) {
        // 1. exactly ONE accepted submission, retained
        assertEquals(1, outcome.changed.size)
        assertTrue(outcome.changed[0].startsWith("accessibility master"))
        // cross-check the accepted attempt against the FAKE's recorded writes, not the code's
        // own bookkeeping: one accepted write was actually issued, and its stable op id maps
        // 1:1 onto the outcome's attempt record (test-side key→id table, independent of the
        // production classifier).
        assertEquals(listOf("putInt:${Settings.Secure.ACCESSIBILITY_ENABLED}"), Settings.Secure.writes)
        assertEquals(
            listOf(ItemVerifier.OpId.MASTER_A11Y_SWITCH),
            outcome.ops.map { it.opId }
        )

        // 2. conservation: the submission is accounted for EXACTLY once across the partitions —
        //    no duplicated bookkeeping, nothing dropped.
        val partitions = outcome.verifiedItems + outcome.contradictedItems + outcome.unclassifiedItems
        assertEquals(1, partitions.size)
        assertEquals(outcome.changed[0], partitions[0])

        // 3. verification impossible → no credit
        assertTrue(outcome.postCheckUnknown)
        assertEquals(Reporter.Action.ALERT_ONLY, report.action)
        assertEquals(Reporter.Kind.STATUS_UNKNOWN, report.kind)
        assertEquals(0, EventLog.fixCount(c))

        // 4. explicit failure, never a success claim (newest ring-log entry first)
        assertFalse(report.title.contains("restored"))
        assertFalse(report.title.contains("healthy"))
        assertTrue(EventLog.list(c).first().contains("STATUS UNKNOWN"))
    }

    @Test
    fun `master accepted then post-pass policy lookup throws - 1 unresolved, no credit, no stale success`() {
        val c = newCtx()

        // Warm-up: a fully healthy pass so a SUCCESS result exists that could go stale.
        val warm = Remediation.run(c, "warmup", force = true)!!
        assertEquals(Reporter.Action.CANCEL_AND_QUIET, warm.report!!.action)
        assertEquals(Reporter.Kind.OK_HEALTHY, warm.report!!.kind)

        // The loss scenario: master off → accepted write → next policy lookup throws.
        Settings.Secure.masterRow = 0
        PassFaults.failPoint = "post-pass-policy-lookup"
        val (maybeOutcome, report) = Remediation.run(c, "loss", force = true)!!.done()
        val outcome = maybeOutcome!!                         // r58-B (E8): a fresh run keeps its outcome

        assertLossAccounting(c, outcome, report)

        // the accepted item sits in the UNRESOLVED partition — neither verified nor contradicted
        assertEquals(0, outcome.verifiedItems.size)
        assertEquals(0, outcome.contradictedItems.size)
        assertEquals(1, outcome.unclassifiedItems.size)
        assertEquals(0, outcome.verifiedCount)
        assertFalse(outcome.verified)

        // 5. no stale success: the newest history entry is THIS pass's explicit failure, the
        //    warm pass's OK line survived as dated history only.
        assertNotEquals(EventLog.list(c).first(), EventLog.list(c).last())
        assertTrue(EventLog.list(c).last().contains("OK (settings verified"))
        assertNull(PassFaults.failPoint)
    }

    @Test
    fun `master accepted then mid-pass crash - enforceInner rescue conserves the accepted submission`() {
        val c = newCtx()
        Settings.Secure.masterRow = 0
        PassFaults.failPoint = "master-submit-accepted"

        val (maybeOutcome, report) = Remediation.run(c, "mid-crash", force = true)!!.done()
        val outcome = maybeOutcome!!

        // The enforcement-layer accounting rescue kept the accepted submission...
        assertEquals(1, outcome.changed.size)
        assertTrue(outcome.changed[0].startsWith("accessibility master"))
        // ...flagged the abort explicitly, and marked verification impossible (sticky), so the
        // readable final probe cannot flip an aborted pass into verified credit.
        assertTrue(outcome.blocked.any { it.contains("aborted by exception") })
        assertLossAccounting(c, outcome, report)
        assertEquals(0, EventLog.fixCount(c))
    }
}
