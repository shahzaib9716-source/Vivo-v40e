package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-01: success claims are SCOPED to their evidence. The frozen report carries four typed
 * evidence axes — CONFIGURATION, PACKAGE_STATE, LAUNCH_OUTCOME, RUNTIME_PROTECTION — and the
 * summary/watchdog wording may no longer make whole-app success claims ("verified healthy",
 * "Defending") that exceed what settings-and-snapshot evidence proves.
 */
class EvidenceScopingTest {

    private fun healthyAfter() = Health(
        a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
        adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
        serviceTriState = true, masterTriState = true, listenerTriState = true,
        componentTriState = Enforcer.Tri.YES, adminTriState = true,
        packageSuspensionTri = Enforcer.Tri.YES
    )

    private fun verifiedOutcome() = EnforceOutcome(
        tier = Tier.DEVICE_OWNER,
        changed = listOf("accessibility master rewritten (Tier 1 · device-owner)"),
        blocked = emptyList(),
        healthyAtStart = false,
        verifiedItems = listOf("accessibility master rewritten (Tier 1 · device-owner)")
    )

    @Test
    fun `frozen report separates configuration, package, launch and runtime axes`() {
        val r = Reporter.freeze(verifiedOutcome(), healthyAfter())

        assertEquals(Reporter.Kind.FIXED_VERIFIED, r.kind)
        val byType = r.facts.groupBy { it.type }
        // exactly one fact per axis — a verified SETTING fact can never double as a package,
        // launch or runtime claim.
        assertEquals(setOf(Reporter.ClaimType.CONFIGURATION, Reporter.ClaimType.PACKAGE_STATE,
            Reporter.ClaimType.LAUNCH_OUTCOME, Reporter.ClaimType.RUNTIME_PROTECTION), byType.keys)
        assertEquals(
            "1 setting item(s) verified against the final check",
            byType[Reporter.ClaimType.CONFIGURATION]!![0].text
        )
        assertEquals(
            "child app package suspension cleared (observed at final check)",
            byType[Reporter.ClaimType.PACKAGE_STATE]!![0].text
        )
        assertEquals(
            "no child launch requested this pass",
            byType[Reporter.ClaimType.LAUNCH_OUTCOME]!![0].text
        )
        assertEquals(
            "child app runtime protection unverified (no fresh legitimate signal)",
            byType[Reporter.ClaimType.RUNTIME_PROTECTION]!![0].text
        )
    }

    @Test
    fun `launch request travels into the frozen report as its own outcome`() {
        val requested = verifiedOutcome().copy(
            launchOutcome = "child app start REQUESTED (effect unknown)")
        val r = Reporter.freeze(requested, healthyAfter())
        assertEquals("child app start REQUESTED (effect unknown)",
            r.facts.first { it.type == Reporter.ClaimType.LAUNCH_OUTCOME }.text)
    }

    @Test
    fun `launch block reason - missing entry, refused or thrown - is its own visible result`() {
        val blocked = verifiedOutcome().copy(
            launchOutcome = "child launch not performed: no launchable entry exposed for the child package")
        val r = Reporter.freeze(blocked, healthyAfter())
        val launchFact = r.facts.first { it.type == Reporter.ClaimType.LAUNCH_OUTCOME }.text
        assertTrue(launchFact.contains("not performed"))
        assertTrue(launchFact.contains("no launchable entry"))
    }

    @Test
    fun `formatter no longer emits whole-app success claims`() {
        // Quiet healthy arm.
        val ok = EnforceOutcome(tier = Tier.DEVICE_OWNER, changed = emptyList(), blocked = emptyList(),
            healthyAtStart = true)
        val s = Remediation.summarize("t", ok, emptyList(), healthyAfter(),
            Reporter.freeze(ok, healthyAfter()))
        assertFalse(s.contains("OK (verified healthy)"))
        assertTrue(s.contains("OK (settings verified · runtime unverified)"))

        // Verified-repair arm: the summary admits the runtime dimension stayed unconfirmed.
        val fixed = Remediation.summarize("t", verifiedOutcome(), emptyList(), healthyAfter(),
            Reporter.freeze(verifiedOutcome(), healthyAfter()))
        assertTrue(fixed.contains("FIXED+VERIFIED 1 setting(s) verified"))
        assertTrue(fixed.contains("child app activity unconfirmed"))
    }

    @Test
    fun `watchdog notification claims checking, not defending`() {
        assertFalse(Notifier.WATCHDOG_CLAIM.contains("Defending"))
        assertTrue(Notifier.WATCHDOG_CLAIM.startsWith("Checking Pinardin settings"))
    }
}
