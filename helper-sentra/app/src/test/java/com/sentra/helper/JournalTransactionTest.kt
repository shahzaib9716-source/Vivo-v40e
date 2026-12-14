package com.sentra.helper

import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * REVIEW 52 part A: the pass journal is ONE authoritative transactional store.
 *
 * Android's SharedPreferences updates MEMORY before DISK, so `commit() == false` cannot roll
 * back a multi-key read-modify-write. These tests use a [FakePrefs] mode that reproduces that
 * platform behaviour, plus deterministic barriers (rejected keys, one-shot read faults) — no
 * sleeps, no wall clock.
 *
 * The contract under test:
 *  - one serialized blob, one editor, one commit; the CONFIRMED state only advances on a
 *    successful commit, a rejected commit is REJECTED and a lost read-back is INDETERMINATE;
 *  - a START is a prerequisite (no confirmed START ⇒ not started, zero mutations);
 *  - unique identity is reserved WITH the START, separate from ordering, and refuses to hand
 *    out an id from unreadable ordering state;
 *  - the finalized-id set lives in the durable transaction (not a 32-entry cache), duplicates
 *    are byte-preserving no-ops, conflicting payloads are conflicts, unreadable evidence is
 *    closed;
 *  - outcome + completion stamp + credit + history line are one transaction;
 *  - migration happens exactly once, atomically, and never resets a total;
 *  - an unfinished record is reconciled before a new START on every entry path.
 */
class JournalTransactionTest {

    private val mono = AtomicLong(1_000L)

    @Before
    fun setUp() {
        Settings.Secure.reset()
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
    }

    private fun ctx() = android.content.Context().apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun passLines(c: android.content.Context): List<String> =
        EventLog.list(c).filter { "#" in it && "REVIVE" !in it && "PASS_EXCEPTION" !in it }

    private fun stepPass(c: android.content.Context, source: String, byMs: Long = 2_000L) {
        mono.addAndGet(byMs)
        Remediation.run(c, source, force = true)
    }

    private fun blob(c: android.content.Context): String? =
        JournalFiles.image(c)

    /** Seed a raw journal blob (magic line + entries) as the pinned predecessor left it. */
    private fun seed(c: android.content.Context, vararg lines: String) {
        JournalFiles.seedPredecessor(c, (listOf(PassJournal.MAGIC_V2) + lines).joinToString("\n"))
        // A seeded image is a cold process: nothing cached from earlier calls may linger.
        PassJournal.resetProcessForTests()
    }

    /* ------------------------------------------------------------- 1. memory-first rejection */

    @Test
    fun `memory first rejection keeps the confirmed state and a later commit repairs the ghost`() {
        val c = ctx()
        c.journal.memoryFirst = true
        Settings.Secure.masterRow = 0
        stepPass(c, "first")
        assertEquals(1, EventLog.fixCount(c))
        val firstId = (PassJournal.readCompletion(c) as PassJournal.Read.Present).value.id

        // A second START is durable, then the completion commit dies: the durable bytes never
        // move (r58-A E1 — no memory image exists that could run ahead; the WHOLE durable
        // directory is byte-compared across the fault).
        val second = PassJournal.nextId(c)
        val dirBeforeRejection = JournalFiles.snapshot(c)
        Notifier.resetPublicationForTests()
        mono.addAndGet(2_000L)
        JournalFiles.rejectCommitsMatching { it.contains(Regex("\ndoneId=[1-9]")) }
        val rejected = PassJournal.finish(c, request(c, second, "rejected", mono.get()))
        JournalFiles.allowCommits()
        PassJournal.clearInFlight(second)              // the rejected pass died with its process
        assertTrue("a rejected commit is Rejected", rejected is PassJournal.FinishResult.Rejected)
        assertEquals("the rejection left the durable directory byte-for-byte intact",
            dirBeforeRejection, JournalFiles.snapshot(c))
        assertEquals("the confirmed journal still holds ONE pass", firstId,
            (PassJournal.readCompletion(c) as PassJournal.Read.Present).value.id)
        assertEquals("the confirmed total did not advance", 1, PassJournal.state(c).fixCount)
        assertEquals("no ghost history line", 1, passLines(c).size)
        assertTrue("the rejected START stays visible as an interruption",
            PassJournal.state(c).interrupted)
        assertUnconfirmedClaimAuthorizesNothing(c)

        PassJournal.clearInFlight(second)              // the rejected pass died with its process
        // A later commit rebuilds from the AUTHORITATIVE image — nothing to un-poison.
        PassJournal.clearInFlight(second)              // the rejected pass died with its process
        Settings.Secure.masterRow = 0
        mono.addAndGet(2_000L)
        val ok = Remediation.run(c, "second", force = true)!!
        assertTrue(ok.report!!.saved)
        assertEquals("exactly one increment for the second pass", 2, EventLog.fixCount(c))
        assertEquals("the ghost line never became durable", 2, passLines(c).size)
        assertFalse(PassJournal.state(c).interrupted)
        assertEquals(2, PassJournal.state(c).fixCount)
    }

