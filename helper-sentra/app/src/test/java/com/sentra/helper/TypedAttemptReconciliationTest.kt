package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-03: attempts reconcile to final observations by STABLE OP ID (carried in
 * EnforceOutcome.ops), never by English prefix matching. Includes the documented suspension
 * inversion (Health.packageSuspensionTri: YES == NOT suspended) tested in BOTH directions,
 * plus conservation by operation id and multiplicity against an independently recorded set.
 */
class TypedAttemptReconciliationTest {

    /** Final snapshot built from explicit per-field tri-states. */
    private fun after(
        master: Boolean? = true,
        service: Boolean? = true,
        listener: Boolean? = true,
        suspension: Enforcer.Tri? = Enforcer.Tri.YES,
        component: Enforcer.Tri = Enforcer.Tri.YES,
        unknown: Boolean = false
    ) = Health(
        a11yServiceOn = service == true, a11yMasterOn = master == true,
        notifListenerOn = listener == true, adminActive = true,
        serviceComponentReachable = component == Enforcer.Tri.YES, batteryIgnored = true,
        observationUnknown = unknown,
        serviceTriState = service, masterTriState = master, listenerTriState = listener,
        componentTriState = component, adminTriState = true, packageSuspensionTri = suspension
    )

    @Test
    fun `suspension inversion - Tri YES means unsuspended, so an un-suspend repair VERIFIES`() {
        val attempts = listOf(ItemVerifier.Attempt(ItemVerifier.OpId.PACKAGE_UNSUSPEND, "un-suspend submitted"))
        val r = ItemVerifier.typedReconcile(attempts, after(suspension = Enforcer.Tri.YES))
        assertEquals(1, r.verified.size)
        assertTrue(r.contradicted.isEmpty() && r.unverified.isEmpty())
    }

    @Test
    fun `suspension inversion - Tri NO means still suspended, so the same attempt is CONTRADICTED`() {
        val attempts = listOf(ItemVerifier.Attempt(ItemVerifier.OpId.PACKAGE_UNSUSPEND, "un-suspend submitted"))
        val r = ItemVerifier.typedReconcile(attempts, after(suspension = Enforcer.Tri.NO))
        assertEquals(1, r.contradicted.size)
        assertTrue(r.verified.isEmpty() && r.unverified.isEmpty())
    }

    @Test
    fun `suspension unavailable leaves the attempt unresolved - never a guess`() {
        val attempts = listOf(ItemVerifier.Attempt(ItemVerifier.OpId.PACKAGE_UNSUSPEND, "un-suspend submitted"))
        for (tri in listOf(null, Enforcer.Tri.READ_FAILED, Enforcer.Tri.UNKNOWN_MANIFEST_DEFAULT)) {
            val r = ItemVerifier.typedReconcile(attempts, after(suspension = tri))
            assertEquals("tri=$tri", 1, r.unverified.size)
            assertTrue("tri=$tri", r.verified.isEmpty() && r.contradicted.isEmpty())
        }
    }

    @Test
    fun `each op maps to its own field - a readable settings row is not hijacked by another op`() {
        val attempts = listOf(
            ItemVerifier.Attempt(ItemVerifier.OpId.MASTER_A11Y_SWITCH, "master rewritten"),
            ItemVerifier.Attempt(ItemVerifier.OpId.NOTIF_LISTENER_LEDGER, "listener rewritten")
        )
        // Listener VERIFIABLY OFF, master affirmatively ON: exactly one verified, one contradicted.
        val r = ItemVerifier.typedReconcile(attempts, after(listener = false))
        assertEquals(listOf("master rewritten"), r.verified)
        assertEquals(listOf("listener rewritten"), r.contradicted)
        assertTrue(r.unverified.isEmpty())
    }

