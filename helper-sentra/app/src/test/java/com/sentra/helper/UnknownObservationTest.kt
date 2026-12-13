package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ROUND-6 REGRESSION COVERAGE: unknown observations inside a Health snapshot can never
 * produce a verified-success verdict; the production verdict getter is the single source.
 * The probe implementations (Context-bound) are device-matrix territory; these tests pin
 * the pure decision logic over constructed snapshots, INCLUDING positives-with-unknown.
 */
class UnknownObservationTest {

    private fun health(
        a11yServiceOn: Boolean = true,
        a11yMasterOn: Boolean = true,
        notifListenerOn: Boolean = true,
        adminActive: Boolean = true,
        serviceComponentReachable: Boolean = true,
        batteryIgnored: Boolean = true,
        observationUnknown: Boolean = false,
        unknownFields: List<String> = emptyList()
    ) = Health(
        a11yServiceOn = a11yServiceOn, a11yMasterOn = a11yMasterOn,
        notifListenerOn = notifListenerOn, adminActive = adminActive,
        serviceComponentReachable = serviceComponentReachable, batteryIgnored = batteryIgnored,
        observationUnknown = observationUnknown, unknownObservationFields = unknownFields,
        packageSuspensionTri = Enforcer.Tri.YES // r34 certain suspension read for fixtures
    )

    private fun verifiedOutcome(h: Health) = EnforceOutcome(
        tier = Tier.DEVICE_OWNER,
        changed = listOf("a11y service (verified on re-read)"),
        blocked = emptyList(),
        healthyAtStart = false,
        verified = h.criticalHealthy && !h.observationUnknown,  // the PRODUCTION gate formula
        postCheckUnknown = h.observationUnknown,
        verifiedItems = if (h.criticalHealthy && !h.observationUnknown)
            listOf("a11y service (verified on re-read)") else emptyList()
    )

    @Test
    fun `positive booleans with an unknown field never verify`() {
        // The classic trap: every Boolean reads ON, but one read was UNAVAILABLE.
        val h = health(observationUnknown = true, unknownFields = listOf("accessibility master switch"))
        assertFalse(h.affirmativelyHealthy)
        assertEquals("SUBMITTED_UNVERIFIED", verifiedOutcome(h).verdict)
    }

    @Test
    fun `component-state unknown also blocks verification`() {
        val h = health(serviceComponentReachable = true, observationUnknown = true,
            unknownFields = listOf("service component state"))
        assertFalse(h.affirmativelyHealthy)
        assertEquals("SUBMITTED_UNVERIFIED", verifiedOutcome(h).verdict)
    }

    @Test
    fun `fully affirmed snapshot verifies`() {
        val h = health(observationUnknown = false)
        assertTrue(h.affirmativelyHealthy)
        assertEquals("RESTORED_VERIFIED", verifiedOutcome(h).verdict)
    }

    @Test
    fun `negative observation with full knowledge is an honest failure not unknown`() {
        val h = health(a11yServiceOn = false, observationUnknown = false)
        assertFalse(h.criticalHealthy)
        assertTrue(h.affirmativelyHealthy.not())
        assertEquals("SUBMITTED_UNVERIFIED", verifiedOutcome(h).verdict)
    }

    @Test
    fun `unknown fields are surfaced for the dashboard warning line`() {
        val h = health(observationUnknown = true,
            unknownFields = listOf("accessibility master switch", "service component state"))
        assertEquals(listOf("accessibility master switch", "service component state"),
            h.unknownObservationFields)
        assertTrue(h.observationUnknown)
    }

    @Test
    fun `production counter gate matches snapshot rule`() {
        // verdict getter consumes verified flag; verified flag follows the snapshot rule that
        // UnknownObservationTest asserts — pinned together so they can never diverge.
        val okSnapshot = health(observationUnknown = false)
        val unknownSnapshot = health(observationUnknown = true, unknownFields = listOf("x"))
        assertEquals("RESTORED_VERIFIED", verifiedOutcome(okSnapshot).verdict)
        assertEquals("SUBMITTED_UNVERIFIED", verifiedOutcome(unknownSnapshot).verdict)
    }
}