    private fun assertUnconfirmedClaimAuthorizesNothing(c: android.content.Context) {
        assertNull("an unconfirmed delivery claim authorizes nothing (RC2)",
            Notifier.lastAttemptedAlert)
    }

    /* --------------------------------------------------------------- 2. lost read-back */

    @Test
    fun `a commit that succeeds but cannot be read back is indeterminate and reconciles by id`() {
        val c = ctx()
        Settings.Secure.masterRow = 0
        // r59-A (F1): the publish switch lands, but its read-back cannot be confirmed.
        FileJournal.faults.failVerifyFromCommit = 2
        mono.addAndGet(2_000L)
        val report = Remediation.run(c, "uncertain", force = true)!!.report!!
        val passId = report.passId

        // r56-B (RM8): the reconcile by id FOUND this pass durably recorded, so the uncertainty
        // is cleared — "recorded" is exactly what the matching completion supports, and the
        // unsaved mark is withdrawn instead of sticking forever.
        assertTrue("the durable record backs the saved claim", report.saved)
        assertFalse("reconciled ⇒ no unsaved uncertainty left", Remediation.lastPassUnsaved)
        assertEquals(passId, Remediation.lastPassReport?.passId)
        assertNull("nothing was published for an unconfirmed result", Notifier.lastAttemptedAlert)
        assertEquals("no posted marker without a publication", 0L, PassJournal.alertPostedId(c))
        assertEquals("the write itself did land (journal authority)", 1, PassJournal.state(c).fixCount)
        assertEquals(PassJournal.HealthClass.WARNING, PassJournal.state(c).completed?.healthClass)

        // A later read reconciles by pass id: the record is there, its START was cleared by the
        // same commit, and re-finalizing the same pass never credits twice. (r57-A D6: a replay
        // that cannot reproduce the pass's bound evidence is answered from the stored record —
        // as a duplicate when byte-faithful, as a conflict otherwise — never a second credit.)
        val stored = (PassJournal.readCompletion(c) as PassJournal.Read.Present).value
        assertFalse("the landed commit cleared its own START", PassJournal.state(c).interrupted)
        val again = PassJournal.finish(c, replayOf(c, stored))
        assertTrue("a replay of the durable pass never re-credits: $again",
            again is PassJournal.FinishResult.Duplicate || again is PassJournal.FinishResult.Conflict)
        // r57-A (D1): the journal is the authority — the legacy mirror lags until a later
        // successful commit copies it, so these read the confirmed journal, not the mirror.
        assertEquals(1, PassJournal.state(c).fixCount)
        assertEquals(1, PassJournal.dashboard(c).history
            .count { "#" in it && "REVIVE" !in it && "PASS_EXCEPTION" !in it })
    }

    /* --------------------------------------------------------------- 3. START prerequisite */

