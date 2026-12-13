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

    private fun health(susp: Enforcer.Tri?, episode: String? = null) = Health(
        a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
        adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
        observationUnknown = false, unknownObservationFields = emptyList(),
        serviceTriState = true, masterTriState = true, listenerTriState = true,
        componentTriState = Enforcer.Tri.YES, packageSuspensionTri = susp,
        // r26 fixtures: episode computed by production episodeStatus on-device; here injected.
        suspensionEpisode = episode ?: when (susp) {
            Enforcer.Tri.NO -> "OPEN_SUSPECTED"
            Enforcer.Tri.YES -> "CLEAR"
            else -> "CLEAR"
        }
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
    fun `suspension probe unavailable - episode OPEN_UNCONFIRMED stays visible, not quiet`() {
        // r26: previously-suspended + now-unavailable probe = OPEN_UNCONFIRMED.
        val d = Reporter.decide(noChange, health(null, episode = "OPEN_UNCONFIRMED"))
        assertEquals(Reporter.Action.ALERT_ONLY, d.action)
        assertTrue(d.title.contains("unconfirmed"))
        assertFalse("no quiet-cancel with an open episode", d.action == Reporter.Action.CANCEL_AND_QUIET)
    }

    @Test
    fun `never-suspended probe-unavailable allows quiet`() {
        // r33: probe unavailable → aggregate health UNVERIFIED (qualified alert, not quiet).
        // Never-suspended history only clears the suspension WARNING, not the uncertainty.
        val d = Reporter.decide(noChange, health(Enforcer.Tri.READ_FAILED, episode = "CLEAR"))
        assertEquals(Reporter.Action.ALERT_ONLY, d.action)
        // The decision must NOT be a quiet cancel; wording stays non-committal.
        assertFalse("no quiet-cancel with an unverifiable suspension read",
            d.action == Reporter.Action.CANCEL_AND_QUIET)
        assertTrue(d.title.contains("unknown") || d.title.contains("unconfirmed"))
    }

    @Test
    fun `never-suspended with CERTAIN YES probe allows quiet`() {
        val d = Reporter.decide(noChange, health(Enforcer.Tri.YES, episode = "CLEAR"))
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
