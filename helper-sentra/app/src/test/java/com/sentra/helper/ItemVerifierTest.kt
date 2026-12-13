package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R10 PRODUCTION-PATH REGRESSIONS against ItemVerifier.reconcile — the ACTUAL per-item
 * evidence reconciler Remediation.kt calls (no mirrors). These reproduce the exact
 * contradictory-listener bug from the round-10 review and pin its fix.
 */
class ItemVerifierTest {

    private fun health(
        serviceTriState: Boolean? = true,
        masterTriState: Boolean? = true,
        listenerTriState: Boolean? = true,
        componentTriState: Enforcer.Tri = Enforcer.Tri.YES,
        observationUnknown: Boolean = false,
        unknownFields: List<String> = emptyList()
    ) = Health(
        a11yServiceOn = serviceTriState ?: false,
        a11yMasterOn = masterTriState ?: false,
        notifListenerOn = listenerTriState ?: false,
        adminActive = true,
        serviceComponentReachable = componentTriState == Enforcer.Tri.YES,
        batteryIgnored = true,
        observationUnknown = observationUnknown,
        unknownObservationFields = unknownFields,
        serviceTriState = serviceTriState,
        masterTriState = masterTriState,
        listenerTriState = listenerTriState,
        componentTriState = componentTriState
    )

    @Test
    fun `THE r10 bug - listener readback true then final snapshot false must NOT count as verified`() {
        // Submitted entry passed its immediate readback, but the final snapshot says OFF.
        val changed = listOf("notification listener (verified on re-read)")
        val final = health(listenerTriState = false) // contradicted!
        val r = ItemVerifier.reconcile(changed, final)
        assertEquals(emptyList<String>(), r.verified)
        assertEquals(listOf("notification listener (verified on re-read)"), r.contradicted)
        assertFalse("contradicted listener must not increment fix count", r.hasVerified)
    }

    @Test
    fun `mixed repairs separate verified from contradicted`() {
        val changed = listOf(
            "a11y service (verified on re-read)",
            "notification listener (verified on re-read)"
        )
        val final = health(serviceTriState = true, listenerTriState = false)
        val r = ItemVerifier.reconcile(changed, final)
        assertEquals(1, r.verified.size)
        assertEquals(1, r.contradicted.size)
        assertEquals("a11y service (verified on re-read)", r.verified[0])
        assertTrue(r.contradicted[0].contains("notification listener"))
    }

    @Test
    fun `unknown snapshot makes everything unverified`() {
        val changed = listOf("a11y service (verified on re-read)")
        val unknown = health(
            observationUnknown = true,
            unknownFields = listOf("accessibility master switch"),
            masterTriState = null
        )
        val r = ItemVerifier.reconcile(changed, unknown)
        assertTrue(r.verified.isEmpty())
        assertEquals(changed, r.unverified)
    }

    @Test
    fun `null post-pass makes everything unverified`() {
        val r = ItemVerifier.reconcile(listOf("a11y service (verified on re-read)"), null)
        assertTrue(r.verified.isEmpty())
        assertTrue(r.hasVerified.not())
    }

    @Test
    fun `agreement on every item verifies all`() {
        val changed = listOf(
            "a11y service (verified on re-read)",
            "notification listener (verified on re-read)",
            "accessibility master rewritten (DEVICE_OWNER)"
        )
        val final = health() // every tri true
        val r = ItemVerifier.reconcile(changed, final)
        assertEquals(3, r.verified.size)
        assertTrue(r.contradicted.isEmpty())
        assertTrue(r.hasVerified)
    }

    @Test
    fun `empty changed yields empty reconciliation`() {
        val r = ItemVerifier.reconcile(emptyList(), health())
        assertFalse(r.hasVerified)
        assertTrue(r.unverified.isEmpty())
    }
}
