package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R16 REGRESSIONS: the deterministic healthy→failed suppression, listener-only no-change
 * diagnosis, admin-scoped healthy claims, and cause-neutral unknown wording — all against
 * the PRODUCTION decision (Reporter.decide) and the production log-eligibility rule shape.
 */
class RoundSixteenRegressionTest {

    private fun health(
        service: Boolean = true, master: Boolean = true, listener: Boolean = true,
        admin: Boolean = true, component: Boolean = true, unknown: Boolean = false
    ) = Health(
        a11yServiceOn = service, a11yMasterOn = master, notifListenerOn = listener,
        adminActive = admin, serviceComponentReachable = component, batteryIgnored = true,
        observationUnknown = unknown, unknownObservationFields = emptyList(),
        serviceTriState = service, masterTriState = master,
        listenerTriState = listener, componentTriState = if (component) Enforcer.Tri.YES else Enforcer.Tri.NO,
        packageSuspensionTri = Enforcer.Tri.YES // r33 certain read default
    )

    private fun noChangeOutcome(postCheckUnknown: Boolean = false) = EnforceOutcome(
        tier = Tier.DEVICE_OWNER, changed = emptyList(), blocked = emptyList(),
        healthyAtStart = true, verified = false, postCheckUnknown = postCheckUnknown
    )

    @Test
    fun `healthy then failed post-check - failed pass must NOT be a quiet outcome`() {
        // Pass 1: healthy → CANCEL_AND_QUIET (throttled OK, correct).
        val ok = Reporter.decide(noChangeOutcome(), health())
        assertEquals(Reporter.Action.CANCEL_AND_QUIET, ok.action)
        // Pass 2 (within 60s): post-check failed → must be persisted LOUD, not quiet-throttled.
        val failed = Reporter.decide(noChangeOutcome(postCheckUnknown = true), null)
        assertEquals(Reporter.Action.ALERT_ONLY, failed.action)
        assertTrue("failed pass persists loudly",
            failed.action != Reporter.Action.CANCEL_AND_QUIET)
    }

    @Test
    fun `listener-only no-change gets listener diagnosis, NOT still-disabled`() {
        val listenerOff = health(listener = false)
        val d = Reporter.decide(noChangeOutcome(), listenerOff)
        assertEquals(Reporter.Action.LISTENER_DOWN, d.action)
        assertEquals("Pinardin listener needs attention", d.title)
        assertTrue(d.body.contains("listener"))
        assertFalse("whole-app-disabled claim is wrong here", d.title.contains("still disabled"))
    }

    @Test
    fun `known-inactive admin with everything else up gets ADMIN_OFF, not unknown`() {
        val adminOff = health(admin = false)
        val d = Reporter.decide(noChangeOutcome(), adminOff)
        assertEquals(Reporter.Action.ADMIN_OFF, d.action)
        assertEquals("Pinardin device-admin inactive", d.title)
        assertFalse("observed-inactive admin is NOT unknown evidence", d.title.contains("unknown"))
    }

    @Test
    fun `inactive admin cannot earn unqualified healthy`() {
        val adminOff = health(admin = false)
        val d = Reporter.decide(noChangeOutcome(), adminOff)
        assertFalse("admin-off ≠ healthy", d.action == Reporter.Action.CANCEL_AND_QUIET)
        assertFalse(adminOff.affirmativelyHealthy)
    }

    @Test
    fun `admin-active everything-up earns quiet cancel`() {
        val d = Reporter.decide(noChangeOutcome(), health())
        assertEquals(Reporter.Action.CANCEL_AND_QUIET, d.action)
    }

    @Test
    fun `unknown wording is cause-neutral`() {
        val d = Reporter.decide(noChangeOutcome(postCheckUnknown = true), null)
        assertEquals("Pinardin status unknown", d.title)
        assertFalse("'probes failed' asserts a cause we may not know",
            d.body.contains("probes failed"))
        assertTrue(d.body.contains("could not be verified"))
    }
}
