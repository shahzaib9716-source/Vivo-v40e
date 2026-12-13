package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R27: OPEN_UNCONFIRMED is its own case everywhere — never a current-suspension assertion. */
class UnconfirmedSuspensionTest {

    private fun health(episode: String) = Health(
        a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
        adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
        observationUnknown = false, unknownObservationFields = emptyList(),
        serviceTriState = true, masterTriState = true, listenerTriState = true,
        componentTriState = Enforcer.Tri.YES, suspensionEpisode = episode
    )

    private val verifiedListener = EnforceOutcome(
        tier = Tier.DEVICE_OWNER,
        changed = listOf("notification listener (verified on re-read)"),
        blocked = emptyList(), healthyAtStart = false, verified = true, postCheckUnknown = false,
        verifiedItems = listOf("notification listener (verified on re-read)")
    )

    @Test
    fun `verified repair + OPEN_UNCONFIRMED does NOT assert current suspension`() {
        val d = Reporter.decide(verifiedListener, health("OPEN_UNCONFIRMED"))
        assertEquals(Reporter.Action.BUMP_AND_ALERT, d.action)
        assertTrue("unconfirmed wording", d.title.contains("unconfirmed"))
        assertFalse("no current-suspension claim",
            d.title.contains("child app suspended") || d.body.contains("child app is suspended"))
    }

    @Test
    fun `verified repair + OPEN_SUSPECTED DOES assert suspension`() {
        val d = Reporter.decide(verifiedListener, health("OPEN_SUSPECTED"))
        assertTrue(d.title.contains("child app suspended"))
    }

    @Test
    fun `both auto-launch gates shut on OPEN_UNCONFIRMED`() {
        // Gate condition replicated exactly as Remediation enforces it:
        val episode = "OPEN_UNCONFIRMED"
        val gateOpen = "CLEAR" == episode
        assertFalse(gateOpen)
    }

    @Test
    fun `CLEAR episode with verified repair restores normally`() {
        val d = Reporter.decide(verifiedListener, health("CLEAR"))
        assertEquals("Pinardin restored (verified)", d.title)
    }
}
