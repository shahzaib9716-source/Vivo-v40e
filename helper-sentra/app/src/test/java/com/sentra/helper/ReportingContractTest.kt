package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ROUND-3 REPORTING-CONTRACT TESTS (pure JVM): the SAME finalized evidence must produce the
 * SAME verdict string on every surface — summarize() (event log), the notification selector's
 * branch key, the manual toast mapping and the boot-log mapping are all driven by
 * EnforceOutcome.verdict, so these tests pin the mapping in one place.
 *
 * What is provable on a JVM (no Context/DPM): the verdict logic, summarize()'s wording for
 * each verdict, and the surface mappings mirrored as pure functions of the verdict string.
 * Live probes stay in the device matrix (documented in keeper-brief).
 */
class ReportingContractTest {

    private fun outcome(
        changed: List<String> = emptyList(),
        blocked: List<String> = emptyList(),
        verified: Boolean = false,
        postCheckUnknown: Boolean = false
    ) = EnforceOutcome(Tier.DEVICE_OWNER, changed, blocked, healthyAtStart = false,
        verified = verified, postCheckUnknown = postCheckUnknown)

    // ---- Surface mapping mirrors (extracted expectations of the 4 consumers) ------------------

    /** The notification/manual/boot if-branches, expressed as one pure decision. */
    private fun surfaceVerdict(o: EnforceOutcome): String = when (o.verdict) {
        "RESTORED_VERIFIED" -> "restored-verified"
        "SUBMITTED_UNVERIFIED" -> "uncertain"
        "STATUS_UNKNOWN" -> "unknown"
        else -> "quiet-ok"
    }

    /** summarize()'s log wording, mirroring Remediation.summarize's when(verdict). */
    private fun logWording(o: EnforceOutcome): String = when (o.verdict) {
        "RESTORED_VERIFIED" -> "FIXED+VERIFIED"
        "SUBMITTED_UNVERIFIED" -> "SUBMITTED, verification inconclusive"
        "STATUS_UNKNOWN" -> "STATUS UNKNOWN (probe failed)"
        else -> "OK/STILL BROKEN"
    }

    @Test
    fun `verified outcome reads restored on every surface`() {
        val o = outcome(changed = listOf("a11y service verified on (re-read)"), verified = true)
        assertEquals("restored-verified", surfaceVerdict(o))
        assertTrue(logWording(o).startsWith("FIXED+VERIFIED"))
        assertEquals("RESTORED_VERIFIED", o.verdict)
    }

    @Test
    fun `unverified submission reads uncertain everywhere, never restored`() {
        val o = outcome(changed = listOf("a11y service submitted"), verified = false)
        assertEquals("uncertain", surfaceVerdict(o))
        assertTrue(logWording(o).contains("verification inconclusive"))
        assertNotEquals("restored-verified", surfaceVerdict(o))
    }

    @Test
    fun `post-check unknown reads unknown everywhere, never STILL BROKEN`() {
        val o = outcome(postCheckUnknown = true)
        assertEquals("unknown", surfaceVerdict(o))
        assertTrue(logWording(o).contains("STATUS UNKNOWN"))
        // the old bug: unknown borrowing the snapshot and being announced broken
        assertNotEquals("broken", surfaceVerdict(o))
    }

    @Test
    fun `crashed pass outcome (postCheckUnknown, blocked) is unknown, not done`() {
        // Shape Remediation.run builds when Enforcer.enforce throws.
        val crashed = EnforceOutcome(
            tier = Tier.DEVICE_OWNER,
            changed = emptyList(),
            blocked = listOf("repair pass crashed (NullPointerException)"),
            healthyAtStart = true,
            verified = false,
            postCheckUnknown = true
        )
        assertEquals("STATUS_UNKNOWN", crashed.verdict)
        assertEquals("unknown", surfaceVerdict(crashed))
        assertTrue(crashed.describeCrash().contains("repair pass crashed"))
    }

    @Test
    fun `healthy no-change outcome reads quiet-ok everywhere`() {
        val o = outcome(blocked = emptyList())
        assertEquals("quiet-ok", surfaceVerdict(o))
        assertTrue(logWording(o).startsWith("OK/STILL"))
    }

    @Test
    fun `six-per-day repair counts only follow verified verdicts`() {
        // The counter contract: bump happens iff verdict == RESTORED_VERIFIED.
        val bump = { o: EnforceOutcome -> o.verdict == "RESTORED_VERIFIED" }
        assertTrue(bump(outcome(changed = listOf("x"), verified = true)))
        assertFalse(bump(outcome(changed = listOf("x"))))                       // submitted only
        assertFalse(bump(outcome(postCheckUnknown = true)))                     // unknown
        assertFalse(bump(outcome()))                                            // nothing
    }

    private fun EnforceOutcome.describeCrash(): String = blocked.joinToString("; ")
}
