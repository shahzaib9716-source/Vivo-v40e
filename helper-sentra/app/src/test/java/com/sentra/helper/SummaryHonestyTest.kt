package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R19 BLOCKING-FINDING REGRESSIONS: the persisted summary must NEVER carry a fabricated
 * admin diagnosis. The independent adminNote path was removed; final-snapshot derivation
 * via Reporter is the sole admin wording. These pin the summary content contracts.
 */
class SummaryHonestyTest {

    private fun health(adminTri: Boolean?) = Health(
        a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
        adminActive = adminTri == true, serviceComponentReachable = true, batteryIgnored = true,
        observationUnknown = adminTri == null,
        unknownObservationFields =
            if (adminTri == null) listOf("device-admin state (probe unavailable)") else emptyList(),
        serviceTriState = true, masterTriState = true, listenerTriState = true,
        componentTriState = Enforcer.Tri.YES, adminTriState = adminTri,
        packageSuspensionTri = Enforcer.Tri.YES // r33 certain suspension read
    )

    private fun outcome(after: Health?) = EnforceOutcome(
        tier = Tier.DEVICE_OWNER, changed = emptyList(), blocked = emptyList(),
        healthyAtStart = true, verified = false,
        postCheckUnknown = after == null || after.observationUnknown
    )

    private fun summarizeViaProduction(outcome: EnforceOutcome, after: Health?): String {
        // r20: call the PRODUCTION formatter directly (public, requires frozen report).
        val report = Reporter.freeze(outcome, after)
        return Remediation.summarize("test", outcome, emptyList(), after, report)
    }

    @Test
    fun `missing DPM produces unknown summary with NO admin diagnosis`() {
        val s = summarizeViaProduction(outcome(health(null)), health(null))
        assertTrue(s.contains("STATUS UNKNOWN"))
        assertFalse("fabricated negative in summary", s.contains("not registered"))
        assertFalse(s.contains("device-admin"))
    }

    @Test
    fun `unavailable-then-active recovery never leaves a stale not-registered note`() {
        // Old bug: 'OK (verified healthy) — device-admin not registered'. New contract: the
        // healthy pass's summary derives ONLY from its own final snapshot (admin active).
        val s = summarizeViaProduction(outcome(health(true)), health(true))
        assertFalse("'not registered' leaked into recovery summary", s.contains("not registered"))
        assertTrue("healthy status present", s.contains("OK (verified healthy)"))
    }

    @Test
    fun `observed-inactive admin gets the ADMIN_INACTIVE log status`() {
        val s = summarizeViaProduction(outcome(health(false)), health(false))
        assertTrue(s.contains("ADMIN INACTIVE"))
    }

    @Test
    fun `adminTriState contract - null iff unavailable`() {
        assertTrue(health(null).adminTriState == null)
        assertTrue(health(false).adminTriState == false)
        assertTrue(health(true).adminTriState == true)
    }
}
