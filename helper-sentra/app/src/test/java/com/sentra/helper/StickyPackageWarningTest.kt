package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R25: an OBSERVED child suspension is a REAL unresolved problem — healthy settings cannot
 * disprove it. Sticky warning across passes + mixed-evidence launcher-access preservation.
 */
class StickyPackageWarningTest {

    private fun health(susp: Enforcer.Tri?) = Health(
        a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
        adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
        observationUnknown = false, unknownObservationFields = emptyList(),
        serviceTriState = true, masterTriState = true, listenerTriState = true,
        componentTriState = Enforcer.Tri.YES, packageSuspensionTri = susp
    )

    private val noChange = EnforceOutcome(
        tier = Tier.DEVICE_OWNER, changed = emptyList(), blocked = emptyList(),
        healthyAtStart = true, verified = false, postCheckUnknown = false
    )

    @Test
    fun `pass1 - refused op then healthy settings is NOT quiet-cancelled when suspension observed`() {
        // Next pass: no submissions, settings healthy, but child OBSERVED suspended.
        val d = Reporter.decide(noChange, health(Enforcer.Tri.NO))
        assertEquals(Reporter.Action.PACKAGE_SUSPENDED, d.action)
        assertEquals("Pinardin child app suspended", d.title)
        // Explicitly NOT CANCEL_AND_QUIET — the sticky warning survives.
        assertFalse(d.action == Reporter.Action.CANCEL_AND_QUIET)
    }

    @Test
    fun `suspension cleared - affirmative YES earns quiet cancel`() {
        val d = Reporter.decide(noChange, health(Enforcer.Tri.YES))
        assertEquals(Reporter.Action.CANCEL_AND_QUIET, d.action)
    }

    @Test
    fun `suspension probe unavailable does not block quiet`() {
        // Probe unavailable = no affirmative evidence either way; settings verified healthy.
        val d = Reporter.decide(noChange, health(null))
        assertEquals(Reporter.Action.CANCEL_AND_QUIET, d.action)
    }

    @Test
    fun `cleanSweep gate - mixed verified + unresolved package op keeps launcher accessible`() {
        val subs = listOf(
            "a11y service (verified on re-read)",
            "un-suspend Pinardin (submitted; unverified)"
        )
        val r = ItemVerifier.reconcile(subs, health(Enforcer.Tri.YES))
        // r25 gate: cleanSweep requires contradicted AND unverified EMPTY.
        val cleanSweep = r.hasVerified && r.contradicted.isEmpty() && r.unverified.isEmpty()
        assertFalse("mixed evidence keeps dashboard accessible", cleanSweep)
    }
}
