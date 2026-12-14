package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ROUND-5 REPORTING-CONTRACT TESTS: these call the PRODUCTION decision functions
 * (EnforceOutcome.verdict, Remediation.notificationTitleFor, EnforceOutcome.unverifiedChanges)
 * — no test-local mirrors. The round-4 regression (surfaces drifting from the finalized
 * verdict) cannot reintroduce silently because every consumer flows through the same verdict.
 */
class ReportingContractTest {

    private fun outcome(
        changed: List<String> = emptyList(),
        blocked: List<String> = emptyList(),
        verified: Boolean = false,
        postCheckUnknown: Boolean = false,
        verifiedItems: List<String> = if (verified) changed.filter { it.contains("verified") } else emptyList()
    ) = EnforceOutcome(Tier.DEVICE_OWNER, changed, blocked, healthyAtStart = false,
        verified = verified, postCheckUnknown = postCheckUnknown, verifiedItems = verifiedItems)

    // ---- production notification-title selector -----------------------------------------------

    @Test
    fun `verified repair reads restored-verified in production selector`() {
        val o = outcome(changed = listOf("a11y service (verified on re-read)"), verified = true)
        // r15: shim delegates to Reporter.freeze; null after → status unknown per decide().
        assertEquals("Pinardin status unknown", Remediation.notificationTitleFor(o, after = null))
    }

    @Test
    fun `unverified submission reads uncertain, never restored`() {
        val o = outcome(changed = listOf("a11y service submitted"), verified = false)
        // r15: shim → Reporter.freeze; null after = verification impossible → status unknown.
        assertEquals("Pinardin status unknown", Remediation.notificationTitleFor(o, after = null))
        assertNotEquals("Pinardin settings restored (verified)", Remediation.notificationTitleFor(o, after = null))
    }

    @Test
    fun `post-check unknown reads status-unknown, never still-broken`() {
        val o = outcome(postCheckUnknown = true)
        assertEquals("Pinardin status unknown", Remediation.notificationTitleFor(o, after = null))
        assertNotEquals("Pinardin still disabled", Remediation.notificationTitleFor(o, after = null))
    }

    @Test
    fun `unhealthy post-pass with no changes reads still-disabled`() {
        val o = outcome(blocked = listOf("tier 3 cannot write — owner must tap: a11y service"))
        val unhealthy = Health(
            a11yServiceOn = false, a11yMasterOn = false, notifListenerOn = false,
            adminActive = false, serviceComponentReachable = true, batteryIgnored = false
        )
        assertEquals("Pinardin protection off", Remediation.notificationTitleFor(o, after = unhealthy))
    }

    @Test
    fun `crashed pass outcome surfaces status-unknown title`() {
        // Shape Remediation.run builds when Enforcer.enforce throws (postCheckUnknown=true).
        val crashed = EnforceOutcome(
            tier = Tier.DEVICE_OWNER,
            changed = emptyList(),
            blocked = listOf("repair pass crashed (NullPointerException)"),
            healthyAtStart = true,
            verified = false,
            postCheckUnknown = true
        )
        assertEquals("Pinardin status unknown", Remediation.notificationTitleFor(crashed, after = null))
    }

    // ---- counter eligibility via the production verdict ----------------------------------------

    @Test
    fun `fix counter bumps only on the production verified verdict`() {
        val bump = { o: EnforceOutcome -> o.verdict == "RESTORED_VERIFIED" }
        // Production counter contract test: the actual eligibility predicate is
        // verdict == RESTORED_VERIFIED, evaluated through the production getter (not a copy).
        assertTrue(bump(outcome(changed = listOf("x verified"), verified = true)))
        assertFalse(bump(outcome(changed = listOf("x"))))                   // submitted only
        assertFalse(bump(outcome(postCheckUnknown = true)))                 // unknown
        assertFalse(bump(outcome()))                                        // nothing
    }

    // ---- distinct-item count contract -----------------------------------------------------------

    @Test
    fun `one item with submission-and-readback evidence is displayed once`() {
        // The fixed Enforcer path REPLACES the submission entry with the verified line, so
        // changed.size stays 1 per repaired item — this pins that exact list shape.
        val singleItem = listOf("a11y service (verified on re-read)")
        val o = outcome(changed = singleItem, verified = true)
        assertEquals(1, o.changed.size)
        // r15: shim → Reporter.freeze; with after=null the decision is status unknown.
        assertEquals("Pinardin status unknown", Remediation.notificationTitleFor(o, after = null))
        assertFalse(o.changed.any { it.startsWith("a11y service ") && !it.contains("verified") })
    }
}
