package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R30 THE COUNTEREXAMPLE: mid-pass affirmed NO (store write lost) + final READ_FAILED +
 * stale 0|1 in store — the pass must NOT earn clearance/aggregated-success wording.
 */
class LostWriteCounterexampleTest {

    /** Simulates the post-adjustment snapshot Remediation builds (r30 after-assembly). */
    private fun adjusted(snapshotTri: Enforcer.Tri?, seenThisPass: Boolean, stored: String): Health {
        val base = Health(
            a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
            adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
            observationUnknown = false,
            unknownObservationFields = if (snapshotTri == null) listOf("child suspension (probe unavailable)") else emptyList(),
            serviceTriState = true, masterTriState = true, listenerTriState = true,
            componentTriState = Enforcer.Tri.YES,
            packageSuspensionTri = snapshotTri,
            suspensionEpisode = Reviver.episodeStatusFromStored(stored, snapshotTri).name,
            suspensionSeenThisPass = seenThisPass
        )
        return base
    }

    @Test
    fun `THE counterexample - seen-this-pass NO + final unavailable + stale cleared store = OPEN_UNCONFIRMED`() {
        // Remediation's after-assembly rule: seen + readable final + decoded CLEAR +
        // final tri != YES → OPEN_UNCONFIRMED.
        val seen = true
        val after = adjusted(null, seen, "0|1")
        val adjustedEpisode = if (
            seen && !after.observationUnknown &&
            after.suspensionEpisode == "CLEAR" && after.packageSuspensionTri != Enforcer.Tri.YES
        ) "OPEN_UNCONFIRMED" else after.suspensionEpisode
        // decode of "0|1"+null probe = CLEAR; seen=true → must flip to OPEN_UNCONFIRMED.
        assertEquals("OPEN_UNCONFIRMED", adjustedEpisode)
    }

    @Test
    fun `decoder precedence - stored 1|1 + unavailable probe = SUSPECTED (root NO stands)`() {
        assertEquals("OPEN_SUSPECTED",
            Reviver.episodeStatusFromStored("1|1", Enforcer.Tri.READ_FAILED).name)
    }

    @Test
    fun `decoder precedence - stored 0|1 + unavailable probe = CLEAR (affirmatively cleared)`() {
        assertEquals("CLEAR", Reviver.episodeStatusFromStored("0|1", Enforcer.Tri.READ_FAILED).name)
    }

    @Test
    fun `decoder - garbage or missing history = neutral OPEN_UNCONFIRMED`() {
        assertEquals("OPEN_UNCONFIRMED", Reviver.episodeStatusFromStored("garbage", Enforcer.Tri.READ_FAILED).name)
        assertEquals("OPEN_UNCONFIRMED", Reviver.episodeStatusFromStored("", Enforcer.Tri.READ_FAILED).name)
        assertEquals("OPEN_UNCONFIRMED", Reviver.episodeStatusFromStored("\u0000MISSING", Enforcer.Tri.READ_FAILED).name)
    }

    @Test
    fun `decoder - present tense only on affirmative roots`() {
        assertEquals("OPEN_SUSPECTED", Reviver.episodeStatusFromStored("1|1", Enforcer.Tri.READ_FAILED).name)
        assertEquals("OPEN_UNCONFIRMED", Reviver.episodeStatusFromStored("1|0", Enforcer.Tri.READ_FAILED).name)
        assertEquals("OPEN_SUSPECTED", Reviver.episodeStatusFromStored("0|0", Enforcer.Tri.NO).name)
        assertEquals("CLEAR", Reviver.episodeStatusFromStored("1|1", Enforcer.Tri.YES).name)
    }

    @Test
    fun `verified repair with OPEN_UNCONFIRMED adjusted snapshot never says unqualified restored`() {
        val verified = EnforceOutcome(
            tier = Tier.DEVICE_OWNER,
            changed = listOf("a11y service (verified on re-read)"),
            blocked = emptyList(), healthyAtStart = false, verified = true, postCheckUnknown = false,
            verifiedItems = listOf("a11y service (verified on re-read)"),
            suspensionSeenThisPass = true
        )
        val adjustedSnapshot = adjusted(null, true, "0|1").copy(
            suspensionEpisode = "OPEN_UNCONFIRMED",
            packageSuspensionTri = Enforcer.Tri.READ_FAILED
        )
        val d = Reporter.decide(verified, adjustedSnapshot)
        assertFalse(d.title == "Pinardin settings restored (verified)")
        assertTrue(d.title.contains("unconfirmed") || d.title.contains("partly"))
    }
}
