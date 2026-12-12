package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Cut-off ordering of the three tiers. */
class TierPolicyTest {

    @Test
    fun `device owner outranks a secure-settings grant`() {
        assertEquals(Tier.DEVICE_OWNER, TierPolicy.pick(ownsDevice = true, canWriteSecure = true))
    }

    @Test
    fun `secure settings beats notify-only`() {
        assertEquals(Tier.SECURE_SETTINGS, TierPolicy.pick(ownsDevice = false, canWriteSecure = true))
    }

    @Test
    fun `no privileges means notify-only`() {
        assertEquals(Tier.NOTIFY_ONLY, TierPolicy.pick(ownsDevice = false, canWriteSecure = false))
    }

    @Test
    fun `writing is only allowed above tier 3`() {
        assertTrue(Tier.DEVICE_OWNER.canWriteSecure)
        assertTrue(Tier.SECURE_SETTINGS.canWriteSecure)
        assertFalse(Tier.NOTIFY_ONLY.canWriteSecure)
        assertTrue(Tier.DEVICE_OWNER.isDeviceOwner)
        assertFalse(Tier.SECURE_SETTINGS.isDeviceOwner)
    }

    @Test
    fun `grant commands point at our own package`() {
        assertTrue(TierPolicy.grantCommandFor(Tier.SECURE_SETTINGS)!!.contains(Self.PACKAGE))
        assertTrue(TierPolicy.grantCommandFor(Tier.DEVICE_OWNER)!!.contains("dpm set-device-owner"))
        assertNull(TierPolicy.grantCommandFor(Tier.NOTIFY_ONLY))
    }
}

/** Cap / round-trip behaviour of the 10-line enforcement log. */
class RingLogTest {

    @Test
    fun `appends newest first`() {
        var log = RingLog.append(emptyList(), "second")
        log = RingLog.append(log, "third")
        assertEquals(listOf("third", "second"), log)
    }

    @Test
    fun `caps at ten entries`() {
        var log = emptyList<String>()
        repeat(40) { log = RingLog.append(log, "entry-$it") }
        assertEquals(RingLog.CAP, log.size)
        assertEquals("entry-39", log.first())
        assertEquals("entry-30", log.last())
    }

    @Test
    fun `encode decode roundtrip keeps order`() {
        val log = listOf("a", "b", "c")
        assertEquals(log, RingLog.decode(RingLog.encode(log)))
        assertEquals(emptyList<String>(), RingLog.decode(""))
        assertEquals(emptyList<String>(), RingLog.decode(null))
    }

    @Test
    fun `line format carries time source and result`() {
        val stamp = RingLog.stamp(0L)
        val line = RingLog.line(0L, "unlock:PRESENT", "FIXED 1 item(s)", "tier 2")
        assertEquals("$stamp · unlock:PRESENT · FIXED 1 item(s) — tier 2", line)
    }

    @Test
    fun `line tolerates a missing detail`() {
        assertTrue(RingLog.line(0L, "boot", "OK", null).endsWith("· boot · OK"))
        assertTrue(RingLog.line(0L, "boot", "OK", "  ").endsWith("· boot · OK"))
    }

    @Test
    fun `stamp is deterministic for a fixed instant`() {
        assertEquals(RingLog.stamp(1_700_000_000_000L), RingLog.stamp(1_700_000_000_000L))
    }
}

/** Learned per-model ordering of OEM settings candidates. */
class KnowledgeMapTest {

    @Test
    fun `model key is normalised`() {
        assertEquals("vivo|v2423", KnowledgeMap.modelKey("VIVO", " V2423 "))
        assertEquals("|", KnowledgeMap.modelKey(null, null))
        assertEquals("vivo|v2423", KnowledgeMap.modelKey("vivo", "V2423"))
    }

    @Test
    fun `no memory returns declaration order`() {
        assertEquals(listOf(0, 1, 2, 3), KnowledgeMap.orderIndices(4, null))
        assertEquals(emptyList<Int>(), KnowledgeMap.orderIndices(0, null))
    }

    @Test
    fun `remembered index jumps to the front exactly once`() {
        assertEquals(listOf(3, 0, 1, 2), KnowledgeMap.orderIndices(4, 3))
        assertEquals(listOf(0, 1, 2), KnowledgeMap.orderIndices(3, 0))
    }

    @Test
    fun `out of range memory is ignored`() {
        assertEquals(listOf(0, 1), KnowledgeMap.orderIndices(2, 7))
        assertEquals(listOf(0, 1), KnowledgeMap.orderIndices(2, -1))
    }

    @Test
    fun `parseRemembered is tolerant`() {
        assertEquals(2, KnowledgeMap.parseRemembered("2", 4))
        assertEquals(2, KnowledgeMap.parseRemembered(" 2 ", 4))
        assertNull(KnowledgeMap.parseRemembered("", 4))
        assertNull(KnowledgeMap.parseRemembered(null, 4))
        assertNull(KnowledgeMap.parseRemembered("x", 4))
        assertNull(KnowledgeMap.parseRemembered("9", 4))
        assertNull(KnowledgeMap.parseRemembered("-1", 4))
    }

    @Test
    fun `pref key isolates model and screen`() {
        assertEquals(
            "oem::vivo|v2423::vivo_autostart",
            KnowledgeMap.prefKey(KnowledgeMap.modelKey("vivo", "V2423"), OemScreens.VIVO_AUTOSTART.id)
        )
    }

    @Test
    fun `vivo screens all carry at least one candidate`() {
        val screens = OemScreens.forDevice("vivo", "vivo")
        assertEquals(3, screens.size)
        screens.forEach { screen ->
            assertTrue("${screen.id} has no targets", screen.targets.isNotEmpty())
            assertTrue(screen.targets.all { it.pkg.isNotBlank() && it.cls.isNotBlank() })
        }
    }

    @Test
    fun `iqoo and bbk brands are recognised as vivo`() {
        assertEquals(3, OemScreens.forDevice("iQOO", "BBK").size)
        assertEquals(3, OemScreens.forDevice("vivo", "vivo").size)
    }

    @Test
    fun `target ids are unique inside a screen`() {
        OemScreens.forDevice("vivo", "vivo").forEach { screen ->
            assertEquals(screen.id, screen.targets.size, screen.targets.map { it.id }.distinct().size)
        }
    }
}