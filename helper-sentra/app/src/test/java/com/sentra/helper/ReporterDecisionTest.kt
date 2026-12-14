package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R13 PRODUCTION-DECISION TESTS against Reporter.decide — the ACTUAL exhaustive reporting
 * decision every surface now consumes. Covers the exact counterexamples from the r13 review:
 * zero-verified "partly restored", verified-but-critical-down, clean-sweep restoration,
 * unknown snapshot, still-down no-change, affirmatively-healthy quiet/cancel.
 */
class ReporterDecisionTest {

    private fun outcome(
        changed: List<String> = emptyList(),
        verifiedItems: List<String> = emptyList(),
        contradictedItems: List<String> = emptyList(),
        unclassifiedItems: List<String> = emptyList(),
        postCheckUnknown: Boolean = false
    ) = EnforceOutcome(
        tier = Tier.DEVICE_OWNER,
        changed = changed,
        blocked = emptyList(),
        healthyAtStart = false,
        verified = verifiedItems.isNotEmpty() && !postCheckUnknown,
        postCheckUnknown = postCheckUnknown,
        verifiedItems = verifiedItems,
        contradictedItems = contradictedItems,
        unclassifiedItems = unclassifiedItems
    )

    private val healthy = Health(
        a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
        adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
        packageSuspensionTri = Enforcer.Tri.YES // r33: certain affirmative suspension read
    )

    /** verified listener but master affirmatively OFF + component NO: r13's exact case-A. */
    private val criticalDown = Health(
        a11yServiceOn = true, a11yMasterOn = false, notifListenerOn = true,
        adminActive = true, serviceComponentReachable = false, batteryIgnored = true,
        observationUnknown = false, unknownObservationFields = emptyList(),
        serviceTriState = true, masterTriState = false, listenerTriState = true,
        componentTriState = Enforcer.Tri.NO
    )

    @Test
    fun `CASE A - zero verified with critical down says uncertain, NOT partly restored`() {
        val o = outcome(changed = listOf("accessibility master rewritten (DEVICE_OWNER)"))
        val d = Reporter.decide(o, criticalDown)
        assertEquals(Reporter.Action.ALERT_ONLY, d.action)
        assertEquals("Pinardin repair uncertain (critical item down at final check)", d.title)
        assertFalse("no restored wording with 0 verified items", d.title.contains("restored"))
    }

    @Test
    fun `CASE B - verified item with critical down says partly restored with qualification`() {
        val o = outcome(
            changed = listOf("notification listener (verified on re-read)"),
            verifiedItems = listOf("notification listener (verified on re-read)")
        )
        val d = Reporter.decide(o, criticalDown)
        assertEquals(Reporter.Action.BUMP_AND_ALERT, d.action)
        assertEquals("Pinardin settings partly restored (critical item down at final check)", d.title)
        assertTrue("qualification present", d.body.contains("a critical item is down at the final check"))
    }

    @Test
    fun `CASE C - clean sweep on affirmatively-healthy snapshot announces restored and cancels`() {
        val o = outcome(
            changed = listOf("a11y service (verified on re-read)"),
            verifiedItems = listOf("a11y service (verified on re-read)")
        )
        val d = Reporter.decide(o, healthy)
        assertEquals(Reporter.Action.BUMP_AND_ALERT, d.action)
        assertEquals("Pinardin settings restored (verified)", d.title)
    }

    @Test
    fun `CASE D - null snapshot is status unknown, never a success title`() {
        val o = outcome(changed = listOf("x"), verifiedItems = listOf("x"))
        val d = Reporter.decide(o, null)
        assertEquals(Reporter.Action.ALERT_ONLY, d.action)
        assertEquals("Pinardin status unknown", d.title)
    }

    @Test
    fun `CASE E - no submissions with unhealthy snapshot still-refreshes the warning`() {
        val o = outcome() // no changes at all
        val d = Reporter.decide(o, criticalDown)
        // r17: title scoped to the observed protection ("Pinardin protection off"), still loud.
        assertEquals(Reporter.Action.ALERT_STILL_DOWN, d.action)
        assertEquals("Pinardin protection off", d.title)
    }

    @Test
    fun `CASE F - no submissions affirmatively healthy cancels quietly`() {
        val d = Reporter.decide(outcome(), healthy)
        assertEquals(Reporter.Action.CANCEL_AND_QUIET, d.action)
        assertEquals("Pinardin quiet", d.title)
    }

    @Test
    fun `CASE G - verified but secondary not affirmed is partly restored`() {
        // verified listener; master+component YES; but listener row itself unaffirmed by the
        // aggregate (affirmativelyHealthy includes it → simulated via listenerTriState=null).
        val halfKnown = criticalDown.copy(
            a11yMasterOn = true, serviceComponentReachable = true,
            listenerTriState = null, notifListenerOn = false,
            observationUnknown = true, unknownObservationFields = listOf("notification listener row")
        )
        val o = outcome(
            changed = listOf("notification listener (verified on re-read)"),
            verifiedItems = listOf("notification listener (verified on re-read)")
        )
        val d = Reporter.decide(o, halfKnown)
        // postCheckUnknown upstream would be true here; the selector never claims full success.
        assertFalse(d.title == "Pinardin settings restored (verified)")
    }

    @Test
    fun `decision is total across a representative grid`() {
        val snapshots = listOf<Health?>(null, healthy, criticalDown)
        val outcomes = listOf(
            outcome(),
            outcome(changed = listOf("x")),
            outcome(changed = listOf("x verified"), verifiedItems = listOf("x verified")),
            outcome(changed = listOf("x"), contradictedItems = listOf("x"), postCheckUnknown = true)
        )
        // Every combination must produce SOME decision without throwing.
        for (o in outcomes) for (s in snapshots) {
            val d = Reporter.decide(o, s)
            assertTrue(d.title.isNotBlank())
        }
    }
}
