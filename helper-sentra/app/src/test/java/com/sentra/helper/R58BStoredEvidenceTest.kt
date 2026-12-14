package com.sentra.helper

import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * r58-B (review 55 E8): a duplicate/conflict answer must come from VALID STORED evidence only.
 *
 * Two holes:
 *  - the legacy completion construction SUBSTITUTED `""` / `WARNING` for missing or malformed
 *    evidence, so a record could be adopted with a blank alert body that the cold strict decode
 *    then rejected, and recovery dispatched an EMPTY alert from it;
 *  - [Remediation.reportFromStored] fell back to the INCOMING kind/action when the stored enum
 *    could not be parsed, and the answer kept the incoming report's identity, so a duplicate
 *    presented the incoming FIXED_VERIFIED claims `saved = true` beside a stored record that
 *    said something else.
 *
 * The rule now: validate the whole legacy group before exposing anything; an unvalidatable group
 * is `doneMalformed` (no completion, no alert); an answer is built from stored fields only, else
 * it is the explicit unavailable report.
 */
class R58BStoredEvidenceTest {

    private val mono = AtomicLong(3_000L)
    private val legacyId = 1_000_001L

    @Before
    fun setUp() {
        Settings.Secure.reset()
        Settings.Secure.masterRow = 1
        PassFaults.failPoint = null
        Monotonic.source = { mono.get() }
        FileJournal.resetForTests()
        Notifier.resetPublicationForTests()
        Remediation.resetForTests()
    }

    @After
    fun tearDown() {
        Monotonic.source = { 0L }
        PassFaults.failPoint = null
        Settings.Secure.reset()
        FileJournal.resetForTests()
    }

    private fun ctx() = android.content.Context().apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    /** A predecessor-era flat store with one finalized id and one completion record. */
    private fun legacy(
        c: android.content.Context,
        kind: String = "FIXED_VERIFIED",
        action: String = "BUMP_AND_ALERT",
        title: String = "stored title",
        body: String = "stored body",
        alertIntent: Boolean = true
    ) {
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "7"
        c.prefs.data[PassJournal.KEY_CREDIT_IDS] = legacyId.toString()
        c.prefs.data[PassJournal.KEY_DONE_ID] = legacyId
        c.prefs.data[PassJournal.KEY_DONE_MS] = 1_700_000_000_000L
        c.prefs.data[PassJournal.KEY_DONE_SOURCE] = "legacy"
        c.prefs.data[PassJournal.KEY_DONE_KIND] = kind
        c.prefs.data[PassJournal.KEY_DONE_ACTION] = action
        c.prefs.data[PassJournal.KEY_DONE_TITLE] = title
        c.prefs.data[PassJournal.KEY_DONE_BODY] = body
        c.prefs.data[PassJournal.KEY_DONE_LINE] = "legacy line"
        c.prefs.data[PassJournal.KEY_DONE_CLASS] = "WARNING"
        c.prefs.data[PassJournal.KEY_DONE_CREDIT] = action == "BUMP_AND_ALERT"
        if (alertIntent) {
            c.prefs.data[PassJournal.KEY_ALERT_STATE_ID] = legacyId
            c.prefs.data[PassJournal.KEY_ALERT_POSTED_ID] = 0L
        }
        PassJournal.resetProcessForTests()
    }

