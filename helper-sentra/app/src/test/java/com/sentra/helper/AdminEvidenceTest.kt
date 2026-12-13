package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R18: UNAVAILABLE admin evidence must land in UNKNOWN, never a definite ADMIN_OFF claim. */
class AdminEvidenceTest {

    private fun h(
        adminTri: Boolean?, observationUnknownOverride: Boolean? = null
    ) = Health(
        a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
        adminActive = adminTri == true, serviceComponentReachable = true, batteryIgnored = true,
        observationUnknown = observationUnknownOverride ?: (adminTri == null),
        unknownObservationFields = if (adminTri == null) listOf("device-admin state (probe unavailable)") else emptyList(),
        serviceTriState = true, masterTriState = true, listenerTriState = true,
        componentTriState = Enforcer.Tri.YES, adminTriState = adminTri
    )

    private val noChange = EnforceOutcome(
        tier = Tier.DEVICE_OWNER, changed = emptyList(), blocked = emptyList(),
        healthyAtStart = true, verified = false, postCheckUnknown = false
    )

    @Test
    fun `admin probe UNAVAILABLE lands in status unknown, NOT admin-off`() {
        val d = Reporter.decide(noChange, h(adminTri = null))
        assertEquals("Pinardin status unknown", d.title)
        assertFalse("fabricated negative", d.title.contains("admin"))
    }

    @Test
    fun `admin affirmatively INACTIVE gets the ADMIN_OFF diagnosis`() {
        val d = Reporter.decide(noChange, h(adminTri = false))
        assertEquals(Reporter.Action.ADMIN_OFF, d.action)
        assertEquals("Pinardin device-admin inactive", d.title)
    }

    @Test
    fun `verified repair with unavailable admin never claims definite admin-off`() {
        val o = EnforceOutcome(
            tier = Tier.DEVICE_OWNER,
            changed = listOf("a11y service (verified on re-read)"),
            blocked = emptyList(), healthyAtStart = false, verified = true,
            postCheckUnknown = false,
            verifiedItems = listOf("a11y service (verified on re-read)")
        )
        val d = Reporter.decide(o, h(adminTri = null))
        // observationUnknown=true → unknown path, honest.
        assertEquals("Pinardin status unknown", d.title)
        assertFalse(d.body.contains("device-admin"))
    }
}