    @Test
    fun `a rejected START writes nothing and the pass reports not started`() {
        val c = ctx()
        // The START commit cannot land (r58-A: the fault rejects the commit whose image
        // stages a pending marker).
        FileJournal.faults.commitPredicate = { it.contains(Regex("\npending=[1-9]")) }

        val report = Remediation.run(c, "nostart", force = true)!!.report!!

        assertFalse(report.saved)
        assertTrue("the surface says the check did not start: ${report.title}",
            report.title.lowercase().contains("not started"))
        assertTrue(PassJournal.readStart(c) is PassJournal.Read.Absent)
        assertTrue(PassJournal.readCompletion(c) is PassJournal.Read.Absent)
        // r54-b: no pass record and no credit — only (at most) a delivery attempt may exist.
        assertEquals("no credit", 0, PassJournal.state(c).fixCount ?: 0)
        assertTrue("never 'posted' without an accepted call: ${PassJournal.delivery(c)}",
            PassJournal.delivery(c).state in setOf(
                PassJournal.DeliveryState.NONE,
                PassJournal.DeliveryState.ATTEMPTED,
                PassJournal.DeliveryState.FAILED
            ))
        assertTrue(EventLog.list(c).isEmpty())
        assertTrue("the caveat is published",
            Notifier.lastAttemptedAlert?.second?.contains("Result not saved") == true)
    }

    @Test
    fun `no confirmed START means an unsaved result even if finish is called directly`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        c.prefs.data.remove(PassJournal.KEY_START_ID)
        c.prefs.data.remove(PassJournal.KEY_START_MS)
        // no pending record in the journal (a COMPLETE record otherwise)
        seed(c, "boot=1", "seq=0", "last=$id", "schema=1", "legacy=", "legacyKnown=1",
            "count=", "countEver=0", "dedup=1", "fin=", "history=", "noted=0",
            "alertPosted=0", "delivery=0:NONE:0", "lastRunMs=0", "creditId=0", "logMono=0")

        val res = PassJournal.finish(c, request(c, id, "direct", 1L))

