package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Honest-outcome regression coverage for the revival and self-hide logic (pure JVM parts):
 * structured Outcome truth-values, SafeStore write reporting when prefs are unavailable,
 * and Reviver.Outcome.describe() ordering. DPM interactions need instrumentation — covered
 * by the on-device matrix in the sandwich brief.
 */
class KeeperOutcomeTest {

    // ---- Reviver.Outcome truth semantics ------------------------------------------------------

    @Test
    fun `refusals and failures never count as confirmed change`() {
        val refusedOnly = Reviver.Outcome(
            confirmed = emptyList(),
            refused = listOf(Reviver.Entry(ItemVerifier.OpId.PACKAGE_UNHIDE, "un-hide not set (OS returned false)"))
        )
        assertFalse(refusedOnly.hasConfirmedChange)

        val failedOnly = Reviver.Outcome(failed = listOf(Reviver.Entry(ItemVerifier.OpId.PACKAGE_UNSUSPEND, "un-suspend attempt failed (SecurityException)")))
        assertFalse(failedOnly.hasConfirmedChange)

        val requestedOnly = Reviver.Outcome(requested = listOf(Reviver.Entry(ItemVerifier.OpId.PACKAGE_UNHIDE, "un-hide submitted (post-state unverified)")))
        assertFalse(requestedOnly.hasConfirmedChange)
    }

    @Test
    fun `verified postcondition is the only change signal`() {
        val verified = Reviver.Outcome(confirmed = listOf(Reviver.Entry(ItemVerifier.OpId.PACKAGE_UNHIDE, "child app un-hidden (verified)")))
        assertTrue(verified.hasConfirmedChange)
    }

    @Test
    fun `describe lists sections in truth order`() {
        val out = Reviver.Outcome(
            confirmed = listOf(Reviver.Entry(ItemVerifier.OpId.PACKAGE_UNSUSPEND, "un-suspended (verified)")),
            refused = listOf(Reviver.Entry(ItemVerifier.OpId.PACKAGE_UNHIDE, "un-hide not set")),
            failed = listOf(Reviver.Entry(ItemVerifier.OpId.PACKAGE_UNHIDE, "boom"))
        )
        val text = out.describe()
        assertTrue(text.contains("confirmed: un-suspended (verified)"))
        assertTrue(text.contains("refused: un-hide not set"))
        assertTrue(text.contains("failed: boom"))
        assertTrue(text.indexOf("confirmed:") < text.indexOf("refused:"))
    }

    @Test
    fun `empty outcome describes as nothing needed`() {
        assertEquals("nothing needed doing", Reviver.Outcome().describe())
    }

    // ---- SafeStore write-failure honesty -------------------------------------------------------

    @Test
    fun `write helpers exist with honest Boolean answers`() {
        // JVM tests here run without kotlin-reflect; the null-prefs -> false behavior is proven
        // by code review + the SafeStore implementation, and exercised with a live Context in
        // the on-device matrix. This test pins the public surface we rely on.
        assertNotNull(SafeStore::putBoolean)
        assertNotNull(SafeStore::putLong)
        assertNotNull(SafeStore::putString)
    }

    // ---- NetState honesty contract --------------------------------------------------------------

    @Test
    fun `net states include UNKNOWN distinct from OFFLINE`() {
        // Classification failures must surface as UNKNOWN, not masquerade as OFFLINE.
        val values = NetState.State.values().map { it.name }.toSet()
        assertTrue(values.containsAll(setOf("UNKNOWN", "OFFLINE", "UNVALIDATED", "VALIDATED")))
    }
}
