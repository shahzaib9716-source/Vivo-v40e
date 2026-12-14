package com.sentra.helper

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-05: a non-technical parent must be able to read WHO the helper is, WHAT powers it holds,
 * what it canNOT do (no permanent uptime, limited watchdog window) and that only authorized
 * remove-owner / reset paths end it — without any "one-tap" promise.
 */
class CapabilitiesTest {

    private val all = Capabilities.text()

    @Test
    fun `identity says what the app is and that it is a separate companion`() {
        assertTrue(Capabilities.IDENTITY, Capabilities.IDENTITY.contains("Pinardin Helper"))
        assertTrue("must not be confused with Pinardin itself",
            Capabilities.IDENTITY.contains("separate"))
    }

    @Test
    fun `every held power is named`() {
        val powers = Capabilities.POWERS.joinToString(" ").lowercase()
        assertTrue(powers, powers.contains("device owner"))
        assertTrue(powers, powers.contains("accessibility"))
        assertTrue(powers, powers.contains("notification"))
        assertTrue("the USB/adb setup must be admitted", powers.contains("usb"))
    }

    @Test
    fun `limits admit no permanent uptime and the watchdog window`() {
        val limits = Capabilities.LIMITS.joinToString(" ").lowercase()
        assertTrue(limits, limits.contains("cannot run all the time"))
        assertTrue("the short window is stated", limits.contains("two minutes"))
        assertTrue("the fifteen-minute gap is stated", limits.contains("fifteen minutes"))
        assertTrue("no radio = no internet is stated", limits.contains("signal"))
    }

    @Test
    fun `removal is described as authorized and reversible, not one-tap`() {
        assertTrue(Capabilities.RECOVERY.contains("remove device-owner"))
        assertTrue(Capabilities.RECOVERY.lowercase().contains("only you"))
        assertFalse("no one-tap claim", all.lowercase().contains("one-tap"))
        assertFalse("no one-tap claim", all.lowercase().contains("one tap"))
    }

    @Test
    fun `the remove command is the matching authorized flow`() {
        val cmd = TierPolicy.removeOwnerCommand()
        assertTrue(cmd, cmd.contains("dpm remove-active-admin"))
        assertTrue(cmd, cmd.contains(Self.PACKAGE))
        assertTrue(cmd, cmd.endsWith(Self.ADMIN_CLASS))
    }

    @Test
    fun `no private child content in the wording`() {
        val t = all.lowercase()
        assertFalse(t.contains("pinaguardian"))
        assertFalse(t.contains("screenshot"))
    }
}
