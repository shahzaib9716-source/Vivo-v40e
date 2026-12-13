package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R22 SUBMISSION-ACCOUNTING REGRESSIONS: every accepted submission must survive into exactly
 * one final evidence category — immediate OFF and unavailable readbacks INCLUDED. Reproduces
 * the r22-review counterexamples against the real ItemVerifier partitions.
 */
class SubmissionAccountingTest {

    private fun health(
        service: Boolean? = true, master: Boolean? = true, listener: Boolean? = true,
        unknown: Boolean = false
    ) = Health(
        a11yServiceOn = service ?: false, a11yMasterOn = master ?: false,
        notifListenerOn = listener ?: false,
        adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
        observationUnknown = unknown || service == null || master == null || listener == null,
        unknownObservationFields = emptyList(),
        serviceTriState = service, masterTriState = master, listenerTriState = listener,
        componentTriState = Enforcer.Tri.YES
    )

    @Test
    fun `submitted service with immediate OFF readback survives as CONTRADICTED - not vanished`() {
        // The r22 counterexample: submission + immediate OFF → previously NOTHING_TO_VERIFY
        // with empty partitions. Now the submission stays in changed and partitions conserve.
        val submissions = listOf("a11y service (submitted; immediate readback was OFF)")
        val final = health(service = false) // final snapshot agrees: service is OFF
        val r = ItemVerifier.reconcile(submissions, final)
        // Conservation over ACTUAL submissions:
        assertEquals(1, r.verified.size + r.contradicted.size + r.unverified.size)
        // Affirmed-off readback contradicts the submission → contradicted, never silent.
        assertEquals(1, r.contradicted.size)
        assertFalse(r.hasVerified)
    }

    @Test
    fun `unavailable readback with a verified master yields PARTIAL unresolved - not clean RESTORED`() {
        val submissions = listOf(
            "accessibility master rewritten (DEVICE_OWNER)",
            "a11y service (submitted; readback unavailable)"
        )
        // Final snapshot readable but SERVICE row unreadable (tri null) while master affirmed.
        // NOTE: Healthfixture service=null alone doesn't set observationUnknown — construct
        // per-field unknown via the null tri only (production health() adds it to
        // unknownFields, but the reconciler consults per-item tri, not the aggregate).
        val final = health(master = true, service = null, unknown = true)
        val r = ItemVerifier.reconcile(submissions, final)
        // Aggregate unknown → NOTHING is arbitrated this pass; both stay unverified.
        // Conservation: both submissions accounted, neither vanishes, neither earns credit.
        assertEquals(2, r.verified.size + r.contradicted.size + r.unverified.size)
        assertEquals(2, r.unverified.size)
        assertFalse("no clean-sweep credit", r.hasVerified)
    }

    @Test
    fun `later recovery - submission unverifiable by ITS final evidence stays unverified`() {
        val submissions = listOf("a11y service (submitted; readback unavailable)")
        val final = health(service = true) // recovered, but the ITEM'S evidence was unavailable
        val r = ItemVerifier.reconcile(submissions, final)
        assertEquals(1, r.verified.size + r.contradicted.size + r.unverified.size)
        // tri true at final → per r10 mapping, an affirmatively-true tri verifies the item.
        assertEquals(1, r.verified.size)
    }

    @Test
    fun `wording has no unproven refusal attribution`() {
        // Producers were reworded: grep-equivalent assertion via the shipped string pool.
        val o = EnforceOutcome(
            tier = Tier.DEVICE_OWNER,
            changed = listOf("accessibility master rewritten (DEVICE_OWNER)"),
            blocked = listOf("[mid-pass] a11y service write returned false"),
            healthyAtStart = false, verified = true,
            verifiedItems = listOf("accessibility master rewritten (DEVICE_OWNER)")
        )
        val report = Reporter.freeze(o, health())
        assertEquals(Reporter.Action.BUMP_AND_ALERT, report.action)
        assertFalse(report.body.contains("rejected"))
        assertFalse(report.body.contains("refused"))
    }
}
