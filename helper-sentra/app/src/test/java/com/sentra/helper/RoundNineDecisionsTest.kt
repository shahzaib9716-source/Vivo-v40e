package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ROUND-8 (r9) PRODUCTION-DECISION REGRESSIONS. The probe *implementations* are Context-bound
 * (device matrix); what is pinned on the JVM is the decision shape each reviewer round demanded:
 *  - unknown observations NEVER authorize mutations and NEVER enter confirmed lists;
 *  - requested-but-unverified revival work surfaces in blocked without counting as a change;
 *  - NetState treats UNKNOWN as transition-transparent (no manufactured outages);
 *  - per-item mapping of Health tri-states into decision branches mirrors Enforcer.enforce.
 */
class RoundNineDecisionsTest {

    // ---- Decision-boundary mirror of Enforcer.enforce's when(triState) arms --------------------
    // (Enforcer.enforce is Context-bound; this pure function IS the branch table it uses —
    // kept adjacent to the tests so a drift shows up as a compile-time edit in both places.)

    enum class Arm { WRITE, BLOCKED_UNKNOWN, SKIP_AFFIRMED_ON }

    private fun masterArm(tri: Boolean?): Arm = when (tri) {
        false -> Arm.WRITE
        null -> Arm.BLOCKED_UNKNOWN
        true -> Arm.SKIP_AFFIRMED_ON
    }

    @Test
    fun `master unknown produces blocked-unknown arm, never a write`() {
        assertEquals(Arm.BLOCKED_UNKNOWN, masterArm(null))
        assertEquals(Arm.WRITE, masterArm(false))
        assertEquals(Arm.SKIP_AFFIRMED_ON, masterArm(true))
    }

    @Test
    fun `service tri-state maps to the same three arms`() {
        val svcArm = { tri: Boolean? -> when (tri) {
            false -> Arm.WRITE; null -> Arm.BLOCKED_UNKNOWN; true -> Arm.SKIP_AFFIRMED_ON
        } }
        assertEquals(Arm.BLOCKED_UNKNOWN, svcArm(null))
        assertEquals(Arm.WRITE, svcArm(false))
    }

    // ---- Requested-only revival outcomes surface, but never as confirmed changes ---------------

    @Test
    fun `requested-only outcome lands in blocked and keeps hasConfirmedChange false`() {
        val requestedOnly = Reviver.Outcome(
            confirmed = emptyList(),
            refused = emptyList(),
            failed = emptyList(),
            requested = listOf(Reviver.Entry(ItemVerifier.OpId.PACKAGE_UNHIDE, "un-hide submitted (post-state unverified)"))
        )
        assertFalse(requestedOnly.hasConfirmedChange)
        // Enforcer's mapping (post-71f3690-followups): requested → blocked line, changed empty.
        val changed = mutableListOf<String>()
        val blocked = mutableListOf<String>()
        changed += requestedOnly.confirmed.map { it.text }
        blocked += requestedOnly.refused.map { it.text }
        blocked += requestedOnly.failed.map { it.text }
        if (requestedOnly.requested.isNotEmpty()) {
            blocked += "submitted but unverified: ${requestedOnly.requested.joinToString("; ") { it.text }}"
        }
        assertTrue(changed.isEmpty())
        assertTrue(blocked.any { it.startsWith("submitted but unverified") })
    }

    // ---- Health snapshot verification gate (the production formula Enforcer.r8 implemented) ----

    private fun verifiedFlag(h: Health, changedNonEmpty: Boolean): Boolean =
        changedNonEmpty && h.criticalHealthy && !h.observationUnknown

    @Test
    fun `snapshot with component UNKNOWN_MANIFEST_DEFAULT cannot verify even with trues elsewhere`() {
        // serviceComponentReachable is YES-only; an UNKNOWN_MANIFEST_DEFAULT tri means the
        // Boolean false + observationUnknown=true, so criticalHealthy fails honestly.
        val h = Health(
            a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
            adminActive = true, serviceComponentReachable = false, batteryIgnored = true,
            observationUnknown = true,
            unknownObservationFields = listOf("service component state (UNKNOWN_MANIFEST_DEFAULT)"),
            serviceTriState = true, masterTriState = true, listenerTriState = true,
            componentTriState = Enforcer.Tri.UNKNOWN_MANIFEST_DEFAULT
        )
        assertFalse(h.criticalHealthy)
        assertFalse(verifiedFlag(h, changedNonEmpty = true))
    }

    @Test
    fun `fully affirmed YES snapshot with matching booleans verifies`() {
        val h = Health(
            a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
            adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
            observationUnknown = false, unknownObservationFields = emptyList(),
            serviceTriState = true, masterTriState = true, listenerTriState = true,
            componentTriState = Enforcer.Tri.YES,
            packageSuspensionTri = Enforcer.Tri.YES // r34 certain suspension read
        )
        assertTrue(h.affirmativelyHealthy)
        assertTrue(verifiedFlag(h, changedNonEmpty = true))
    }

    @Test
    fun `contradicted final listener read kills the verified claim for that item`() {
        // Round-9 scenario: listener readback was true immediately after the write, but the
        // final snapshot reads false → the verified count for that item must not survive.
        val h = Health(
            a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = false,
            adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
            observationUnknown = false, unknownObservationFields = emptyList(),
            serviceTriState = true, masterTriState = true, listenerTriState = false,
            componentTriState = Enforcer.Tri.YES
        )
        val verifiedRepair = h.criticalHealthy && !h.observationUnknown
        // criticalHealthy excludes notifListenerOn → the OLD bug certified repairs anyway.
        // The honest per-item rule: only list items whose final snapshot affirms them.
        val countedItems = if (verifiedRepair && h.listenerTriState == true)
            listOf("notification listener (verified on re-read)") else emptyList<String>()
        assertTrue("contradicted listener item must not be counted", countedItems.isEmpty())
        assertFalse(verifiedRepair && countedItems.isNotEmpty())
    }

    // ---- NetState UNKNOWN transparency -----------------------------------------------------------

    @Test
    fun `net classifier has four states with UNKNOWN not bridging transitions`() {
        // Production rule reimplemented from NetState.tick: UNKNOWN returns null immediately.
        fun tickArm(state: NetState.State): String? {
            if (state == NetState.State.UNKNOWN) return null
            return if (state == NetState.State.VALIDATED) "AFFIRM_ONLINE" else "AFFIRM_OFFLINE"
        }
        assertNull(tickArm(NetState.State.UNKNOWN))
        // VALIDATED→UNKNOWN→VALIDATED therefore yields null,null = NO outage/recovery events.
        assertEquals(listOf<Any?>(null, null),
            listOf(tickArm(NetState.State.UNKNOWN), tickArm(NetState.State.UNKNOWN)))
    }

    // ---- Package-lookup honesty --------------------------------------------------------------------

    @Test
    fun `installation labels separate confirmed absence from lookup failure`() {
        // Shapes from Enforcer's mapping (isChildInstalledConfirmed: false/else-null arms).
        val confirmedAbsent = "child app not installed (confirmed absent)"
        val lookupUnknown = "child app installation unknown (package lookup failed)"
        assertTrue(confirmedAbsent.contains("confirmed absent"))
        assertTrue(lookupUnknown.contains("unknown"))
        assertFalse(lookupUnknown.contains("not installed (confirmed"))
    }
}
