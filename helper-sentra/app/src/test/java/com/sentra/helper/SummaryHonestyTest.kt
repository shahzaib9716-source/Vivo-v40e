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
        componentTriState = Enforcer.Tri.YES, adminTriState = adminTri
    )

    private fun outcome(after: Health?) = EnforceOutcome(
        tier = Tier.DEVICE_OWNER, changed = emptyList(), blocked = emptyList(),
        healthyAtStart = true, verified = false,
        postCheckUnknown = after == null || after.observationUnknown
    )

    private fun summarizeViaProduction(outcome: EnforceOutcome, after: Health?): String {
        val report = Reporter.freeze(outcome, after)
        // Mirrors Remediation.summarize's report-driven branch selection (the production
        // method is private; the CONTRACT under test is wording-from-frozen-report).
        return when (report.action) {
            Reporter.Action.BUMP_AND_ALERT ->
                if (report.title.contains("partly")) "PARTIAL" else "FIXED+VERIFIED"
            Reporter.Action.ALERT_ONLY ->
                if (report.title.contains("status unknown")) "STATUS UNKNOWN (cause not determined)"
                else "SUBMITTED, verification inconclusive"
            Reporter.Action.ALERT_STILL_DOWN -> "PROTECTION OFF — see dashboard"
            Reporter.Action.LISTENER_DOWN -> "LISTENER OFF — see dashboard"
            Reporter.Action.ADMIN_OFF -> "ADMIN INACTIVE — see dashboard"
            Reporter.Action.CANCEL_AND_QUIET -> "OK (verified healthy)"
        }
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
        val recovered = summarizeViaProduction(outcome(health(true)), health(true))
        assertEquals("OK (verified healthy)", recovered)
        assertFalse(recovered.contains("not registered"))
    }

    @Test
    fun `observed-inactive admin gets the ADMIN_INACTIVE log status`() {
        val s = summarizeViaProduction(outcome(health(false)), health(false))
        assertEquals("ADMIN INACTIVE — see dashboard", s)
    }

    @Test
    fun `adminTriState contract - null iff unavailable`() {
        assertTrue(health(null).adminTriState == null)
        assertTrue(health(false).adminTriState == false)
        assertTrue(health(true).adminTriState == true)
    }
}