    private fun request(c: android.content.Context, id: Long): PassJournal.Finish {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(c),
            changed = listOf("accessibility master ON"),
            blocked = emptyList(),
            healthyAtStart = false
        )
        val report = Reporter.freeze(outcome, null, id).copy(
            kind = Reporter.Kind.OK_HEALTHY, action = Reporter.Action.BUMP_AND_ALERT,
            title = "incoming title", body = "incoming body"
        )
        return PassJournal.Finish(
            id = id,
            completedMs = 1_700_000_000_000L + id,
            source = "incoming",
            report = report,
            line = RingLog.line(mono.get(), "incoming", "OK_HEALTHY", null, id),
            healthClass = PassJournal.HealthClass.HEALTHY,
            creditEligible = true,
            log = true
        )
    }

    private fun incomingReport(c: android.content.Context): Reporter.PassReport =
        request(c, legacyId).report

    /* ------------------------------------------------------------------ evidence */

    @Test
    fun `e8 - a malformed stored kind answers unavailable, never the incoming kind`() {
        val c = ctx()
        legacy(c, kind = "WAT")
        assertTrue("the id is adopted finalized evidence",
            PassJournal.finish(c, request(c, legacyId)) is PassJournal.FinishResult.Duplicate)

        val read = PassJournal.readCompletion(c)
        assertTrue("the malformed group is refused, not substituted: $read",
            read is PassJournal.Read.Invalid)
        assertNull("no empty alert is dispatched from it", PassJournal.pendingAlert(c))

        val report = Remediation.reportFromStored(null, incomingReport(c), saved = true)
        assertEquals(Reporter.Kind.OTHER, report.kind)
        assertEquals("the incoming action must not survive as the record's",
            Reporter.Action.ALERT_ONLY, report.action)
        assertTrue("explicit unavailable wording: ${report.title}", report.title.contains("already recorded"))
        assertTrue("the incoming body never stands in: ${report.body}", report.body.contains("not available"))
        assertTrue(report.saved)
    }

    @Test
    fun `e8 - a malformed stored action answers unavailable`() {
        val c = ctx()
        legacy(c, action = "BUMP_AND_ALERT_MAYBE")
        PassJournal.finish(c, request(c, legacyId))

        assertTrue(PassJournal.readCompletion(c) is PassJournal.Read.Invalid)
        val report = Remediation.reportFromStored(null, incomingReport(c), saved = true)
        assertEquals(Reporter.Action.ALERT_ONLY, report.action)
        assertFalse("FIXED_VERIFIED never pairs with the stored slot",
            report.kind == Reporter.Kind.FIXED_VERIFIED)
    }

    @Test
    fun `e8 - a missing alert text is not exposed as an empty alert`() {
        val c = ctx()
        legacy(c, body = "")
        PassJournal.finish(c, request(c, legacyId))

        assertTrue("the group does not validate — the cold decode would reject it",
            PassJournal.readCompletion(c) is PassJournal.Read.Invalid)
        assertNull("recovery must not post the empty alert", PassJournal.pendingAlert(c))
        // A later write persists the migrated record; the cold decode must still accept the
        // image (an adopted blank-text record was rejected there before).
        PassJournal.nextId(c)
        val cold = c.coldRestart()
        PassJournal.resetProcessForTests()
        assertEquals("the journal stays readable and its total intact", 7,
            PassJournal.state(cold).fixCount)
        assertTrue(PassJournal.readCompletion(cold) is PassJournal.Read.Invalid)
    }

    @Test
    fun `e8 - a missing kind key is refused whole`() {
        val c = ctx()
        legacy(c)
        c.prefs.data.remove(PassJournal.KEY_DONE_KIND)
        PassJournal.resetProcessForTests()
        PassJournal.finish(c, request(c, legacyId))
        assertTrue(PassJournal.readCompletion(c) is PassJournal.Read.Invalid)
    }

    @Test
    fun `e8 - a valid stored group answers with its own fields only`() {
        val c = ctx()
        legacy(c, kind = "SUBMITTED_INCONCLUSIVE", action = "ALERT_ONLY",
            title = "stored title", body = "stored body")
        assertTrue(PassJournal.finish(c, request(c, legacyId)) is PassJournal.FinishResult.Duplicate)

        val stored = (PassJournal.readCompletion(c) as PassJournal.Read.Present).value
        val report = Remediation.reportFromStored(stored, incomingReport(c), saved = true)
        assertEquals(Reporter.Kind.SUBMITTED_INCONCLUSIVE, report.kind)
        assertEquals(Reporter.Action.ALERT_ONLY, report.action)
        assertEquals("stored title", report.title)
        assertEquals("stored body", report.body)
        // None of the incoming call's claims may ride along.
        assertEquals("", report.counts)
        assertEquals("", report.qualification)
        assertTrue(report.facts.isEmpty())
        assertEquals("", report.bootLine ?: "")
        assertFalse("the stored record's own action means no credit was earned", stored.credited)
        assertEquals("the incoming BUMP_AND_ALERT was not imported", Reporter.Action.ALERT_ONLY,
            report.action)
    }

    @Test
    fun `e8 - a conflict answers from the record, flagged unsaved`() {
        val c = ctx()
        legacy(c)
        val conflict = PassJournal.finish(c, request(c, legacyId).copy(source = "different"))
        assertTrue(conflict is PassJournal.FinishResult.Duplicate ||
            conflict is PassJournal.FinishResult.Conflict)
        val report = Remediation.reportFromStored(null, incomingReport(c), saved = false)
        assertFalse(report.saved)
        assertEquals(Reporter.Action.ALERT_ONLY, report.action)
    }

    @Test
    fun `e8 - the unavailable report names the pass and no incoming text`() {
        val c = ctx()
        legacy(c)
        val report = Remediation.reportFromStored(null, incomingReport(c), saved = true)
        assertEquals(legacyId, report.passId)
        assertEquals("Pinardin — earlier pass already recorded", report.title)
        assertEquals(
            "Pass #$legacyId was finalized before this result arrived; the original report text is not available.",
            report.body
        )
    }
}
