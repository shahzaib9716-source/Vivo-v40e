package com.sentra.helper

import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * r57-A (review 54 D1–D9): storage/import/identity half.
 *
 * Every fault here is REAL and CONSUMED by the code under test, every cold reload restores from
 * the DURABLE image ([android.content.FakePrefs.disk] via [android.content.Context.coldRestart]),
 * and every byte-preserving claim is checked with a byte compare of the encoded record.
 *
 *  - D1 the journal persists in its OWN store: an unrelated commit cannot flush a rejected
 *    (memory-staged) blob to disk, and a cold reload never counts a completion the journal
 *    refused;
 *  - D2 an acknowledged interruption RETIRES the reservation — warm, cold and after the
 *    replacement START, a late completion of the retired id is refused byte-preservingly;
 *  - D3 legacy import folds every ordering/completion/ack/credit input into the right set or
 *    floor, refuses to lose credit evidence, and never invents a fresh zero;
 *  - D4 an unreadable legacy history refuses migration (nothing cached or committed) and the
 *    migration is retried once the fault clears;
 *  - D5 strict versioned decode: the deletion/malformed matrix over REAL encoded records never
 *    re-credits, never resets the total, never re-dispatches;
 *  - D6 a versioned digest binds ordered extras + boot output; old-format digests are legacy
 *    evidence, never conflicts, and legacy empty digests never block the START;
 *  - D7 duplicates answer from the STORED record or say the payload is unavailable;
 *  - D8 identity-less diagnostics stay outside pass delivery state; the attempt cap is enforced
 *    inside the atomic claim;
 *  - D9 two INDEPENDENT warmed instances on one image never double-reserve: allocation is
 *    compare-and-set against the durable image, and the stale writer re-derives.
 */
class R57AStorageIdentityTest {

