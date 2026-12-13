package com.sentra.helper

import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test

/** R23: unresolved-only passes must not authorize the auto-launch side effect. */
class LaunchGateTest {

    private fun health(vararg tris: Boolean?) = Health(
        a11yServiceOn = tris[0] ?: false,
        a11yMasterOn = tris[1] ?: false,
        notifListenerOn = tris[2] ?: false,
        adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
        observationUnknown = tris.any { it == null },
        unknownObservationFields = emptyList(),
        serviceTriState = tris[0], masterTriState = tris[1], listenerTriState = tris[2],
        componentTriState = Enforcer.Tri.YES
    )

    @Test
    fun `contradicted-only pass does NOT satisfy the verified-launch gate`() {
        // Sole submission contradicted: reconciled.hasVerified == false → no auto-launch.
        val subs = listOf("a11y service (submitted; immediate readback was OFF)")
        val final = health(false, true, true)
        val r = ItemVerifier.reconcile(subs, final)
        assertFalse("gate must stay shut", r.hasVerified)
    }

    @Test
    fun `verified pass satisfies the gate`() {
        val subs = listOf("a11y service (verified on re-read)")
        val r = ItemVerifier.reconcile(subs, health(true, true, true))
        assertTrue(r.hasVerified)
    }

    @Test
    fun `unknown-only summary mentions pending submissions`() {
        val outcome = EnforceOutcome(
            tier = Tier.DEVICE_OWNER,
            changed = listOf("a11y service (submitted; readback unavailable)"),
            blocked = emptyList(), healthyAtStart = true, verified = false,
            postCheckUnknown = true
        )
        val report = Reporter.freeze(outcome, null)
        val s = Remediation.summarize("t", outcome, emptyList(), null, report)
        assertTrue(s.contains("STATUS UNKNOWN"))
        assertTrue("submission count preserved in audit trail", s.contains("1 submission(s) pending evidence"))
    }
}
