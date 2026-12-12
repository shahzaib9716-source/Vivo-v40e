package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The whole point of the helper is a *merge*, never a replace — one wrong join and the owner's
 * TalkBack / password manager disappears silently. These tests are the guard-rail.
 */
class A11yLedgerTest {

    private val pinardin = Pinardin.SERVICE_FLAT
    private val talkBack =
        "com.google.android.marvin.talkback/com.google.android.marvin.talkback.TalkBackService"

    @Test
    fun `adds pinardin to an empty ledger`() {
        assertEquals(pinardin, A11yLedger.merge(emptyList(), emptyList(), pinardin))
    }

    @Test
    fun `adds pinardin to a null stored value`() {
        assertEquals(pinardin, A11yLedger.mergeFlat(null, null, pinardin))
    }

    @Test
    fun `preserves unrelated user services`() {
        val merged = A11yLedger.mergeFlat(talkBack, emptyList(), pinardin)
        assertTrue(merged.contains(talkBack))
        assertTrue(merged.contains(pinardin))
    }

    @Test
    fun `preserves services the accessibility manager still reports`() {
        val merged = A11yLedger.mergeFlat("", listOf(talkBack, pinardin), pinardin)
        assertEquals(listOf(talkBack, pinardin), A11yLedger.split(merged))
    }

    @Test
    fun `never duplicates pinardin`() {
        val merged = A11yLedger.mergeFlat("$pinardin:$talkBack", listOf(pinardin), pinardin)
        assertEquals(
            1,
            A11yLedger.split(merged).count { it.equals(pinardin, ignoreCase = true) }
        )
    }

    @Test
    fun `dedupes case-insensitively but keeps first casing`() {
        val merged = A11yLedger.merge(listOf("Com.Foo/.Bar"), listOf("com.foo/.bar"), "com.foo/.bar")
        assertEquals(listOf("Com.Foo/.Bar"), A11yLedger.split(merged))
    }

    @Test
    fun `preserves order of first appearance`() {
        val merged = A11yLedger.mergeFlat("$talkBack:com.a/.B", listOf("com.c/.D"), pinardin)
        assertEquals(
            listOf(talkBack, "com.a/.B", "com.c/.D", pinardin),
            A11yLedger.split(merged)
        )
    }

    @Test
    fun `ignores blank and stray separators`() {
        val merged = A11yLedger.mergeFlat("::$talkBack:: :", listOf("", "  "), pinardin)
        assertEquals(listOf(talkBack, pinardin), A11yLedger.split(merged))
    }

    @Test
    fun `contains matches whole entries, not substrings`() {
        val flat = "$talkBack:$pinardin"
        assertTrue(A11yLedger.contains(flat, pinardin))
        assertTrue(A11yLedger.contains(flat, talkBack))
        // substring of a service name must not be reported as present
        assertTrue(!A11yLedger.contains(flat, pinardin.substring(0, pinardin.length - 4)))
        // a sibling class whose name merely *ends* with the same text must not match
        val sibling = "com.pinaidea.pinaguardian.child/com.pinaidea.pinaguardian.child.accessibility.AccessibilityExtra"
        assertFalse(A11yLedger.contains(sibling, pinardin))
        assertFalse(A11yLedger.contains("com.other/.Service", pinardin))
        assertFalse(A11yLedger.contains(null, pinardin))
        assertFalse(A11yLedger.contains(flat, "   "))
    }

    @Test
    fun `merge is idempotent`() {
        val once = A11yLedger.mergeFlat(talkBack, emptyList(), pinardin)
        val twice = A11yLedger.mergeFlat(once, emptyList(), pinardin)
        assertEquals(once, twice)
    }

    @Test
    fun `notification listener ledger uses the same merge rules`() {
        val other = "com.example.listener/com.example.listener.Svc"
        val merged = A11yLedger.mergeFlat("$other:${Pinardin.NOTIF_LISTENER_FLAT}", emptyList(),
            Pinardin.NOTIF_LISTENER_FLAT)
        assertEquals(listOf(other, Pinardin.NOTIF_LISTENER_FLAT), A11yLedger.split(merged))
    }
}