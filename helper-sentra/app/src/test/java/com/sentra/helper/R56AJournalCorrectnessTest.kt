package com.sentra.helper

import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * r56-A (review 53): journal correctness.
 *
 * Red-first regressions for RC1–RC4, RM5–RM7 and the durable half of RM9. Every storage fault
 * here is REAL and CONSUMED by the code under test: selective key rejections through
 * [android.content.FakePrefs.failWriteForKeys], one-shot/lost read-backs through
 * failReadFromWrite / failNextReadOnce, persistent per-key read faults through failReadsForKey,
 * and cold restarts through [PassJournal.resetProcessForTests].
 *
 * Contract under test:
 *  - RC1 completion is the SOLE writer of pass-bound history/boot lines; no fallback appends;
 *    nothing is republished for duplicate/conflict payloads;
 *  - RC2 only DeliveryClaim.Publish may reach the notifier — Indeterminate/Unreadable claims
 *    authorize nothing;
 *  - RC3 completion requires durable outstanding-reservation membership, finalized identity is
 *    permanent, the digest binds every persisted payload field, boot policy is never mutated
 *    before the START;
 *  - RC4 the dashboard renders ONE confirmed journal snapshot, never the write-through mirrors;
 *  - RM5 unreadable/incomplete history imports fail closed and never destroy their evidence;
 *  - RM6 legacy reservations/acks/credit evidence are imported and validated; the START
 *    reserves ordering durably; cold reloads are exercised everywhere;
 *  - RM7 a genuinely fresh store initialises a known live zero; evidence without a total stays
 *    unavailable;
 *  - RM9 an unsaved pass breaks the stable streak DURABLY (conservative after a cold restart).
 */
class R56AJournalCorrectnessTest {

    private val mono = AtomicLong(1_000L)

