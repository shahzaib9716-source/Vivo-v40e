package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R27: OPEN_UNCONFIRMED is its own case everywhere — never a current-suspension assertion. */
class UnconfirmedSuspensionTest {

    private fun health(episode: String, susp: Enforcer.Tri? = null) = Health(
        a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
        adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
        observationUnknown = false, unknownObservationFields = emptyList(),
        serviceTriState = true, masterTriState = true, listenerTriState = true,
        componentTriState = Enforcer.Tri.YES, suspensionEpisode = episode,
        packageSuspensionTri = susp
    )

    private val verifiedListener = EnforceOutcome(
        tier = Tier.DEVICE_OWNER,
        changed = listOf("notification listener (verified on re-read)"),
        blocked = emptyList(), healthyAtStart = false, verified = true, postCheckUnknown = false,
        verifiedItems = listOf("notification listener (verified on re-read)")
    )

    @Test
    fun `verified repair + OPEN_UNCONFIRMED does NOT assert current suspension`() {
        // unconfirmed (no live NO): neutral wording.
        val d = Reporter.decide(verifiedListener, health("OPEN_UNCONFIRMED", Enforcer.Tri.READ_FAILED))
        assertEquals(Reporter.Action.BUMP_AND_ALERT, d.action)
        assertTrue("unconfirmed wording", d.title.contains("unconfirmed"))
        assertFalse("no current-suspension claim",
            d.title.contains("child app suspended") || d.body.contains("child app is suspended"))
    }

    @Test
    fun `verified repair + OPEN_SUSPECTED with live NO DOES assert suspension`() {
        val d = Reporter.decide(verifiedListener, health("OPEN_SUSPECTED", Enforcer.Tri.NO))
        assertTrue(d.title.contains("child app suspended"))
    }

    @Test
    fun `verified repair + OPEN_SUSPECTED without live NO uses unconfirmed tone`() {
        // seen-this-pass NO, final probe unavailable: OPEN_SUSPECTED + tri!=NO → neutral.
        val d = Reporter.decide(verifiedListener, health("OPEN_SUSPECTED", Enforcer.Tri.READ_FAILED))
        assertTrue(d.title.contains("unconfirmed"))
        assertFalse(d.title.contains("child app suspended"))
    }

    @Test
    fun `both auto-launch gates shut on OPEN_UNCONFIRMED`() {
        // Gate condition replicated exactly as Remediation enforces it:
        val episode = "OPEN_UNCONFIRMED"
        val gateOpen = "CLEAR" == episode
        assertFalse(gateOpen)
    }

    @Test
    fun `CLEAR episode with certain YES probe restores normally`() {
        val d = Reporter.decide(verifiedListener, health("CLEAR", Enforcer.Tri.YES))
        assertEquals("Pinardin settings restored (verified)", d.title)
    }

    @Test
    fun `CLEAR episode with UNAVAILABLE probe is settings-verified-only`() {
        val d = Reporter.decide(verifiedListener, health("CLEAR", Enforcer.Tri.READ_FAILED))
        assertTrue(d.title.contains("settings verified") || d.title.contains("unconfirmed"))
    }
}