        assertTrue("finish without a START must be refused: $res",
            res is PassJournal.FinishResult.NotStarted)
        assertEquals("only the seed's own allocation write", 1, FileJournal.stats.commits.get())
        // RM7: the adopting commit initialises a known live zero on a genuinely fresh store.
        assertEquals("0", c.prefs.data[EventLog.KEY_FIX_COUNT])
        assertTrue(EventLog.list(c).isEmpty())
    }

    /* --------------------------------------------------------------- 4. durable dedup */

    @Test
    fun `a duplicate after thirty two newer completions is still a no-op`() {
        val c = ctx()
        val first = PassJournal.nextId(c)
        PassJournal.begin(c, first, 1L)
        assertTrue(PassJournal.finish(c, request(c, first, "oldest", 1L)) is PassJournal.FinishResult.Saved)

        repeat(40) { i ->
            val id = PassJournal.nextId(c)
            PassJournal.begin(c, id, 2L + i)
            assertTrue(PassJournal.finish(c, request(c, id, "newer$i", 2L + i)) is PassJournal.FinishResult.Saved)
        }
        assertEquals(41, EventLog.fixCount(c))
        assertEquals("history is a ring", RingLog.CAP, passLines(c).size)

        val replay = PassJournal.finish(c, request(c, first, "oldest", 1L))

        assertTrue("an evicted id must still be a duplicate: $replay",
            replay is PassJournal.FinishResult.Duplicate)
        assertEquals("no second credit after 40 newer passes", 41, EventLog.fixCount(c))
        assertEquals(RingLog.CAP, passLines(c).size)
    }

    @Test
    fun `the same id with a different payload is a conflict and changes nothing`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        PassJournal.begin(c, id, 1L)
        assertTrue(PassJournal.finish(c, request(c, id, "original", 5_000L)) is PassJournal.FinishResult.Saved)
        val stored = (PassJournal.readCompletion(c) as PassJournal.Read.Present).value
        val writes = c.prefs.writes

        val conflict = PassJournal.finish(c, request(c, id, "different", 9_999L))

        assertTrue("a different payload under the same id is a conflict: $conflict",
            conflict is PassJournal.FinishResult.Conflict)
        assertEquals("no write for a conflict", writes, c.prefs.writes)
        assertEquals(1, EventLog.fixCount(c))
        assertEquals(1, passLines(c).size)
        val after = (PassJournal.readCompletion(c) as PassJournal.Read.Present).value
        assertEquals(stored.line, after.line)
        assertEquals(stored.completedMs, after.completedMs)
    }

    @Test
    fun `an unreadable finalized-id set fails closed`() {
        val c = ctx()
        seed(c, "boot=1", "seq=3", "last=1000003", "schema=1", "legacy=", "legacyKnown=1",
            "count=7", "countEver=1", "dedup=1", "history=", "noted=0", "alertPosted=0",
            "delivery=0:NONE:0", "lastRunMs=0", "creditId=0", "logMono=0",
            "fin=1000001:zzz,broken", "pending=1000004:1")

        val res = PassJournal.finish(c, request(c, 1000004, "unknown-dedup", 1L))
        assertTrue("unreadable dedup evidence is indeterminate: $res",
            res is PassJournal.FinishResult.Indeterminate)
        val writes = FileJournal.stats.commits.get()
        val again = PassJournal.finish(c, request(c, 1000004, "unknown-dedup", 1L))
        assertTrue(again is PassJournal.FinishResult.Indeterminate)
        assertEquals("fail closed means zero mutations", writes, FileJournal.stats.commits.get())
        assertTrue(PassJournal.readCompletion(c) is PassJournal.Read.Absent)
    }

    /* --------------------------------------------------------------- 5. identity */

    @Test
    fun `identity state that cannot be written never reuses an id`() {
        val c = ctx()
        val first = PassJournal.startPass(c, 1L)
        assertTrue(first is PassJournal.StartResult.Started)
        val id1 = (first as PassJournal.StartResult.Started).id
        JournalFiles.rejectCommitsMatching { "\nseq=" in it }

        PassJournal.resetProcessForTests()              // cold process, same storage
        val refused = PassJournal.startPass(c, 2L)
        assertTrue("an unpersisted identity is refused: $refused",
            refused is PassJournal.StartResult.Refused)

        JournalFiles.allowCommits()
        val second = PassJournal.startPass(c, 3L)
        assertTrue(second is PassJournal.StartResult.Started)
        assertTrue("the new id must be above the old one",
            (second as PassJournal.StartResult.Started).id > id1)
    }

    @Test
    fun `two processes over one image never allocate the same id`() {
        val a = ctx()
        val b = android.content.Context(a.prefs)          // second process, same prefs file

        val one = PassJournal.startPass(a, 1L) as PassJournal.StartResult.Started
        PassJournal.resetProcessForTests()
        val two = PassJournal.startPass(b, 2L) as PassJournal.StartResult.Started

        assertNotEquals("a reused id would collide", one.id, two.id)
        assertTrue(two.id > one.id)
    }

    @Test
    fun `a corrupt seed is repaired from the ordering floor`() {
        val c = ctx()
        seed(c, "boot=-4", "seq=-9", "last=3000007", "schema=1", "legacy=", "legacyKnown=1",
            "count=", "countEver=0", "dedup=1", "fin=", "history=", "noted=0",
            "alertPosted=0", "delivery=0:NONE:0", "lastRunMs=0", "creditId=0", "logMono=0")

        val started = PassJournal.startPass(c, 1L)

        assertTrue(started is PassJournal.StartResult.Started)
        val id = (started as PassJournal.StartResult.Started).id
        assertTrue("must stay above the last id: $id", id > 3000007L)
        assertTrue("must be positive", id > 0L)
    }

    @Test
    fun `unreadable ordering state refuses allocation without a fake id`() {
        val c = ctx()
        seed(c, "boot=1", "seq=0", "last=notanumber", "schema=1", "legacy=", "legacyKnown=1",
            "count=", "countEver=0", "dedup=1", "fin=", "history=", "noted=0",
            "alertPosted=0", "delivery=0:NONE:0", "lastRunMs=0", "creditId=0", "logMono=0")

        val started = PassJournal.startPass(c, 1L)

        assertTrue("a fake id is worse than none: $started", started is PassJournal.StartResult.Refused)
        assertTrue("no START may look present", PassJournal.readStart(c) !is PassJournal.Read.Present)
    }

    /* --------------------------------------------------------------- 6. migration */

    @Test
    fun `the first credited pass on a fresh store initialises provenance atomically`() {
        val c = ctx()
        Settings.Secure.masterRow = 0

        val report = Remediation.run(c, "fresh", force = true)!!.report!!

        assertTrue(report.saved)
        assertEquals("1", c.prefs.data[EventLog.KEY_FIX_COUNT])
        assertTrue("runtime-proven provenance is one", JournalFiles.image(c)!!.lines().any { it == "schema=1" })
        assertTrue("runtime-proven provenance is zero, not legacy",
            (blob(c) ?: "").contains("legacy=0"))
        assertNull("a fresh store has no legacy head", PassJournal.state(c).legacyCount)
    }

    @Test
    fun `a quiet first pass records the schema with a known live zero`() {
        val c = ctx()

        val report = Remediation.run(c, "quiet", force = true)!!.report!!

        assertTrue(report.saved)
        assertTrue("runtime-proven provenance is one", JournalFiles.image(c)!!.lines().any { it == "schema=1" })
        // RM7: a genuinely fresh store initialises a known LIVE zero, not 'unavailable'.
        assertEquals("0", c.prefs.data[EventLog.KEY_FIX_COUNT])
        assertNull("an uncredited fresh pass owns no legacy head", PassJournal.state(c).legacyCount)
        assertFalse("legacy 0 must not read as malformed", PassJournal.state(c).legacyInvalid)
        assertEquals(0, PassJournal.state(c).fixCount)
    }

    @Test
    fun `an absent live total with prior evidence is incomplete and never resets to one`() {
        val c = ctx()
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "17"
        Settings.Secure.masterRow = 0
        stepPass(c, "migrate")
        assertEquals(18, EventLog.fixCount(c))
        assertEquals(17, PassJournal.state(c).legacyCount)

        // The live total disappears while schema + legacy evidence survive: in a real record
        // the absent total is the EMPTY count field (strict decode, r57-A D5).
        val raw = blob(c)!!.lines().filterNot { it.startsWith("count=") } + "count="
        JournalFiles.write(c, raw.joinToString("\n"))
        c.prefs.data.remove(EventLog.KEY_FIX_COUNT)
        PassJournal.resetProcessForTests()

        mono.addAndGet(2_000L)
        val report = Remediation.run(c, "incomplete", force = true)!!.report!!

        assertTrue("the pass still saves", report.saved)
        assertNull("an absent total with history is unknown, never 1", PassJournal.state(c).fixCount)
        assertNull("and no new total is invented", c.prefs.data[EventLog.KEY_FIX_COUNT])
        assertEquals(17, PassJournal.state(c).legacyCount)
    }

    @Test
    fun `a saturated total saves without a second increment claim`() {
        val c = ctx()
        c.prefs.data[EventLog.KEY_FIX_COUNT] = Int.MAX_VALUE.toString()
        Settings.Secure.masterRow = 0

        val report = Remediation.run(c, "saturated", force = true)!!.report!!

        assertTrue("the pass is durable", report.saved)
        assertEquals(Int.MAX_VALUE.toString(), c.prefs.data[EventLog.KEY_FIX_COUNT])
        val stored = (PassJournal.readCompletion(c) as PassJournal.Read.Present).value
        assertFalse("nothing was incremented", stored.credited)
        assertEquals(Int.MAX_VALUE, PassJournal.state(c).fixCount)
    }

    /* --------------------------------------------------------------- 7. interruption */

    @Test
    fun `a trigger before recovery reconciles the interruption first`() {
        val c = ctx()
        val dead = (PassJournal.startPass(c, 111_000L) as PassJournal.StartResult.Started).id
        PassJournal.resetProcessForTests()                 // the pass died before finishing

        mono.addAndGet(2_000L)
        val report = Remediation.run(c, "trigger", force = true)!!.report!!

        assertTrue(report.saved)
        val history = EventLog.list(c)
        assertTrue("the leftover START is noted: $history", history.any { it.contains("INTERRUPTED") })
        val interruptedLine = history.indexOfFirst { it.contains("INTERRUPTED") }
        val newLine = history.indexOfFirst { it.contains("trigger") }
        // History is newest-first, so the notice must sit BELOW the new pass line.
        assertTrue("the notice precedes the new pass: $history", newLine >= 0 && interruptedLine > newLine)
        assertTrue("its stamp is carried", history[interruptedLine].contains(RingLog.stamp(111_000L)))
        assertFalse("the new pass owns the journal now", PassJournal.state(c).interrupted)
        assertNotEquals(dead, PassJournal.state(c).completed?.id)
    }

    @Test
    fun `a rejected interruption write keeps the interruption unresolved`() {
        val c = ctx()
        val dead = (PassJournal.startPass(c, 5_000L) as PassJournal.StartResult.Started).id
        PassJournal.resetProcessForTests()
        JournalFiles.rejectNextCommit()

        val refused = Remediation.run(c, "blocked", force = true)!!.report!!
        assertFalse(refused.saved)
        assertTrue("still unresolved", PassJournal.state(c).interrupted)
        assertEquals("the dead pass is still the marker", dead, PassJournal.state(c).start?.id)
        assertFalse("no notice was made durable", EventLog.list(c).any { it.contains("INTERRUPTED") })

        JournalFiles.allowCommits()
        mono.addAndGet(2_000L)
        val report = Remediation.run(c, "retry", force = true)!!.report!!
        assertTrue(report.saved)
        assertTrue(EventLog.list(c).any { it.contains("INTERRUPTED") })
    }

    @Test
    fun `a start record without a stamp stays unknown, never epoch`() {
        val c = ctx()
        seed(c, "boot=1", "seq=5", "last=1000005", "schema=1", "legacy=", "legacyKnown=1",
            "count=", "countEver=0", "dedup=1", "fin=", "history=", "noted=0",
            "alertPosted=0", "delivery=0:NONE:0", "lastRunMs=0", "creditId=0", "logMono=0",
            "pending=1000005:")

        val state = PassJournal.state(c)

        assertTrue(state.interrupted)
        assertEquals(EventLog.FieldState.PRESENT, state.startState)
        assertEquals(0L, state.start?.startedMs)

        Remediation.recover(c)
        val line = EventLog.list(c).first { it.contains("INTERRUPTED") }
        assertTrue("must not print an epoch stamp: $line", line.contains("time unknown"))
    }

    /* --------------------------------------------------------------- 8. ordering + credit */

    @Test
    fun `finish clears only its own START`() {
        val c = ctx()
        val older = PassJournal.nextId(c)
        PassJournal.begin(c, older, 1L)
        val newer = PassJournal.nextId(c)
        PassJournal.begin(c, newer, 2L)              // 23 replaced the START of 22

        assertTrue(PassJournal.finish(c, request(c, older, "late", 3L)) is PassJournal.FinishResult.Saved)
        assertEquals("22 must not erase 23's START", newer, PassJournal.state(c).start?.id)

        assertTrue(PassJournal.finish(c, request(c, newer, "new", 4L)) is PassJournal.FinishResult.Saved)
        assertNull(PassJournal.state(c).start)
    }

    /** Byte-faithful replay of a stored record (what a retrigger of the same pass looks like). */
    private fun replayOf(c: android.content.Context, stored: PassJournal.Completion): PassJournal.Finish {
        val report = Reporter.freeze(
            EnforceOutcome(tier = Enforcer.tier(c), changed = listOf("accessibility master ON"),
                blocked = emptyList(), healthyAtStart = false),
            null, stored.id
        ).copy(
            kind = Reporter.Kind.valueOf(stored.kind),
            action = Reporter.Action.valueOf(stored.action),
            title = stored.title,
            body = stored.body
        )
        return PassJournal.Finish(
            id = stored.id, completedMs = stored.completedMs, source = stored.source,
            report = report, line = stored.line, healthClass = stored.healthClass,
            creditEligible = true, log = true
        )
    }

    /** Helper mirroring the production `Finish` shape. */
    private fun request(
        c: android.content.Context,
        id: Long,
        source: String,
        at: Long,
        kind: Reporter.Kind = Reporter.Kind.FIXED_VERIFIED,
        action: Reporter.Action = Reporter.Action.BUMP_AND_ALERT
    ): PassJournal.Finish {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(c),
            changed = listOf("accessibility master ON"),
            blocked = emptyList(),
            healthyAtStart = false
        )
        val frozen = Reporter.freeze(outcome, null, id)
        val report = frozen.copy(kind = kind, action = action, title = "Pinardin $kind", body = "$source body")
        val line = RingLog.line(at, source, kind.name, null, id)
        return PassJournal.Finish(
            id = id,
            completedMs = 1_700_000_000_000L + at,
            source = source,
            report = report,
            line = line,
            healthClass = if (kind == Reporter.Kind.OK_HEALTHY) PassJournal.HealthClass.HEALTHY
            else PassJournal.HealthClass.WARNING,
            creditEligible = kind != Reporter.Kind.OK_HEALTHY,
            log = true
        )
    }
}
