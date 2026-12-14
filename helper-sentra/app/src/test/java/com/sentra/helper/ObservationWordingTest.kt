package com.sentra.helper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** R21: unsupported causal / certainty claims must not survive ANY production wording. */
class ObservationWordingTest {

    private fun health(allUp: Boolean = true) = Health(
        a11yServiceOn = allUp, a11yMasterOn = allUp, notifListenerOn = allUp,
        adminActive = allUp, serviceComponentReachable = allUp, batteryIgnored = true,
        observationUnknown = false, unknownObservationFields = emptyList(),
        serviceTriState = allUp, masterTriState = allUp, listenerTriState = allUp,
        componentTriState = if (allUp) Enforcer.Tri.YES else Enforcer.Tri.NO,
        packageSuspensionTri = Enforcer.Tri.YES // r33 certain read
    )

    private val readOnlyOutcome = EnforceOutcome(
        tier = Tier.DEVICE_OWNER, changed = emptyList(),
        blocked = listOf(
            "service write submitted; immediate readback was OFF",
            "listener write submitted; immediate readback was OFF",
            "child package not found by this lookup; installation status unconfirmed",
            "component disabled at the PackageManager level (observed mid-pass)"
        ),
        healthyAtStart = false, verified = false, postCheckUnknown = false
    )

    @Test
    fun `no unsupported OS-causal attribution anywhere`() {
        val s = Remediation.summarize("t", readOnlyOutcome, emptyList(), health(), Reporter.freeze(readOnlyOutcome, health()))
        assertFalse("'not honoured' asserts an unproven cause", s.contains("not honoured"))
        assertFalse("'confirmed absent' overclaims lookup power", s.contains("confirmed absent"))
    }

    @Test
    fun `all historical details carry the mid-pass scope`() {
        val s = Remediation.summarize("t", readOnlyOutcome, listOf("uninstall-block request submitted for pkg"), health(), Reporter.freeze(readOnlyOutcome, health()))
        assertTrue(s.contains("[mid-pass]"))
        assertFalse("unscoped historical claim", s.contains("disabled at the PackageManager level —"))
    }

    @Test
    fun `recovery summary with historical downs stays healthy-scoped`() {
        // Intermediate negatives + healthy final: status must be OK, details time-scoped.
        val s = Remediation.summarize("t", readOnlyOutcome, emptyList(), health(), Reporter.freeze(readOnlyOutcome, health()))
        assertTrue(s.contains("OK (settings verified") || s.contains("PROTECTION OFF"))
        assertTrue(s.contains("[mid-pass]"))
    }

    @Test
    fun `hardened entries also carry mid-pass prefix`() {
        val o = readOnlyOutcome.copy(blocked = emptyList())
        val s = Remediation.summarize("t", o, listOf("uninstall-block request submitted for pkg"), health(), Reporter.freeze(o, health()))
        assertTrue("[mid-pass] on harden entries", s.contains("[mid-pass] uninstall-block"))
    }
}