    @Test
    fun `unreadable snapshot field leaves only THAT op unresolved - verified master survives`() {
        val attempts = listOf(
            ItemVerifier.Attempt(ItemVerifier.OpId.MASTER_A11Y_SWITCH, "master rewritten"),
            ItemVerifier.Attempt(ItemVerifier.OpId.A11Y_SERVICE_LEDGER, "service rewritten")
        )
        val r = ItemVerifier.typedReconcile(attempts, after(service = null))
        assertEquals(listOf("master rewritten"), r.verified)
        assertEquals(listOf("service rewritten"), r.unverified)
        assertTrue(r.hasVerified) // partial verification still earns its verified item
    }

    @Test
    fun `whole-snapshot unknown arbitrates nothing - every attempt unresolved`() {
        val attempts = listOf(
            ItemVerifier.Attempt(ItemVerifier.OpId.MASTER_A11Y_SWITCH, "master rewritten"),
            ItemVerifier.Attempt(ItemVerifier.OpId.PACKAGE_UNSUSPEND, "un-suspend submitted")
        )
        val r = ItemVerifier.typedReconcile(attempts, null)
        assertEquals(attempts.map { it.label }, r.unverified)
        assertTrue(r.verified.isEmpty() && r.contradicted.isEmpty())
    }

    @Test
    fun `hidden-package state has no legitimate fresh reader - un-hide stays unresolved`() {
        val r = ItemVerifier.typedReconcile(listOf(ItemVerifier.Attempt(ItemVerifier.OpId.PACKAGE_UNHIDE, "un-hide submitted")), after())
        assertEquals(1, r.unverified.size)
        assertTrue(r.verified.isEmpty() && r.contradicted.isEmpty())
    }

    @Test
    fun `multiplicity - duplicate labels issued twice stay separate attempts`() {
        val attempts = listOf(
            ItemVerifier.Attempt(ItemVerifier.OpId.MASTER_A11Y_SWITCH, "master rewritten"),
            ItemVerifier.Attempt(ItemVerifier.OpId.MASTER_A11Y_SWITCH, "master rewritten (2nd request)")
        )
        val r = ItemVerifier.typedReconcile(attempts, after(master = true))
        assertEquals(2, r.verified.size)
        assertEquals(attempts.size, r.verified.size + r.contradicted.size + r.unverified.size)
    }

    @Test
    fun `conservation by op id - partitions match the independently recorded issuance set`() {
        // Issuance recorded OUTSIDE the code under test (what a recording fake would log).
        val recordedIssuances = listOf(
            ItemVerifier.OpId.MASTER_A11Y_SWITCH, ItemVerifier.OpId.A11Y_SERVICE_LEDGER, ItemVerifier.OpId.NOTIF_LISTENER_LEDGER
        )
        val attempts = recordedIssuances.mapIndexed { i, op -> ItemVerifier.Attempt(op, "op#$i") }
        val r = ItemVerifier.typedReconcile(attempts, after(service = false, listener = true))
        // Conservation: ids preserved 1:1, count preserved, partitions pairwise disjoint.
        // the service row read back affirmatively OFF → contradicted; the other two verified.
        assertEquals(2, r.verified.size)
        assertEquals(1, r.contradicted.size)
        assertEquals(0, r.unverified.size)
        val all = r.verified + r.contradicted + r.unverified
        assertEquals(recordedIssuances.size, all.size)
        val overlap = r.verified.intersect(r.contradicted.toSet()).isNotEmpty() ||
            r.verified.intersect(r.unverified.toSet()).isNotEmpty() ||
            r.contradicted.intersect(r.unverified.toSet()).isNotEmpty()
        assertFalse(overlap)
    }

    @Test
    fun `maintenance entries carry no op evidence and can never earn credit`() {
        val r = ItemVerifier.typedReconcile(
            listOf(ItemVerifier.Attempt(ItemVerifier.OpId.MAINTENANCE_UNTYPED, "note only")),
            after()
        )
        assertTrue(r.verified.isEmpty() && r.contradicted.isEmpty())
        assertEquals(1, r.unverified.size)
    }
}
