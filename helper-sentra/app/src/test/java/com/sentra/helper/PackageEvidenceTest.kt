package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R24: package-operation evidence joins the accounting stream — a healthy settings snapshot
 * with an unresolved/contradicted package op must NOT yield an unqualified aggregate success.
 */
class PackageEvidenceTest {

    private fun healthySettings() = Health(
        a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
        adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
        observationUnknown = false, unknownObservationFields = emptyList(),
        serviceTriState = true, masterTriState = true, listenerTriState = true,
        componentTriState = Enforcer.Tri.YES
    )

    @Test
    fun `unverified package op alongside healthy settings blocks clean-sweep credit`() {
        // Settings change verified + package op unresolved → NOT RESTORED_VERIFIED territory;
        // the reconciler must keep the package op visible as unresolved (nonzero partitions).
        val changed = listOf(
            "a11y service (verified on re-read)",
            "un-suspend Pinardin (submitted; unverified)"
        )
        val r = ItemVerifier.reconcile(changed, healthySettings())
        // Package entries aren't mapped to a tri-state field → unclassified/unverified.
        assertTrue("package op conserved",
            r.verified.size + r.contradicted.size + r.unverified.size == 2)
        assertTrue("package op unresolved", r.unverified.any { it.contains("submitted") })
        // Clean sweep is impossible: unresolved items exist → verdict must not be
        // RESTORED_VERIFIED (EnforceOutcome.verdict logic under test via the getter).
        val outcome = EnforceOutcome(
            tier = Tier.DEVICE_OWNER, changed = changed, blocked = emptyList(),
            healthyAtStart = false, verified = r.hasVerified, postCheckUnknown = false,
            verifiedItems = r.verified, contradictedItems = r.contradicted,
            unclassifiedItems = r.unverified
        )
        assertEquals("PARTIALLY_VERIFIED", outcome.verdict)
    }

    @Test
    fun `refused package op never rides an aggregate success`() {
        val changed = listOf("suspend Pinardin (submitted; refused by policy)")
        val r = ItemVerifier.reconcile(changed, healthySettings())
        assertTrue(r.unverified.isNotEmpty())
        assertFalse(r.hasVerified)
        val outcome = EnforceOutcome(
            tier = Tier.DEVICE_OWNER, changed = changed, blocked = emptyList(),
            healthyAtStart = false, verified = false, postCheckUnknown = false,
            verifiedItems = r.verified, contradictedItems = r.contradicted,
            unclassifiedItems = r.unverified
        )
        assertEquals("SUBMITTED_UNVERIFIED", outcome.verdict)
    }

    @Test
    fun `clean settings-only sweep with no package ops still verifies fully`() {
        val changed = listOf("a11y service (verified on re-read)")
        val r = ItemVerifier.reconcile(changed, healthySettings())
        assertEquals(1, r.verified.size)
        assertTrue(r.unverified.isEmpty())
        assertTrue(r.contradicted.isEmpty())
    }
}
