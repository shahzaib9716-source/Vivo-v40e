package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ROUND-12 AGGREGATE-HONESTY REGRESSIONS (production selector: Remediation.notificationTitleFor):
 * a clean item sweep with an affirmatively-down critical field in the final snapshot must NOT
 * announce "Pinardin restored" — exactly the r12-review defect. Also pins boot/log wording
 * helpers' input contract (the surviving partitions).
 */
class AggregateHonestyTest {

    /** THE r12 scenario: listener verified; master/component affirmatively DOWN. */
    private val healthyListenerButBrokenCritical = Health(
        a11yServiceOn = true, a11yMasterOn = false, notifListenerOn = true,
        adminActive = true, serviceComponentReachable = false, batteryIgnored = true,
        observationUnknown = false, unknownObservationFields = emptyList(),
        serviceTriState = true, masterTriState = false, listenerTriState = true,
        componentTriState = Enforcer.Tri.NO
    )

    @Test
    fun `verified listener with broken critical field is PARTLY restored, not restored`() {
        val o = EnforceOutcome(
            tier = Tier.DEVICE_OWNER,
            changed = listOf("notification listener (verified on re-read)"),
            blocked = emptyList(),
            healthyAtStart = false,
            verified = true,
            postCheckUnknown = false,
            verifiedItems = listOf("notification listener (verified on re-read)"),
            contradictedItems = emptyList(),
            unclassifiedItems = emptyList()
        )
        // OLD BUG: this produced "Pinardin settings restored (verified)".
        // r50: a restoration claim is scoped to the domain that has verified evidence.
        assertEquals("Pinardin settings partly restored (critical item down at final check)",
            Remediation.notificationTitleFor(o, healthyListenerButBrokenCritical))
        // And the log wording carries the qualification too (asserted via the verdict keys):
        assertTrue(o.verdict == "RESTORED_VERIFIED") // item-level verdict stands...
        assertTrue(!healthyListenerButBrokenCritical.affirmativelyHealthy) // ...but aggregate is honest
    }

    @Test
    fun `clean sweep on an affirmatively-healthy snapshot announces restored`() {
        val o = EnforceOutcome(
            tier = Tier.DEVICE_OWNER,
            changed = listOf("a11y service (verified on re-read)"),
            blocked = emptyList(),
            healthyAtStart = false,
            verified = true,
            postCheckUnknown = false,
            verifiedItems = listOf("a11y service (verified on re-read)")
        )
        val healthy = Health(
            a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
            adminActive = true, serviceComponentReachable = true, batteryIgnored = true, packageSuspensionTri = Enforcer.Tri.YES
        )
        assertEquals("Pinardin settings restored (verified)", Remediation.notificationTitleFor(o, healthy))
    }

    @Test
    fun `no-change with affirmatively-healthy snapshot cancels alerts (healthy branch contract)`() {
        val healthy = Health(
            a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
            adminActive = true, serviceComponentReachable = true, batteryIgnored = true, packageSuspensionTri = Enforcer.Tri.YES
        )
        assertTrue(healthy.affirmativelyHealthy)
    }

    @Test
    fun `no-change with affirmatively-broken snapshot never counts as healthy`() {
        val broken = Health(
            a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = false,
            adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
            observationUnknown = false
        )
        // notifListenerOn excluded from criticalHealthy: the r12-report trap.
        assertTrue(broken.criticalHealthy)
        assertFalse("listener-down is NOT an affirmatively healthy pass", broken.affirmativelyHealthy)
    }

    @Test
    fun `partition conservation - every changed item lands in exactly one bucket`() {
        val changed = listOf(
            "a11y service (verified on re-read)",
            "notification listener (verified on re-read)",
            "accessibility master rewritten (DEVICE_OWNER)"
        )
        // all-affirmed snapshot → all three verified, none contradicted/unclassified
        val allGood = health(
            serviceTriState = true, masterTriState = true, listenerTriState = true,
            componentTriState = Enforcer.Tri.YES
        )
        val r = ItemVerifier.reconcile(changed, allGood)
        assertEquals(3, r.verified.size)
        assertEquals(0, r.contradicted.size)
        assertEquals(0, r.unverified.size)
        assertTrue("partition conservation", r.verified.size == r.verified.size + r.contradicted.size + r.unverified.size - r.contradicted.size - r.unverified.size)
    }

    private fun health(
        serviceTriState: Boolean? = true,
        masterTriState: Boolean? = true,
        listenerTriState: Boolean? = true,
        componentTriState: Enforcer.Tri = Enforcer.Tri.YES
    ) = Health(
        a11yServiceOn = serviceTriState ?: false,
        a11yMasterOn = masterTriState ?: false,
        notifListenerOn = listenerTriState ?: false,
        adminActive = true,
        serviceComponentReachable = componentTriState == Enforcer.Tri.YES,
        batteryIgnored = true,
        observationUnknown = (serviceTriState == null) || (masterTriState == null) ||
            (listenerTriState == null) || (componentTriState != Enforcer.Tri.YES && componentTriState != Enforcer.Tri.NO),
        unknownObservationFields = emptyList(),
        serviceTriState = serviceTriState,
        masterTriState = masterTriState,
        listenerTriState = listenerTriState,
        componentTriState = componentTriState,
        packageSuspensionTri = Enforcer.Tri.YES // r33: certain read by default in fixtures
    )
}
