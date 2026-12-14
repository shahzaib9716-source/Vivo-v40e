package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * REVIEW 46 item 5: the negative-attempt branch over-claimed twice —
 *  - "Pinardin healthy" although the runtime fact is (always) unverified, and
 *  - "was not applied" for a generic exception whose write may well have landed before it threw.
 * The headline is scoped to settings; the shared category says failed-or-refused, effect unverified.
 */
class NegativeWordingTest {

    private val healthy = Health(
        a11yServiceOn = true, a11yMasterOn = true, notifListenerOn = true,
        adminActive = true, serviceComponentReachable = true, batteryIgnored = true,
        packageSuspensionTri = Enforcer.Tri.YES
    )

    private fun outcome(
        changed: List<String> = emptyList(),
        verifiedItems: List<String> = emptyList(),
        unclassifiedItems: List<String> = emptyList(),
        negatives: List<String> = emptyList()
    ) = EnforceOutcome(
        tier = Tier.DEVICE_OWNER, changed = changed, blocked = emptyList(),
        healthyAtStart = true, verified = verifiedItems.isNotEmpty(),
        verifiedItems = verifiedItems, unclassifiedItems = unclassifiedItems,
        negativeAttempts = negatives
    )

    @Test
    fun `healthy settings plus a refusal is not a runtime-health claim`() {
        val d = Reporter.decide(outcome(negatives = listOf("accessibility master write returned false")), healthy)
        assertEquals(Reporter.Kind.NEGATIVE_ATTEMPTS_REVIEW, d.kind)
        assertTrue(d.title, d.title.contains("settings"))
        assertFalse("a runtime-health claim on a settings-only observation: ${d.title}",
            d.title.contains("Pinardin healthy"))
        // r50: the reason is domain-labeled and carries the count.
        assertEquals("1 failed/refused attempt(s), effect not verified", d.reason)
        assertTrue("the body must not repeat the unqualified health claim: ${d.body}",
            d.body.contains("unverified") || d.body.contains("failed") || d.body.contains("refused"))
    }

    @Test
    fun `shared negative category never says was not applied`() {
        val d = Reporter.decide(outcome(negatives = listOf("un-hide attempt failed (IllegalStateException)")), healthy)
        val rendered = listOf(d.title, d.body, d.reason).joinToString(" | ")
        assertFalse(rendered, rendered.contains("was not applied"))
        assertTrue(rendered, d.reason.contains("effect not verified"))
    }

    @Test
    fun `verified items plus a refusal stay PARTIAL, never FIXED_VERIFIED`() {
        val o = outcome(
            verifiedItems = listOf("accessibility master (verified on re-read)"),
            negatives = listOf("notification listener write returned false")
        )
        val d = Reporter.decide(o, healthy)
        assertEquals(Reporter.Kind.PARTIAL, d.kind)
        assertEquals("PARTIALLY_VERIFIED", o.verdict)
        assertFalse(d.title, d.title.contains("settings restored"));
    }

    @Test
    fun `summary uses the failed-or-refused category wording`() {
        val o = outcome(negatives = listOf("a11y service write returned false"))
        val report = Reporter.freeze(o, healthy)
        val line = Remediation.summarize("audit", o, emptyList(), healthy, report)
        assertTrue(line, line.contains("ATTEMPT FAILED/REFUSED"))
        assertFalse(line, line.contains("NOT APPLIED"))
    }
}
