package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Behavioural regression coverage for the round-2 honesty invariants (pure JVM):
 * mutual exclusivity of revival outcomes, single-verdict consumption, and the counter
 * eligibility rule. DPM/Context paths stay in the on-device matrix.
 */
class KeeperVerdictTest {

    private fun outcome(
        changed: List<String> = emptyList(),
        blocked: List<String> = emptyList(),
        verified: Boolean = false,
        postCheckUnknown: Boolean = false,
        verifiedItems: List<String> = if (verified) changed else emptyList()
    ) = EnforceOutcome(Tier.DEVICE_OWNER, changed, blocked, healthyAtStart = false,
        verified = verified, postCheckUnknown = postCheckUnknown, verifiedItems = verifiedItems)

    // ---- The counter/notification eligibility rule -------------------------------------------

    @Test
    fun `verified repair requires nonempty changed AND post-pass agreement`() {
        // changed + healthy post-pass → verified
        assertTrue(outcome(changed = listOf("x"), verified = true).verdict == "RESTORED_VERIFIED")
        // changed but post-pass disagreed/failed → NOT verified
        assertFalse(outcome(changed = listOf("x")).verdict == "RESTORED_VERIFIED")
        assertFalse(outcome(changed = listOf("x"), postCheckUnknown = true).verdict == "RESTORED_VERIFIED")
        // verified flag alone without changed → impossible state, never "restored"
        assertEquals("NOTHING_TO_VERIFY", outcome(verified = true).verdict)
    }

    @Test
    fun `verdicts are mutually exclusive and exhaustive over the surfaces`() {
        val verdicts = setOf(
            outcome(changed = listOf("x"), verified = true).verdict,
            outcome(changed = listOf("x")).verdict,
            outcome(postCheckUnknown = true).verdict,
            outcome().verdict
        )
        assertEquals(setOf("RESTORED_VERIFIED", "SUBMITTED_UNVERIFIED", "STATUS_UNKNOWN", "NOTHING_TO_VERIFY"), verdicts)
    }

    @Test
    fun `unverifiedChanges mirrors the honesty rule`() {
        val submitted = outcome(changed = listOf("a11y service submit"), verified = false)
        assertEquals(listOf("a11y service submit"), submitted.unverifiedChanges)
        val verified = outcome(changed = listOf("a11y service verified on (re-read)"), verified = true)
        assertTrue(verified.unverifiedChanges.isEmpty())
    }

    // ---- Reviver.Outcome exclusivity (construction level) -------------------------------------

    @Test
    fun `failed operation contributes nothing to confirmed`() {
        // Mirrors the fixed suspend branch: an op that THREW lands in failed and the code path
        // returns before any confirmed insertion; this pins the data contract.
        val op = Reviver.Outcome(
            confirmed = emptyList(),
            failed = listOf(Reviver.Entry(ItemVerifier.OpId.PACKAGE_UNSUSPEND, "un-suspend attempt failed (SecurityException)"))
        )
        assertFalse(op.hasConfirmedChange)
        assertTrue(op.describe().contains("failed"))
        assertFalse(op.describe().contains("confirmed:"))
    }

    @Test
    fun `os-listed-not-changed is a refusal not a confirmation`() {
        val op = Reviver.Outcome(refused = listOf(Reviver.Entry(ItemVerifier.OpId.PACKAGE_UNSUSPEND, "un-suspend not applied (OS listed the package as not-changed)")))
        assertFalse(op.hasConfirmedChange)
        assertTrue(op.describe().contains("refused"))
    }

    @Test
    fun `requested is distinct from confirmed`() {
        val op = Reviver.Outcome(requested = listOf(Reviver.Entry(ItemVerifier.OpId.PACKAGE_UNHIDE, "un-hide submitted (post-state unverified)")))
        assertFalse(op.hasConfirmedChange)
        assertTrue(op.describe().contains("requested"))
        assertFalse(op.describe().contains("(verified)"))
    }

    // ---- NetState transition contract ----------------------------------------------------------

    @Test
    fun `net state enum separates unknown from offline`() {
        val names = NetState.State.values().map { it.name }
        assertEquals(listOf("UNKNOWN", "OFFLINE", "UNVALIDATED", "VALIDATED"), names)
    }
}