    @Before
    fun setUp() {
        Settings.Secure.reset()
        Settings.Secure.masterRow = 1                     // healthy: quiet cheap passes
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

    private fun seed(c: android.content.Context, vararg lines: String) {
        JournalFiles.seedPredecessor(c, (listOf(PassJournal.MAGIC_V2) + lines).joinToString("\n"))
        PassJournal.resetProcessForTests()
    }

    private fun blob(c: android.content.Context): String =
        JournalFiles.image(c) ?: ""

    private fun step(c: android.content.Context, byMs: Long = 2_000L) {
        mono.addAndGet(byMs)
        Remediation.run(c, "t-${mono.get()}", force = true)
    }

    private fun request(
        c: android.content.Context,
        id: Long,
        source: String = "r56",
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

    private fun creditedPass(c: android.content.Context): Long {
        val id = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, id)) is PassJournal.FinishResult.Saved)
        return id
    }

    /* ================================================================== RC1 */

    @Test
    fun `rc1 - a selectively rejected completion leaves no boot line without its pass`() {
        val c = ctx()
        // The finish commit carries KEY_DONE_ID, so it is rejected as a whole; a second,
        // independent boot append would slip past that rejection (the fallback writer).
        // r57-A (D1): the journal's keys live in its OWN store — faults aim there.
        JournalFiles.rejectDoneCommits()

        val result = Remediation.run(c, "boot:r56", force = true, boot = true)

        assertTrue(result is Remediation.PassResult.Completed)
        assertFalse((result as Remediation.PassResult.Completed).report.saved)
        assertTrue("no completion may exist", PassJournal.readCompletion(c) is PassJournal.Read.Absent)
        assertEquals("a boot line must never outlive the commit that owns it: ${EventLog.list(c)}",
            0, EventLog.list(c).size)
    }

    @Test
    fun `rc1 - a lost read-back never appends the boot line twice`() {
        val c = ctx()
        // write #1 = the START; write #2 = the finish. Its read-back is lost ⇒ Indeterminate.
        c.prefs.failReadFromWrite = 2

        val result = Remediation.run(c, "boot:r56", force = true, boot = true)
        val bootLine = (result as Remediation.PassResult.Completed).report.bootLine

        assertTrue("the finish itself did land durably",
            PassJournal.readCompletion(c) is PassJournal.Read.Present)
        assertEquals("exactly one copy of the boot line: ${EventLog.list(c)}",
            1, EventLog.list(c).count { it == bootLine })
    }

    @Test
    fun `rc2 - nothing is published without a durably recorded delivery claim`() {
        val c = ctx()
        val id = creditedPass(c)
        Notifier.resetPublicationForTests()
        // Every commit carrying the blob (the delivery claim among them) is rejected.
        JournalFiles.rejectNextCommit()

        Remediation.publish(c, id, "rc2", request(c, id).report, unsaved = false)

        assertNull("an unconfirmed claim authorizes no notifier call: ${Notifier.lastAttemptedAlert}",
            Notifier.lastAttemptedAlert)

        // The fault is real and consumable: once storage recovers, the publication goes ahead.
        JournalFiles.allowCommits()
        Remediation.publish(c, id, "rc2", request(c, id).report, unsaved = false)
        assertNotNull(Notifier.lastAttemptedAlert)
    }

    @Test
    fun `rc2 - unreadable ordering evidence authorizes nothing`() {
        val c = ctx()
        val id = creditedPass(c)
        Notifier.resetPublicationForTests()
        val deliveryBefore = PassJournal.delivery(c)
        val attemptsBefore = deliveryBefore.attempts
        // A cold read of the ordering state genuinely fails (a warm confirmed cache would
        // legitimately bypass storage — so restart first, then arm the read fault).
        PassJournal.resetProcessForTests()
        FileJournal.faults.failImageRead = true

        Remediation.publish(c, id, "rc2u", request(c, id).report, unsaved = false)

        assertNull("ordering state unreadable ⇒ no dispatch, no state rewrite",
            Notifier.lastAttemptedAlert)
        assertEquals("the delivery record must not be touched either",
            deliveryBefore, PassJournal.delivery(c))

        // Consumable fault: recover the reads and the same publication is authorized.
        FileJournal.faults.failImageRead = false
        PassJournal.resetProcessForTests()
        Remediation.publish(c, id, "rc2u", request(c, id).report, unsaved = false)
        assertNotNull(Notifier.lastAttemptedAlert)
    }

    @Test
    fun `rc2 - a rejected claim never dispatches, however often recovery retries`() {
        val c = ctx()
        creditedPass(c)
        Notifier.resetPublicationForTests()
        // Threshold armed AT the current success count: every commit from here on dies
        // (the old all-commits-fail knob), so the durable claim can NEVER be confirmed,
        // however often recovery retries.
        FileJournal.faults.failCommitsFromSuccess = FileJournal.stats.commits.get()

        var dispatched = 0
        repeat(8) {
            Remediation.recover(c)
            if (Notifier.lastAttemptedAlert != null) dispatched++
            Notifier.resetPublicationForTests()
        }

        assertEquals("no durable claim ⇒ no dispatch at all", 0, dispatched)

        JournalFiles.allowCommits()
        Remediation.recover(c)
        assertNotNull("once the claim can be persisted the alert goes out", Notifier.lastAttemptedAlert)
    }

    /* ================================================================== RC3 */

    @Test
    fun `rc3 - a completion requires durable membership in the outstanding reservations`() {
        val c = ctx()
        PassJournal.nextId(c)                                     // reserves #…0001 (the "real" pass)

        // A pass whose START was never reserved (r57-B: an arbitrary FAR-FUTURE id — the old
        // fixture hardcoded a pre-shard budget estimate; membership, not magnitude, decides).
        val ghostFuture = 6_000_001L
        val ghost = request(c, ghostFuture, "ghost")
        val firstTry = PassJournal.finish(c, ghost)
        assertTrue("never-started ids are not credited while another pass is pending: $firstTry",
            firstTry is PassJournal.FinishResult.NotStarted)
        assertEquals("no credit for a ghost", 0, PassJournal.state(c).fixCount)
        assertTrue("and nothing was recorded", PassJournal.readCompletion(c) is PassJournal.Read.Absent)

        // …and again after the reserved pass completed: id comparison must not resurrect it.
        val real = 1_000_000L + 1
        assertTrue(PassJournal.finish(c, request(c, real, "real")) is PassJournal.FinishResult.Saved)
        val secondTry = PassJournal.finish(c, request(c, ghostFuture, "ghost"))
        assertTrue("an id never reserved stays uncreditable: $secondTry",
            secondTry is PassJournal.FinishResult.NotStarted)
        assertEquals("exactly one credit happened", 1, PassJournal.state(c).fixCount)
    }

    @Test
    fun `rc3 - finalized identity is permanent evidence with no eviction window`() {
        val c = ctx()
        val first = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, first, "oldest")) is PassJournal.FinishResult.Saved)
        val countBefore = PassJournal.state(c).fixCount

        // More finalized ids than any bound the old code kept.
        repeat(4_097) {
            val id = PassJournal.nextId(c)
            assertTrue(PassJournal.finish(c, request(c, id, "p$it")) is PassJournal.FinishResult.Saved)
        }
        val countAfter = PassJournal.state(c).fixCount

        val replay = PassJournal.finish(c, request(c, first, "oldest"))

        assertTrue("the first finalized id is still known after 4,097 newer ones: $replay",
            replay is PassJournal.FinishResult.Duplicate)
        assertEquals("no second credit for the replay", countAfter, PassJournal.state(c).fixCount)
        assertEquals(countBefore!! + 4_097, countAfter)
    }

    @Test
    fun `rc3 - the digest binds every persisted payload field`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, id, "orig")) is PassJournal.FinishResult.Saved)
        val stored = (PassJournal.readCompletion(c) as PassJournal.Read.Present).value

        val changedEligibility = PassJournal.finish(c, request(c, id, "orig", eligible = false))
        assertTrue("an eligibility change is a conflict, not a duplicate: $changedEligibility",
            changedEligibility is PassJournal.FinishResult.Conflict)

        // r57-A (D6): the digest binds the transaction-bound evidence too — a different extra
        // sequence or boot output is a DIFFERENT payload: a conflict, never a duplicate.
        val changedExtra = PassJournal.finish(c, request(c, id, "orig", extra = listOf("misc line")))
        assertTrue("a different bound payload is a conflict: $changedExtra",
            changedExtra is PassJournal.FinishResult.Conflict)
        val changedBoot = PassJournal.finish(c, request(c, id, "orig", bootLine = "boot said other things"))
        assertTrue("a different boot output is a conflict: $changedBoot",
            changedBoot is PassJournal.FinishResult.Conflict)

        val faithful = PassJournal.finish(c, request(c, id, "orig"))
        assertTrue("a byte-faithful replay stays a duplicate: $faithful",
            faithful is PassJournal.FinishResult.Duplicate)
        assertEquals("still exactly one credit", 1, PassJournal.state(c).fixCount)
        assertEquals("the stored record never moved",
            (PassJournal.readCompletion(c) as PassJournal.Read.Present).value, stored)
    }

    @Test
    fun `rc3 - boot policy is never mutated before the pass has a START`() {
        val c = ctx()
        c.dpm.deviceOwner = true
        // The START cannot be reserved ⇒ the whole boot bootstrap must stay passive.
        // r57-A (D1): the START keys live in the journal's OWN store.
        JournalFiles.rejectStartCommits()

        BootReceiver().bootstrap(c, "android.intent.action.BOOT_COMPLETED")

        assertTrue("no policy mutation before a reservable START: ${c.dpm.uninstallBlocksText()}",
            c.dpm.uninstallBlockCount() == 0)

        // The fault is real: with storage recovered the boot pass still hardens (post-START).
        JournalFiles.allowCommits()
        BootReceiver().bootstrap(c, "android.intent.action.BOOT_COMPLETED")
        assertTrue("hardening itself stays intact after the START: ${c.dpm.uninstallBlocksText()}",
            c.dpm.uninstallBlockCount() > 0)
    }

    /* ================================================================== RC4 */

    @Test
    fun `rc4 - the dashboard renders the confirmed journal, never a rejected mirror write`() {
        val c = ctx()
        c.journal.memoryFirst = true                    // platform semantics: memory first, disk lags
        Settings.Secure.masterRow = 0
        val id = PassJournal.nextId(c)

        // The finish commit is rejected as a whole (the blob carries the fault) — its staged
        // journal-store values stay in memory only.
        JournalFiles.rejectNextCommit()
        val result = PassJournal.finish(c, request(c, id, "rejected"))
        JournalFiles.allowCommits()
        assertTrue(result is PassJournal.FinishResult.Rejected)

        // r57-A (D1): the legacy EventLog mirror is written only by a SUCCESSFUL transaction —
        // it can lag behind, but it never runs ahead of the confirmed journal…
        assertEquals("the mirror holds exactly the confirmed count",
            "0", c.prefs.data[EventLog.KEY_FIX_COUNT])
        assertTrue(PassJournal.readCompletion(c) is PassJournal.Read.Absent)

        // …and the dashboard renders ONLY the confirmed journal snapshot.
        val dash = PassJournal.dashboard(c)
        assertEquals("count comes from the journal", PassJournal.state(c).fixCount, dash.fixCount)
        assertNull("no completion exists — none may be rendered", dash.completed)
        assertTrue("no rejected line may be rendered",
            dash.history.none { it.contains("#$id") })
    }

    /* ================================================================== RM5 */

    @Test
    fun `rm5 - an unreadable legacy history refuses migration with its evidence intact`() {
        val c = ctx()
        val legacy = RingLog.encode(listOf("older evidence line"))
        c.prefs.data[EventLog.KEY] = legacy
        c.prefs.data[PassJournal.KEY_START_ID] = 555L
        c.prefs.data[PassJournal.KEY_START_MS] = 1_000L
        c.prefs.failReadsForKey = EventLog.KEY         // persistent read fault on the legacy ring
        PassJournal.resetProcessForTests()

        val report = Remediation.run(c, "legacy-fault", force = true)!!.report!!

        assertFalse("the pass itself is unsaved", report.saved)
        assertEquals("the original history bytes were never deleted", legacy, c.prefs.data[EventLog.KEY])
        // r57-A (D4): the migration is REFUSED — nothing was adopted, cached or committed.
        assertTrue("no replacement state exists", blob(c).isEmpty())
        assertFalse("reconciliation stays open while the evidence is unreadable",
            PassJournal.reconcile(c, mono.get()))
        c.prefs.failReadsForKey = null                  // the fault clears…
        // …and the migration is retried: the ring is adopted intact.
        PassJournal.resetProcessForTests()
        assertTrue(PassJournal.reconcile(c, mono.get()))
        assertTrue("…the original ring is preserved inside the adopted journal",
            EventLog.list(c).contains("older evidence line"))
    }

    @Test
    fun `rm5 - a truncated blob without its history field fails closed`() {
        val c = ctx()
        // No `history=` line at all: the history evidence is INCOMPLETE. (The rest of the
        // record is complete, so the failure is the missing field itself.)
        seed(c, "boot=1", "seq=0", "last=1000002", "schema=1", "legacy=", "legacyKnown=1",
            "count=3", "countEver=1", "dedup=1", "fin=", "noted=0", "alertPosted=0",
            "delivery=0:NONE:0", "lastRunMs=0", "creditId=0", "logMono=0",
            "res=1000002", "pending=1000002:1")

        val res = PassJournal.finish(c, request(c, 1_000_002L, "trunc"))

        assertTrue("credit without readable history evidence is refused: $res",
            res is PassJournal.FinishResult.Indeterminate)
        assertNull("the total is unreadable with the record — never re-read from a mirror",
            PassJournal.state(c).fixCount)
        assertTrue("no usable completion exists",
            PassJournal.readCompletion(c) !is PassJournal.Read.Present)
    }

    @Test
    fun `rm5 - a malformed legacy ring is rejected and preserved`() {
        val c = ctx()
        val garbage = "\u0001\u0001"                   // separator-only: no decodable entry
        c.prefs.data[EventLog.KEY] = garbage
        Settings.Secure.masterRow = 0                  // the pass would earn credit

        // r61-D (H12): incomplete identity/history evidence is explicit Unavailable, never a
        // Completed report carrying the incoming outcome as if absence were proven.
        val result = Remediation.run(c, "ring-junk", force = true)
        assertTrue("incomplete history is structurally unavailable: $result",
            result is Remediation.PassResult.Unavailable)
        assertNull("no incoming/saved report is invented", result.report)
        assertNull("no frozen report is invented", Remediation.lastPassReport)
        assertTrue("the unresolved pass identity is retained", Remediation.statusPassId > 0L)

        assertEquals("the raw blob was preserved, not overwritten", garbage, c.prefs.data[EventLog.KEY])
        assertEquals("no credit was taken", 0, PassJournal.state(c).fixCount)
        val dash = PassJournal.dashboard(c)
        assertFalse("incomplete evidence stays neutral instead of declaring loss", dash.unsaved)
        assertEquals("an unresolved read has no definite unsaved identity", 0L, dash.unsavedPassId)
    }

    /* ================================================================== RM6 */

    @Test
    fun `rm6 - a legacy pending reservation is imported and never reused`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_START_ID] = 1_000_001L
        c.prefs.data[PassJournal.KEY_START_MS] = 999L

        val one = PassJournal.startPass(c, 1L) as PassJournal.StartResult.Started
        assertTrue("a legacy pending id is a floor, not a free slot: ${one.id}", one.id > 1_000_001L)
        PassJournal.resetProcessForTests()             // second JVM, equivalent state
        val two = PassJournal.startPass(c, 2L) as PassJournal.StartResult.Started
        assertTrue("two cold allocations never collide: ${one.id} vs ${two.id}", two.id > one.id)
    }

    @Test
    fun `rm6 - imported credit evidence stays decodable over a cold restart`() {
        val c = ctx()
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "17"
        c.prefs.data[PassJournal.KEY_CREDIT_IDS] = "1000001"

        val id = PassJournal.nextId(c)
        assertTrue("the adopted credited id raises the floor: $id", id > 1_000_001L)
        assertEquals("the adopted total is preserved", 17, PassJournal.state(c).fixCount)

        PassJournal.resetProcessForTests()             // cold reload of the migrated store
        val restarted = PassJournal.startPass(c, 9L)
        assertTrue("empty legacy digests must not deadlock ordering: $restarted",
            restarted is PassJournal.StartResult.Started)
        assertTrue((restarted as PassJournal.StartResult.Started).id > id)
    }

    @Test
    fun `rm6 - the START itself reserves ordering and identity durably`() {
        val c = ctx()
        val one = (PassJournal.startPass(c, 1L) as PassJournal.StartResult.Started).id
        // Cold reload with the marker itself lost: boot/seq/last must still fence the id.
        // (r58-A: required lines are EMPTIED, never dropped — presence is part of the grammar.)
        JournalFiles.write(
            c,
            blob(c).lines().joinToString("\n") {
                when {
                    it.startsWith("pending=") -> "pending="
                    it.startsWith("res=") -> "res="
                    // r60-B (G8/G9): the owner row belongs to the reservation; clearing the
                    // reservation while keeping its lease would be contradictory evidence.
                    it.startsWith("owners=") -> "owners="
                    else -> it
                }
            }
        )
        PassJournal.resetProcessForTests()

        val two = PassJournal.startPass(c, 2L)

        assertTrue(two is PassJournal.StartResult.Started)
        assertTrue("identity survives the loss of the marker: $one vs ${(two as PassJournal.StartResult.Started).id}",
            two.id > one)
    }

    @Test
    fun `rm6 - a legacy acknowledgement is imported and never replayed`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_INTERRUPT_NOTED] = 1_000_001L
        c.prefs.data[PassJournal.KEY_START_ID] = 1_000_001L
        c.prefs.data[PassJournal.KEY_START_MS] = 5L

        Remediation.recover(c)

        assertTrue("the imported ack is honoured — no phantom interruption is recorded: ${EventLog.list(c)}",
            EventLog.list(c).none { it.contains("INTERRUPTED") })
    }

    /* ================================================================== RM7 */

    @Test
    fun `rm7 - a fresh store initialises a known live zero with its first pass`() {
        val c = ctx()
        val report = Remediation.run(c, "quiet-fresh", force = true)!!.report!!
        assertTrue(report.saved)

        val dash = PassJournal.dashboard(c)
        assertEquals("a genuinely fresh store knows ZERO fixes", 0, dash.fixCount)
        assertEquals(EventLog.FieldState.PRESENT, dash.countState)
        assertEquals(0, PassJournal.state(c).fixCount)
        assertEquals("the live zero is durable", "0", c.prefs.data[EventLog.KEY_FIX_COUNT])
        assertNull("a fresh store still owns no legacy head", dash.legacyCount)
    }

    @Test
    fun `rm7 - credit evidence without a total stays unavailable and uncredited`() {
        val c = ctx()
        seed(c, "boot=1", "seq=1", "last=1000002", "schema=1", "legacy=", "legacyKnown=0",
            "count=", "countEver=1", "dedup=1", "fin=", "finL=1000001", "res=1000002",
            "pending=1000002:1", "history=", "noted=0", "alertPosted=0", "delivery=0:NONE:0",
            "lastRunMs=0", "creditId=0", "logMono=0")

        val res = PassJournal.finish(c, request(c, 1_000_002L, "evidence"))

        assertTrue(res is PassJournal.FinishResult.Saved)
        val dash = PassJournal.dashboard(c)
        assertNull("evidence without a total is unavailable, never 0 or 1", dash.fixCount)
        val stored = (PassJournal.readCompletion(c) as PassJournal.Read.Present).value
        assertFalse("and takes no credit", stored.credited)
    }

    /* ================================================================== RM9 (durable part) */

    @Test
    fun `rm9 - an unsaved pass breaks the stable streak across a cold restart`() {
        val c = ctx()
        step(c)                                        // first healthy line anchors the throttle
        val anchored = EventLog.list(c).size

        // The START lands; the finish commit and everything after it are rejected: the pass's
        // reservation stays outstanding and NO in-memory-only flag survives the restart.
        Settings.Secure.masterRow = 0
        FileJournal.faults.failCommitsFromSuccess = FileJournal.stats.commits.get() + 1
        mono.addAndGet(2_000L)
        val rejected = Remediation.run(c, "unsaved", force = true)!!
        assertFalse((rejected as Remediation.PassResult.Completed).report.saved)
        assertTrue("the reservation is still outstanding", PassJournal.readStart(c) is PassJournal.Read.Present)

        PassJournal.resetProcessForTests()             // the in-memory streak flag dies here
        mono.addAndGet(10_000L)                        // inside the 60 s throttle window
        assertTrue("conservative recovery after a cold restart (RM9)",
            PassJournal.shouldLog(c, PassJournal.HealthClass.HEALTHY))

        // The break is consumed by the next recorded line: steady state returns.
        Settings.Secure.masterRow = 1
        FileJournal.faults.failCommitsFromSuccess = Int.MAX_VALUE
        step(c)
        assertTrue(EventLog.list(c).size > anchored)
        // Once a process has recorded, its own anchor holds the steady-state throttle…
        mono.addAndGet(5_000L)
        step(c)
        // …r57-B (D11): a BARE process restart still records its first healthy decision —
        // what happened since the anchor is unprovable. A failed START leaves no marker.
        PassJournal.resetProcessForTests()
        mono.addAndGet(10_000L)
        assertTrue("conservative first record after restart (r57-B D11)",
            PassJournal.shouldLog(c, PassJournal.HealthClass.HEALTHY))
    }

    @Test
    fun `rm9 - the streak break is persisted in journal state where storage permits`() {
        val c = ctx()
        step(c)

        PassJournal.breakStableStreak(c)

        assertTrue("the break is a durable journal fact: ${blob(c)}",
            blob(c).contains("streakBreak=1"))
        PassJournal.resetProcessForTests()
        mono.addAndGet(10_000L)
        assertTrue("it survives a cold restart",
            PassJournal.shouldLog(c, PassJournal.HealthClass.HEALTHY))

        // Consumed by the next recorded line — it does not disable throttling forever. The
        // consuming pass is HEALTHY so the transition-aware throttle re-engages after it.
        Settings.Secure.masterRow = 1
        step(c)
        mono.addAndGet(5_000L)
        step(c)
        // r57-B (D11): after a record landed, the anchor governs within THIS process; a bare
        // restart still records its first decision (see the D11 fixtures in R57BSurfacesTest).
        PassJournal.resetProcessForTests()
        mono.addAndGet(10_000L)
        assertTrue("conservative first record after restart (r57-B D11)",
            PassJournal.shouldLog(c, PassJournal.HealthClass.HEALTHY))
    }

    @Test
    fun `rm9 - an unfinished reservation is conservative evidence after a restart`() {
        val c = ctx()
        step(c)
        mono.addAndGet(2_000L)
        assertTrue(PassJournal.startPass(c, mono.get()) is PassJournal.StartResult.Started)
        PassJournal.resetProcessForTests()             // the pass died: its reservation is dangling

        mono.addAndGet(10_000L)                        // inside the throttle window, unacknowledged
        assertTrue("dangling reservations force the next line",
            PassJournal.shouldLog(c, PassJournal.HealthClass.HEALTHY))
    }
}