    private val mono = AtomicLong(1_000L)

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
    }

    private fun ctx() = android.content.Context().apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun blob(c: android.content.Context): String? =
        JournalFiles.image(c)

    /** Canonical COMPLETE journal record of the PINNED PREDECESSOR, with overrides. */
    private fun canonical(vararg overrides: Pair<String, String>): String {
        val map = linkedMapOf(
            "boot" to "1", "seq" to "0", "last" to "0", "schema" to "1", "legacy" to "",
            "legacyKnown" to "1", "count" to "", "countEver" to "0", "dedup" to "1",
            "fin" to "", "history" to "", "noted" to "0", "alertPosted" to "0",
            "delivery" to "0:NONE:0", "lastRunMs" to "0", "creditId" to "0", "logMono" to "0"
        )
        overrides.forEach { (k, v) -> map[k] = v }
        return (listOf(PassJournal.MAGIC_V2) + map.map { (k, v) -> "$k=$v" }).joinToString("\n")
    }

    private fun seed(c: android.content.Context, vararg overrides: Pair<String, String>) {
        // A predecessor record lives in the predecessor's own authority; the file store is
        // uninitialized — exactly the E4 upgrade entry point.
        JournalFiles.seedPredecessor(c, canonical(*overrides))
        PassJournal.resetProcessForTests()
    }

    private fun dropLine(blob: String, prefix: String): String =
        blob.lines().filterNot { it.startsWith(prefix) }.joinToString("\n")

    private fun replaceLine(blob: String, prefix: String, replacement: String): String =
        blob.lines().joinToString("\n") { if (it.startsWith(prefix)) replacement else it }

    private fun request(
        c: android.content.Context,
        id: Long,
        source: String = "r57",
        kind: Reporter.Kind = Reporter.Kind.FIXED_VERIFIED,
        eligible: Boolean = kind != Reporter.Kind.OK_HEALTHY,
        extra: List<String> = emptyList(),
        bootLine: String? = null
    ): PassJournal.Finish {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(c),
            changed = listOf("accessibility master ON"),
            blocked = emptyList(),
            healthyAtStart = false
        )
        val frozen = Reporter.freeze(outcome, null, id)
        val report = frozen.copy(
            kind = kind, action = Reporter.Action.BUMP_AND_ALERT,
            title = "Pinardin $kind", body = "$source body"
        )
        return PassJournal.Finish(
            id = id,
            completedMs = 1_700_000_000_000L + id,
            source = source,
            report = report,
            line = RingLog.line(mono.get(), source, kind.name, null, id),
            healthClass = if (kind == Reporter.Kind.OK_HEALTHY) PassJournal.HealthClass.HEALTHY
            else PassJournal.HealthClass.WARNING,
            creditEligible = eligible,
            log = true,
            extra = extra,
            bootLine = bootLine
        )
    }

    /* ================================================================== D1 */

    @Test
    fun `d1 - an unrelated commit cannot flush a rejected journal blob into the cold image`() {
        val c = ctx()
        c.journal.memoryFirst = true                       // platform semantics: memory first
        c.prefs.memoryFirst = true

        // A first pass records normally and a second pass's START is durable…
        val first = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, first, "kept")) is PassJournal.FinishResult.Saved)
        val second = PassJournal.nextId(c)

        // …then storage rejects the completion commit. r58-A (E1): the durable directory is
        // the whole truth — there is no memory image a later unrelated writer could flush.
        val dirBeforeRejection = JournalFiles.snapshot(c)
        JournalFiles.rejectNextCommit()
        val rejected = PassJournal.finish(c, request(c, second, "rejected"))
        JournalFiles.allowCommits()
        assertTrue(rejected is PassJournal.FinishResult.Rejected)
        assertEquals("the rejected commit left no durable trace at all",
            dirBeforeRejection, JournalFiles.snapshot(c))

        // An UNRELATED writer commits to the shared store — the old flush vector.
        assertTrue(SafeStore.putStringBlocking(c, "unrelated_note", "x"))

        // Cold reload from the DURABLE image (the process died with its memory).
        val cold = c.coldRestart()
        PassJournal.resetProcessForTests()

        assertEquals("the cold journal still holds exactly the confirmed pass",
            first, (PassJournal.readCompletion(cold) as PassJournal.Read.Present).value.id)
        assertEquals("and the confirmed count", 1, PassJournal.state(cold).fixCount)
        assertFalse("the shared store never carries the journal blob",
            cold.prefs.data.containsKey(PassJournal.KEY_BLOB))
        assertFalse("the rejected pass was never counted after the reload",
            blob(cold)!!.contains("rejected"))
    }

    @Test
    fun `d1 - a cold reload after an unrelated commit keeps the confirmed history image`() {
        val c = ctx()
        c.journal.memoryFirst = true
        val first = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, first, "kept")) is PassJournal.FinishResult.Saved)
        val second = PassJournal.nextId(c)
        JournalFiles.rejectNextCommit()
        assertTrue(PassJournal.finish(c, request(c, second, "rejected")) is PassJournal.FinishResult.Rejected)
        JournalFiles.allowCommits()
        assertTrue(SafeStore.putStringBlocking(c, "unrelated_note", "x"))

        val cold = c.coldRestart()
        PassJournal.resetProcessForTests()

        assertEquals("exactly one durable history line", 1, EventLog.list(cold).size)
        assertNull("the rejected line is gone with the process memory",
            EventLog.list(cold).firstOrNull { it.contains("rejected") })
    }

    /* ================================================================== D2 */

    @Test
    fun `d2 - an acknowledged interruption retires the reservation everywhere`() {
        val c = ctx()
        val dead = (PassJournal.startPass(c, 1_000L) as PassJournal.StartResult.Started).id
        PassJournal.resetProcessForTests()                 // the pass dies before finishing
        assertTrue(PassJournal.reconcile(c, 5_000L))       // the interruption is acknowledged

        // warm: the retired id is refused byte-preservingly
        val warmBefore = blob(c)
        val warm = PassJournal.finish(c, request(c, dead, "late"))
        assertTrue("a retired reservation no longer vouches for a completion: $warm",
            warm is PassJournal.FinishResult.NotStarted)
        assertEquals("the refusal wrote nothing", warmBefore, blob(c))
        assertEquals("and nothing was credited", 0, PassJournal.state(c).fixCount)

        // cold: decode must not resurrect the retired id from historical evidence
        PassJournal.resetProcessForTests()
        val cold = PassJournal.finish(c, request(c, dead, "late"))
        assertTrue("cold too: $cold", cold is PassJournal.FinishResult.NotStarted)
        assertEquals(warmBefore, blob(c))

        // after the replacement START the reconciled set is the replacement's, not the dead id's
        val replacement = (PassJournal.startPass(c, 9_000L) as PassJournal.StartResult.Started).id
        assertTrue(replacement > dead)
        val after = PassJournal.finish(c, request(c, dead, "late"))
        assertTrue("still refused after the replacement START: $after",
            after is PassJournal.FinishResult.NotStarted)
        val afterBlob = blob(c)!!
        assertEquals("the retirement watermark never moved",
            warmBefore!!.lines().filter { it.startsWith("noted=") },
            afterBlob.lines().filter { it.startsWith("noted=") })
        assertEquals("no late line was ever recorded for the retired id",
            warmBefore.lines().filter { it.startsWith("history=") },
            afterBlob.lines().filter { it.startsWith("history=") })
        assertEquals("only the replacement is credited", 0, PassJournal.state(c).fixCount)
        assertTrue(PassJournal.finish(c, request(c, replacement, "new")) is PassJournal.FinishResult.Saved)
        assertEquals(1, PassJournal.state(c).fixCount)
    }

    /* ================================================================== D3 */

    @Test
    fun `d3 - the legacy singular credit id is finalized evidence, never reusable`() {
        val c = ctx()
        c.prefs.data[EventLog.KEY_CREDIT_ID] = 1_000_001L  // pass_credit_id: credit IS durable
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "3"
        PassJournal.resetProcessForTests()

        val id = (PassJournal.startPass(c, 1L) as PassJournal.StartResult.Started).id
        assertTrue("the credited legacy id raises the floor: $id", id > 1_000_001L)

        val replay = PassJournal.finish(c, request(c, 1_000_001L, "replayed"))
        assertTrue("a replay of the credited id is a duplicate: $replay",
            replay is PassJournal.FinishResult.Duplicate)
        assertEquals("no second credit", 3, PassJournal.state(c).fixCount)
    }

    @Test
    fun `d3 - unreadable legacy credit ids fail dedup closed after a restart`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_CREDIT_IDS] = "1000001,1000002"
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "5"
        c.prefs.failReadsForKey = PassJournal.KEY_CREDIT_IDS      // the fault at migration time
        PassJournal.resetProcessForTests()

        val refused = PassJournal.startPass(c, 1L)
        assertTrue("credit evidence that cannot be read refuses the START: $refused",
            refused is PassJournal.StartResult.Refused)
        assertTrue("nothing was committed over the unreadable evidence", blob(c) == null)

        c.prefs.failReadsForKey = null
        PassJournal.resetProcessForTests()                 // restart after the fault cleared

        val id = (PassJournal.startPass(c, 1L) as PassJournal.StartResult.Started).id
        assertTrue("the now-readable credit ids raise the floor: $id", id > 1_000_002L)
        val replay = PassJournal.finish(c, request(c, 1_000_001L, "after restart"))
        assertTrue("the adopted credit evidence answers as a duplicate: $replay",
            replay is PassJournal.FinishResult.Duplicate)
        assertEquals("no credit was invented", 5, PassJournal.state(c).fixCount)
    }

    @Test
    fun `d3 - legacy completion and posted floors fence identity and delivery`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_ALERT_POSTED_ID] = 1_000_001L
        c.prefs.data[PassJournal.KEY_ALERT_STATE_ID] = 1_000_001L
        c.prefs.data[PassJournal.KEY_DONE_ID] = 1_000_001L
        c.prefs.data[PassJournal.KEY_DONE_MS] = 0L         // the record itself cannot decode
        c.prefs.data[PassJournal.KEY_BOOT] = 1L
        c.prefs.data[PassJournal.KEY_SEQ] = 0L
        PassJournal.resetProcessForTests()

        val id = (PassJournal.startPass(c, 1L) as PassJournal.StartResult.Started).id
        assertTrue("must allocate above every legacy floor: $id", id > 1_000_001L)

        assertTrue(PassJournal.finish(c, request(c, id, "fresh")) is PassJournal.FinishResult.Saved)
        Remediation.publish(c, id, "fresh", request(c, id).report, unsaved = false)
        assertNotNull("a fresh id is not 'already delivered'", Notifier.lastAttemptedAlert)
        assertEquals(id, PassJournal.delivery(c).id)
    }

    @Test
    fun `d3 - a credited completion without a total is prior evidence, never a fresh zero`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_DONE_ID] = 1_000_001L
        c.prefs.data[PassJournal.KEY_DONE_MS] = 500L
        c.prefs.data[PassJournal.KEY_DONE_CREDIT] = true
        PassJournal.resetProcessForTests()

        val dash = PassJournal.dashboard(c)
        assertNull("a recorded completion means the store is NOT a fresh zero: ${dash.fixCount}",
            dash.fixCount)
        assertFalse("a completed pass is never 'never ran'", dash.freshInstall)
        // The next eligible pass saves but invents no total.
        val id = (PassJournal.startPass(c, 1L) as PassJournal.StartResult.Started).id
        val res = PassJournal.finish(c, request(c, id, "next"))
        assertTrue(res is PassJournal.FinishResult.Saved)
        assertFalse("evidence without a total takes no credit",
            (res as PassJournal.FinishResult.Saved).credited)
        assertNull(PassJournal.state(c).fixCount)
    }

    /* ================================================================== D4 */

    @Test
    fun `d4 - an unreadable legacy history refuses migration until the fault clears`() {
        val c = ctx()
        val legacy = RingLog.encode(listOf("older evidence line"))
        c.prefs.data[EventLog.KEY] = legacy
        c.prefs.data[PassJournal.KEY_START_ID] = 555L
        c.prefs.data[PassJournal.KEY_START_MS] = 1_000L
        c.prefs.failReadsForKey = EventLog.KEY
        PassJournal.resetProcessForTests()

        val report = Remediation.run(c, "legacy-fault", force = true)!!.report!!
        assertFalse("the pass itself is unsaved", report.saved)
        assertEquals("the original history bytes were never touched", legacy, c.prefs.data[EventLog.KEY])
        assertNull("nothing was cached or committed: no journal blob exists", blob(c))
        assertTrue("the START path refuses while the evidence is unreadable",
            PassJournal.readStart(c) is PassJournal.Read.Unreadable)
        assertFalse("reconciliation stays open", PassJournal.reconcile(c, mono.get()))
        assertTrue("the delivery path refuses too (no diagnostic dispatch)",
            Notifier.lastAttemptedAlert == null)

        // The fault clears: the migration is retried on the next use and lands.
        c.prefs.failReadsForKey = null
        PassJournal.resetProcessForTests()
        assertTrue(PassJournal.reconcile(c, mono.get()))
        assertTrue("the adopted ring keeps its original line",
            EventLog.list(c).contains("older evidence line"))
        val id = (PassJournal.startPass(c, mono.get()) as PassJournal.StartResult.Started).id
        assertTrue("allocation resumes above the legacy reservation: $id", id > 555L)
        val saved = PassJournal.finish(c, request(c, id, "recovered"))
        assertTrue("full recovery after the fault cleared: $saved",
            saved is PassJournal.FinishResult.Saved)
    }

    /* ================================================================== D5 */

    @Test
    fun `d5 - deleting any mandatory field from a real record is rejected without rewrite`() {
        // r57-B: the permanent fin evidence moved OUT of the blob into its own sharded keys,
        // so `fin=` is no longer a blob field (the shards are validated where they live).
        val mandatory = listOf(
            "boot=", "seq=", "last=", "schema=", "legacy=", "legacyKnown=", "count=",
            "countEver=", "dedup=", "history=", "noted=", "alertPosted=",
            "delivery=", "lastRunMs=", "creditId=", "logMono="
        )
        for (prefix in mandatory) {
            val c = ctx()
            val done = PassJournal.nextId(c)
            assertTrue(PassJournal.finish(c, request(c, done, "kept")) is PassJournal.FinishResult.Saved)
            assertTrue(PassJournal.begin(c, done + 1, 5_000L))
            val base = blob(c)!!
            val edited = dropLine(base, prefix)
            JournalFiles.write(c, edited)
            PassJournal.resetProcessForTests()             // cold reload of the edited record

            val res = PassJournal.finish(c, request(c, done + 1, "matrix"))
            assertTrue("$prefix: a deleted field is a strict rejection: $res",
                res is PassJournal.FinishResult.Indeterminate)
            assertEquals("$prefix: no rewrite, no repair", edited, blob(c))
            assertEquals("$prefix: the confirmed total never moves (never reset to 1)",
                "1", c.prefs.data[EventLog.KEY_FIX_COUNT])

            // and a replay of the finalized pass must not re-credit either
            val replay = PassJournal.finish(c, request(c, done, "matrix-replay"))
            assertTrue("$prefix: missing evidence never re-credits: $replay",
                replay is PassJournal.FinishResult.Indeterminate)
            assertEquals("1", c.prefs.data[EventLog.KEY_FIX_COUNT])
        }
    }

    @Test
    fun `d5 - malformed flags, duplicate keys and broken groups are rejected`() {
        data class Case(val name: String, val edit: (String) -> String)
        val cases = listOf(
            Case("historyKnown flag garbage") { replaceLine(it, "history=", "history=\u0003\u0003\nhistoryKnown=broken") },
            Case("countEver flag garbage") { replaceLine(it, "countEver=", "countEver=2") },
            Case("dedup flag garbage") { replaceLine(it, "dedup=", "dedup=yes") },
            Case("duplicate key") { it + "\nlast=99" },
            // r57-B: fin lines no longer exist in the blob (sharded instead) — a duplicate
            // reservation line exercises the same duplicate-key strictness.
            Case("duplicate res key") { it + "\nres=1" },
            Case("history escape garbage") { replaceLine(it, "history=", "history=%ZZ") },
            Case("delivery garbage") { replaceLine(it, "delivery=", "delivery=oops") },
            Case("delivery bad state") { replaceLine(it, "delivery=", "delivery=0:WAT:0") },
            Case("delivery negative attempts") { replaceLine(it, "delivery=", "delivery=0:NONE:-2") },
            Case("negative count") { replaceLine(it, "count=", "count=-4") },
            Case("garbage last") { replaceLine(it, "last=", "last=notanumber") }
        )
        for (case in cases) {
            val c = ctx()
            val done = PassJournal.nextId(c)
            assertTrue(PassJournal.finish(c, request(c, done, "kept")) is PassJournal.FinishResult.Saved)
            assertTrue(PassJournal.begin(c, done + 1, 5_000L))
            val base = blob(c)!!
            val edited = case.edit(base)
            JournalFiles.write(c, edited)
            PassJournal.resetProcessForTests()

            val res = PassJournal.finish(c, request(c, done + 1, "malformed"))
            assertTrue("${case.name}: rejected, not salvaged: $res",
                res is PassJournal.FinishResult.Indeterminate)
            assertEquals("${case.name}: no rewrite", edited, blob(c))
            assertEquals("${case.name}: no credit", "1", c.prefs.data[EventLog.KEY_FIX_COUNT])
        }
    }

    @Test
    fun `d5 - a completion record without its title or body never dispatches an empty alert`() {
        for (prefix in listOf("doneTitle=", "doneBody=")) {
            val c = ctx()
            val id = PassJournal.nextId(c)
            assertTrue(PassJournal.finish(c, request(c, id, "kept")) is PassJournal.FinishResult.Saved)
            val base = blob(c)!!
            val edited = dropLine(base, prefix)
            JournalFiles.write(c, edited)
            PassJournal.resetProcessForTests()

            assertTrue("the broken record is unreadable, not a usable completion",
                PassJournal.readCompletion(c) !is PassJournal.Read.Present)
            Remediation.recover(c)                     // recovery must not throw or dispatch
            assertNull("no empty alert was dispatched for a broken record",
                Notifier.lastAttemptedAlert)
            assertEquals("no rewrite", edited, blob(c))
        }
    }

    /* ================================================================== D6 */

    @Test
    fun `d6 - changed bound evidence conflicts and a faithful replay is byte-preserving`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, id, "orig", extra = listOf("pre line"))) is
            PassJournal.FinishResult.Saved)
        val base = blob(c)!!

        val changedExtra = PassJournal.finish(c, request(c, id, "orig", extra = listOf("different")))
        assertTrue("a different bound evidence sequence is a conflict: $changedExtra",
            changedExtra is PassJournal.FinishResult.Conflict)
        assertEquals("a conflict changes nothing", base, blob(c))

        val changedBoot = PassJournal.finish(c, request(c, id, "orig", bootLine = "boot said otherwise"))
        assertTrue("a different boot output is a conflict: $changedBoot", changedBoot is
            PassJournal.FinishResult.Conflict)
        assertEquals(base, blob(c))

        val faithful = PassJournal.finish(c, request(c, id, "orig", extra = listOf("pre line")))
        assertTrue("a faithful replay stays a duplicate: $faithful",
            faithful is PassJournal.FinishResult.Duplicate)
        assertEquals("byte-preserving", base, blob(c))
        assertEquals("still exactly one credit", 1, PassJournal.state(c).fixCount)
    }

    @Test
    fun `d6 - old-format digests answer as legacy evidence and never conflict on upgrade`() {
        val c = ctx()
        // A pre-r57 blob: 16-hex unversioned digest, as c660f0c wrote it.
        seed(
            c,
            "boot" to "1", "seq" to "0", "last" to "1000001", "count" to "3", "countEver" to "1",
            "fin" to "1000001:0123456789abcdef", "history" to ""
        )
        val res = PassJournal.finish(c, request(c, 1_000_001L, "upgraded payload"))
        assertTrue("an old-format digest is unknown-payload evidence, never a conflict: $res",
            res is PassJournal.FinishResult.Duplicate)
        assertEquals("no credit is taken from the upgrade", 3, PassJournal.state(c).fixCount)
    }

    @Test
    fun `d6 - legacy empty digests never block the START`() {
        val c = ctx()
        seed(
            c,
            "boot" to "1", "seq" to "0", "last" to "1000001", "count" to "2", "countEver" to "1",
            "fin" to "1000001:", "history" to ""
        )
        val started = PassJournal.startPass(c, 1L)
        assertTrue("an empty legacy digest must not block allocation: $started",
            started is PassJournal.StartResult.Started)
        assertNotEquals(1_000_001L, (started as PassJournal.StartResult.Started).id)
        val res = PassJournal.finish(c, request(c, 1_000_001L, "replayed"))
        assertTrue("and the empty-digest id still answers as a duplicate: $res",
            res is PassJournal.FinishResult.Duplicate)
    }

    /* ================================================================== D7 */

    @Test
    fun `d7 - a duplicate answers from the stored record and never wears incoming claims`() {
        val c = ctx()
        val older = PassJournal.nextId(c)
        val storedReq = request(c, older, "stored", kind = Reporter.Kind.PROTECTION_OFF)
        assertTrue(PassJournal.finish(c, storedReq) is PassJournal.FinishResult.Saved)
        val newer = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, newer, "newer")) is PassJournal.FinishResult.Saved)

        // An older finalized id: the stored completion slot belongs to the newer pass. The
        // replay is byte-faithful to the STORED payload (a different payload would be a
        // conflict, D6) — and still no stored completion answers for the older id.
        val dup = PassJournal.finish(
            c, request(c, older, "stored", kind = Reporter.Kind.PROTECTION_OFF)
        ) as PassJournal.FinishResult.Duplicate
        assertNull("no stored completion answers for the older id", dup.completion)

        val incoming = request(c, older, "replayed").report      // FIXED_VERIFIED + counts
        val out = Remediation.reportFromStored(dup.completion, incoming, saved = true)
        assertTrue("says the original payload is unavailable: ${out.title}",
            out.title.contains("already recorded"))
        assertTrue(out.body.contains("not available"))
        assertNotEquals("the incoming title never masquerades as the record", incoming.title, out.title)
        assertEquals("no incoming counts", "", out.counts)
        assertEquals("no incoming facts", 0, out.facts.size)
        assertEquals("no incoming qualification", "", out.qualification)
        assertEquals(Reporter.Kind.OTHER, out.kind)
        assertTrue(out.saved)

        // With a stored completion present, the STORED text wins and the incoming counts/facts go.
        val dupNewer = PassJournal.finish(c, request(c, newer, "newer")) as PassJournal.FinishResult.Duplicate
        val stored = (PassJournal.readCompletion(c) as PassJournal.Read.Present).value
        val out2 = Remediation.reportFromStored(dupNewer.completion, request(c, newer, "replayed2").report, saved = true)
        assertEquals(stored.title, out2.title)
        assertEquals(stored.body, out2.body)
        assertEquals("", out2.counts)
        assertEquals("", out2.bootLine)
        assertEquals("exactly two credits happened", 2, PassJournal.state(c).fixCount)
    }

    /* ================================================================== D8 */

    @Test
    fun `d8 - a refused START never touches pass delivery state`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, id, "seed")) is PassJournal.FinishResult.Saved)
        Remediation.publish(c, id, "seed", request(c, id).report, unsaved = false)
        val live = PassJournal.delivery(c)
        assertEquals(1, live.attempts)

        JournalFiles.rejectStartCommits()
        val refused = Remediation.run(c, "nostart", force = true)
        assertTrue(refused is Remediation.PassResult.Failed)
        assertNotNull("the identity-less caveat is still published", Notifier.lastAttemptedAlert)
        assertEquals("the diagnostic never replaces the live delivery record",
            live, PassJournal.delivery(c))
        assertEquals(id, PassJournal.delivery(c).id)
    }

    @Test
    fun `d8 - the delivery attempt cap is enforced inside the claim`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, id, "cap")) is PassJournal.FinishResult.Saved)
        var dispatches = 0
        Notifier.onEntry = { dispatches++ }
        repeat(PassJournal.MAX_DELIVERY_ATTEMPTS + 3) {
            Remediation.publish(c, id, "loop", request(c, id).report, unsaved = false)
        }
        Notifier.onEntry = null
        assertEquals("the durable attempt count stops at the cap",
            PassJournal.MAX_DELIVERY_ATTEMPTS, PassJournal.delivery(c).attempts)
        assertEquals("no dispatch may defeat the durable cap",
            PassJournal.MAX_DELIVERY_ATTEMPTS, dispatches)
    }

    /* ================================================================== D9 */

    @Test
    fun `d9 - a stale warmed writer re-derives instead of overwriting the reservation`() {
        val a = ctx()
        val b = android.content.Context(a.prefs)           // second warmed instance, one image
        assertTrue(PassJournal.readCompletion(a) is PassJournal.Read.Absent)   // both warm up
        assertTrue(PassJournal.readCompletion(b) is PassJournal.Read.Absent)   // from the image

        val one = PassJournal.startPass(a, 1_000L) as PassJournal.StartResult.Started
        val two = PassJournal.startPass(b, 2_000L)
        assertTrue("the stale writer still starts: $two", two is PassJournal.StartResult.Started)
        assertNotEquals("never the same id on one image", one.id, (two as PassJournal.StartResult.Started).id)
        assertTrue(two.id > one.id)

        PassJournal.resetProcessForTests()                 // cold reload of the merged image
        assertTrue("the winner's reservation survived",
            PassJournal.finish(a, request(a, one.id, "winner")) is PassJournal.FinishResult.Saved)
        assertTrue("so did the re-derived writer's",
            PassJournal.finish(b, request(b, two.id, "re-derived")) is PassJournal.FinishResult.Saved)
        // r57-A (D9): each instance's confirmed cache is its own — a cold read merges both.
        PassJournal.resetProcessForTests()
        assertEquals(2, PassJournal.state(a).fixCount)
    }

    @Test
    fun `d9 - concurrent cold instances on one image never collide`() {
        val a = ctx()
        val b = android.content.Context(a.prefs)
        PassJournal.resetProcessForTests()
        val go = CountDownLatch(1)
        val done = CountDownLatch(2)
        val results = ArrayList<PassJournal.StartResult>(2)
        fun worker(ctx: android.content.Context, at: Long) {
            Thread {
                go.await()
                synchronized(results) { results += PassJournal.startPass(ctx, at) }
                done.countDown()
            }.start()
        }
        worker(a, 1L)
        worker(b, 2L)
        go.countDown()
        assertTrue(done.await(10, TimeUnit.SECONDS))

        val started = results.filterIsInstance<PassJournal.StartResult.Started>()
        assertEquals("both instances reserve: $results", 2, started.size)
        assertNotEquals("a collision would double-credit one id", started[0].id, started[1].id)

        PassJournal.resetProcessForTests()
        for (s in started) {
            assertTrue("every reservation is durable and completable: ${s.id}",
                PassJournal.finish(a, request(a, s.id, "p${s.id}")) is PassJournal.FinishResult.Saved)
        }
        assertEquals(2, PassJournal.state(a).fixCount)
    }
}
