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
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * r58-A (review 55 E1–E6): the journal's persistence boundary is ONE authoritative
 * transactional FILE store.
 *
 * Every durable claim here is byte-checked against the whole durable directory
 * ([JournalFiles.snapshot]): image, fin pages, witness — before and after each fault.
 *
 *  - E1 a rejected write discards as ONE unit: a later START / break / history / claim can
 *    never resurrect the rejected image, and a rejected first run leaves no fin entry;
 *  - E2 retirement is atomic and irreversible: active reservations separate from historical
 *    interruption evidence, replacement state derived from the RECONCILED snapshot, retired
 *    markers dropped on import/decode, acknowledged ids never reopened (explicit begin too),
 *    warm / cold / direct-replacement / independent-writer, byte-preserving;
 *  - E3 real cross-writer CAS: identity allocation, reservation ownership and the claim cap
 *    are validated INSIDE the session lock and persisted in the same commit — both finish
 *    orders, 6 alternating claimers against the cap of 3 and 20 latch races, without any
 *    test-side serialization and without cache resets;
 *  - E4 upgrade: the previous authoritative blob (`journal_v2` + its fin pages, reservations,
 *    count provenance, credit and delivery, historical Int attempts) migrates whole when the
 *    file store is uninitialized; the flat-key fallback applies only after it;
 *  - E5 adoption refuses on unreadable required identity/credit/completion/delivery evidence,
 *    auxiliary writers commit nothing over a failed import, and the fault is retried cold;
 *  - E6 strict v3 grammar: required-group presence, ranges, enums, escaping, the START /
 *    reservation / retirement relationships, delivery-tuple consistency, action-specific
 *    alert text, the fin-page integrity manifest, and the damaged-initialized (witness
 *    without image) vs fresh-install distinction.
 */
class R58AStorageBoundaryTest {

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
        FileJournal.resetForTests()
    }

    private fun ctx() = android.content.Context().apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun request(
        c: android.content.Context,
        id: Long,
        source: String = "r58",
        kind: Reporter.Kind = Reporter.Kind.FIXED_VERIFIED
    ): PassJournal.Finish {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(c),
            changed = listOf("accessibility master ON"),
            blocked = emptyList(),
            healthyAtStart = false
        )
        val report = Reporter.freeze(outcome, null, id).copy(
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
            creditEligible = true,
            log = true
        )
    }

    private fun dir(c: android.content.Context): File = JournalFiles.dir(c)

    /* ================================================================== E1 */

    @Test
    fun `e1 - a rejected completion never surfaces through later unrelated writes`() {
        val c = ctx()
        val first = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, first, "kept")) is PassJournal.FinishResult.Saved)
        val second = PassJournal.nextId(c)

        // The completion commit is REJECTED — the durable directory must not move by a byte.
        val before = JournalFiles.snapshot(c)
        JournalFiles.rejectDoneCommits()
        val rejected = PassJournal.finish(c, request(c, second, "rejected"))
        JournalFiles.allowCommits()
        assertTrue("a rejected commit is Rejected: $rejected",
            rejected is PassJournal.FinishResult.Rejected)
        assertEquals("the rejected commit left the durable directory byte-for-byte intact",
            before, JournalFiles.snapshot(c))

        // Now every UNRELATED writer runs successfully — none may resurrect the rejection.
        val third = PassJournal.nextId(c)
        assertTrue(third > second)
        PassJournal.breakStableStreak(c)
        val appended = PassJournal.appendHistory(c, "unbound boot line")
        assertTrue(appended.isNotEmpty())
        val claim = PassJournal.beginDelivery(c, third)
        assertTrue("the claim for the new pass is authorized: $claim",
            claim is PassJournal.DeliveryClaim.Publish)

        // Cold reload: the rejected completion, its fin evidence, claim and ack stay absent.
        val cold = c.coldRestart()
        PassJournal.resetProcessForTests()
        val read = PassJournal.readCompletion(cold) as PassJournal.Read.Present
        assertEquals("only the confirmed completion exists", first, read.value.id)
        assertEquals("the rejected pass was never counted", 1, PassJournal.state(cold).fixCount)
        val finIds = JournalFiles.pages(cold).values
            .flatMap { it.split("\n").filter(String::isNotEmpty) }
            .map { it.substringBefore(':').toLong() }
        assertFalse("no fin evidence for the rejected pass: $finIds", second in finIds)
        assertFalse("no history line for the rejected pass",
            PassJournal.dashboard(cold).history.any { it.contains("rejected") })
        assertEquals("the acknowledgement never advanced to the rejected pass",
            third, PassJournal.alertStateId(cold))
        assertEquals("the delivery claim kept only its own pass",
            third, PassJournal.delivery(cold).id)
        // …and a replay of the rejected pass is NOT a duplicate: nothing was ever saved.
        assertTrue("the rejected pass can still be recorded: $rejected replay",
            PassJournal.finish(cold, request(cold, second, "replayed"))
                is PassJournal.FinishResult.Saved)
        assertEquals(2, PassJournal.state(cold).fixCount)
    }

    @Test
    fun `e1 - a rejected first run leaves no fin entry and no authoritative image`() {
        val c = ctx()
        JournalFiles.rejectDoneCommits()
        val id = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, id, "first-rejected"))
            is PassJournal.FinishResult.Rejected)
        JournalFiles.allowCommits()
        PassJournal.resetProcessForTests()

        val finIds = JournalFiles.pages(c).values
            .flatMap { it.split("\n").filter(String::isNotEmpty) }
            .map { it.substringBefore(':').toLong() }
        assertTrue("a rejected first run left no fin entry: $finIds", finIds.isEmpty())
        assertTrue("no completion exists", PassJournal.readCompletion(c) is PassJournal.Read.Absent)
        assertEquals("nothing was credited", 0, PassJournal.state(c).fixCount)
    }

    /* ================================================================== E2 */

    @Test
    fun `e2 - retirement is atomic, irreversible and survives every path`() {
        val c = ctx()
        val dead = (PassJournal.startPass(c, 1_000L) as PassJournal.StartResult.Started).id
        PassJournal.resetProcessForTests()
        assertTrue(PassJournal.reconcile(c, 5_000L))

        val retired = imageLine(c, "retired=")
        assertTrue("the acknowledgement moved the id to the retired set: $retired",
            retired!!.contains(dead.toString()))

        // warm refusal, byte-preserving
        val before = JournalFiles.snapshot(c)
        assertTrue("warm: a retired id never completes",
            PassJournal.finish(c, request(c, dead, "late")) is PassJournal.FinishResult.NotStarted)
        assertEquals("the refusal wrote nothing", before, JournalFiles.snapshot(c))

        // cold refusal
        val cold = c.coldRestart()
        PassJournal.resetProcessForTests()
        assertTrue("cold: still retired",
            PassJournal.finish(cold, request(cold, dead, "late")) is PassJournal.FinishResult.NotStarted)
        assertTrue("explicit begin can never reopen an acknowledged id",
            !PassJournal.begin(cold, dead, 9_000L))

        // direct replacement WITHOUT an intervening reconcile: the replacement derives its
        // reservation set from the RECONCILED snapshot, not the pre-notice state.
        val replacement = (PassJournal.startPass(cold, 9_000L) as PassJournal.StartResult.Started).id
        assertTrue(replacement > dead)
        val image = JournalFiles.image(cold)!!
        assertFalse("the replacement never resurrects the dead reservation",
            imageLine(cold, "res=")!!.contains(", $dead") || image.contains("res=$dead,"))
        assertTrue("and the retired evidence is kept byte-for-byte",
            imageLine(cold, "retired=") == retired)
        assertTrue("the replacement finishes normally",
            PassJournal.finish(cold, request(cold, replacement, "new")) is PassJournal.FinishResult.Saved)

        // an INDEPENDENT writer instance observes the same irreversible retirement
        val b = android.content.Context(c.prefs)
        assertTrue("independent writer: still retired",
            PassJournal.finish(b, request(b, dead, "late")) is PassJournal.FinishResult.NotStarted)
        assertTrue("independent writer: begin still refuses",
            !PassJournal.begin(b, dead, 9_000L))
        assertEquals("the dead id never credits", 1, PassJournal.state(b).fixCount)
    }

    @Test
    fun `e2 - retirement is dropped on import and decode`() {
        val c = ctx()
        // The pinned predecessor left an acknowledged marker: START 4242 acknowledged at 4242.
        JournalFiles.seedPredecessor(
            c,
            listOf(
                PassJournal.MAGIC_V2, "boot=1", "seq=0", "last=4242", "schema=1", "legacy=",
                "legacyKnown=1", "count=3", "countEver=1", "dedup=1", "fin=", "history=",
                "noted=4242", "pending=4242:900", "alertPosted=0", "delivery=0:NONE:0",
                "lastRunMs=0", "creditId=0", "logMono=0"
            ).joinToString("\n")
        )
        PassJournal.resetProcessForTests()
        val started = PassJournal.startPass(c, 1L)
        assertTrue("migration proceeded: $started", started is PassJournal.StartResult.Started)
        assertTrue("the acknowledged id joined the RETIRED set on import",
            imageLine(c, "retired=")!!.contains("4242"))
        assertFalse("and it is NOT an active reservation",
            imageLine(c, "res=")!!.contains("4242"))
        assertTrue("finish of the retired legacy id is refused",
            PassJournal.finish(c, request(c, 4242, "late"))
                is PassJournal.FinishResult.NotStarted)
        assertTrue("begin of the retired legacy id is refused", !PassJournal.begin(c, 4242, 2L))
        assertEquals("the acknowledged id raised the floor", true,
            (started as PassJournal.StartResult.Started).id > 4242L)
    }

    private fun imageLine(c: android.content.Context, prefix: String): String? =
        JournalFiles.image(c)?.lines()?.firstOrNull { it.startsWith(prefix) }

    /* ================================================================== E3 */

    @Test
    fun `e3 - both finish orders serialize on the authoritative image without resets`() {
        val a = ctx()
        val id = (PassJournal.startPass(a, 1_000L) as PassJournal.StartResult.Started).id
        val b = android.content.Context(a.prefs)              // second instance, same image

        // Order 1: a finishes first, b's byte-faithful replay of the SAME reservation answers
        // from the stored record (a different payload would be a conflict, D6).
        assertTrue(PassJournal.finish(a, request(a, id, "winner")) is PassJournal.FinishResult.Saved)
        val second = PassJournal.finish(b, request(b, id, "winner"))
        assertTrue("the loser of the finished race answers as a duplicate: $second",
            second is PassJournal.FinishResult.Duplicate)
        assertEquals("exactly one credit", 1, PassJournal.state(b).fixCount)

        // Order 2 (fresh image): b starts first; r60-B (G9) a FOREIGN instance may not
        // finalize the live owner's reservation, so its attempt is refused, the owner
        // finishes, and only then does b's replay answer as a duplicate.
        val c2 = ctx()
        val id2 = (PassJournal.startPass(c2, 1_000L) as PassJournal.StartResult.Started).id
        val b2 = android.content.Context(c2.prefs)
        val foreign = PassJournal.finish(b2, request(b2, id2, "winner2"))
        assertTrue("a live owner's pass is fenced from a foreign writer: $foreign",
            foreign is PassJournal.FinishResult.NotStarted)
        assertTrue(PassJournal.finish(c2, request(c2, id2, "winner2")) is PassJournal.FinishResult.Saved)
        assertTrue(PassJournal.finish(b2, request(b2, id2, "winner2")) is PassJournal.FinishResult.Duplicate)
        assertEquals(1, PassJournal.state(c2).fixCount)
    }

    @Test
    fun `e3 - twenty latch races on one image never allocate the same id`() {
        val a = ctx()
        val racers = Array(20) { android.content.Context(a.prefs) }
        val go = CountDownLatch(1)
        val done = CountDownLatch(20)
        val results = java.util.Collections.synchronizedList(ArrayList<PassJournal.StartResult>(20))
        repeat(20) { i ->
            Thread {
                go.await()
                results += PassJournal.startPass(racers[i], 1_000L + i)
                done.countDown()
            }.start()
        }
        go.countDown()
        assertTrue(done.await(30, TimeUnit.SECONDS))

        val started = results.filterIsInstance<PassJournal.StartResult.Started>()
        assertEquals("every racer reserved: $results", 20, started.size)
        assertEquals("all ids distinct",
            20, started.map { it.id }.toSet().size)

        val cold = a.coldRestart()
        PassJournal.resetProcessForTests()
        for (s in started) {
            assertTrue("every reservation is durable and completable: ${s.id}",
                PassJournal.finish(cold, request(cold, s.id, "p${s.id}")) is PassJournal.FinishResult.Saved)
        }
        assertEquals(20, PassJournal.state(cold).fixCount)
    }

    @Test
    fun `e3 - six contending claimants authorize exactly the durable cap of three`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, id, "cap")) is PassJournal.FinishResult.Saved)

        val contenders = Array(6) { android.content.Context(c.prefs) }
        val go = CountDownLatch(1)
        val done = CountDownLatch(6)
        val claims = java.util.Collections.synchronizedList(ArrayList<PassJournal.DeliveryClaim>(6))
        repeat(6) { i ->
            Thread {
                go.await()
                claims += PassJournal.beginDelivery(contenders[i], id)
                done.countDown()
            }.start()
        }
        go.countDown()
        assertTrue(done.await(30, TimeUnit.SECONDS))

        val authorized = claims.count { it is PassJournal.DeliveryClaim.Publish }
        assertEquals("exactly the cap authorizes against 6 contenders: $claims",
            PassJournal.MAX_DELIVERY_ATTEMPTS, authorized)
        assertEquals("the durable attempt count stops at the cap",
            PassJournal.MAX_DELIVERY_ATTEMPTS, PassJournal.delivery(c).attempts)
        val cold = c.coldRestart()
        PassJournal.resetProcessForTests()
        assertEquals("the cap survives the cold reload",
            PassJournal.MAX_DELIVERY_ATTEMPTS, PassJournal.delivery(cold).attempts)
    }

    @Test
    fun `e3 - two alternating claimers share one durable attempt counter`() {
        val a = ctx()
        val id = PassJournal.nextId(a)
        assertTrue(PassJournal.finish(a, request(a, id, "cap2")) is PassJournal.FinishResult.Saved)
        val b = android.content.Context(a.prefs)             // independent writer, no cache reset

        // The cap is JOURNAL ownership, not process state: two instances alternate and only the
        // durable counter decides. Both instances authorize the second and third attempt.
        assertTrue(PassJournal.beginDelivery(a, id) is PassJournal.DeliveryClaim.Publish)
        assertTrue(PassJournal.beginDelivery(b, id) is PassJournal.DeliveryClaim.Publish)
        assertEquals(2, PassJournal.delivery(a).attempts)
        assertTrue(PassJournal.beginDelivery(a, id) is PassJournal.DeliveryClaim.Publish)
        assertEquals(3, PassJournal.delivery(b).attempts)
        // Saturated: either instance now skips, and skipping writes nothing.
        val before = JournalFiles.snapshot(a)
        assertTrue(PassJournal.beginDelivery(a, id) is PassJournal.DeliveryClaim.Skip)
        assertTrue(PassJournal.beginDelivery(b, id) is PassJournal.DeliveryClaim.Skip)
        assertEquals(before, JournalFiles.snapshot(a))

        val cold = a.coldRestart()
        PassJournal.resetProcessForTests()
        assertEquals(PassJournal.MAX_DELIVERY_ATTEMPTS, PassJournal.delivery(cold).attempts)
        assertTrue(PassJournal.beginDelivery(cold, id) is PassJournal.DeliveryClaim.Skip)
    }

    /* ================================================================== E4 */

    @Test
    fun `e4 - the pinned predecessor record migrates whole, fin map included`() {
        val c = ctx()
        // The predecessor's own authority: journal_v2 (with an inline fin entry, an adopted
        // finL id, reservations, provenance and delivery), plus one fin shard with another id.
        JournalFiles.seedPredecessor(
            c,
            listOf(
                PassJournal.MAGIC_V2, "boot=1", "seq=0", "last=1000002", "schema=1", "legacy=17",
                "legacyKnown=1", "count=17", "countEver=1", "dedup=1",
                "fin=1000001:0123456789abcdef", "finL=1000000", "res=1000002", "pending=1000002:42",
                "history=", "noted=0", "alertPosted=1000000", "delivery=1000000:FAILED:1",
                "lastRunMs=1700", "creditId=1000001", "logMono=0"
            ).joinToString("\n"),
            shardKeys = mapOf(7 to "1000003:fedcba9876543210")
        )
        PassJournal.resetProcessForTests()

        // The predecessor's authority was never compatible with the prefs-era CAS: its own
        // state must now read through the new boundary.
        assertEquals("the migrated fin evidence answers as a duplicate",
            PassJournal.FinishResult.Duplicate::class, PassJournal.finish(c, request(c, 1000001)).let { it::class })
        assertTrue("the sharded fin evidence also answers as a duplicate",
            PassJournal.finish(c, request(c, 1000003)) is PassJournal.FinishResult.Duplicate)
        assertTrue("adopted finL evidence too",
            PassJournal.finish(c, request(c, 1000000)) is PassJournal.FinishResult.Duplicate)
        assertTrue("the outstanding reservation is completable",
            PassJournal.finish(c, request(c, 1000002)) is PassJournal.FinishResult.Saved)
        assertEquals("credit continues the migrated provenance", 18, PassJournal.state(c).fixCount)
        assertEquals("r61-B: posted proof wins over the contradictory failure tuple",
            PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(c).state)
        assertEquals(1, PassJournal.delivery(c).attempts)
        assertEquals("the posted watermark is preserved", 1_000_000L, PassJournal.alertPostedId(c))

        // The first commit atomically initialized the file store; the predecessor's bytes stay
        // untouched, and a cold reload keeps every adopted fact.
        assertNotNull("the witness proves an initialized store", JournalFiles.witness(c))
        assertTrue("the shard evidence became a real fin page",
            JournalFiles.pages(c).values.any { it.contains("1000003:fedcba9876543210") })
        val cold = c.coldRestart()
        PassJournal.resetProcessForTests()
        assertTrue(PassJournal.finish(cold, request(cold, 1000003)) is PassJournal.FinishResult.Duplicate)
        assertEquals(18, PassJournal.state(cold).fixCount)
    }

    @Test
    fun `e4 - the flat-key fallback applies only when no predecessor blob exists`() {
        val c = ctx()
        // Older store: flat keys only — credit evidence as a singular id and a LIST, attempts
        // written historically as an Int.
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "4"
        c.prefs.data[EventLog.KEY_CREDIT_ID] = 1_000_001L
        c.prefs.data[PassJournal.KEY_CREDIT_IDS] = "1000001,1000002"
        c.prefs.data[PassJournal.KEY_DELIVERY_ATTEMPTS] = 2            // historically an Int
        c.prefs.data[PassJournal.KEY_DELIVERY_STATE] = "FAILED"
        c.prefs.disk.putAll(c.prefs.data)
        PassJournal.resetProcessForTests()

        val id = (PassJournal.startPass(c, 1L) as PassJournal.StartResult.Started).id
        assertTrue("every adopted id raises the floor: $id", id > 1_000_002L)
        assertTrue(PassJournal.finish(c, request(c, 1_000_001L)) is PassJournal.FinishResult.Duplicate)
        assertTrue(PassJournal.finish(c, request(c, 1_000_002L)) is PassJournal.FinishResult.Duplicate)
        assertEquals("the singular credit id answers as a duplicate", 4, PassJournal.state(c).fixCount)
        val diag = PassJournal.deliveryDiagnostic(c)
        assertEquals("r61-B: identity-less history is a diagnostic, not delivery state",
            PassJournal.DeliveryState.NONE, PassJournal.delivery(c).state)
        assertEquals("the historical Int attempts were read as 2", 2, diag?.attempts)
        assertEquals(PassJournal.DeliveryState.FAILED, diag?.state)
    }

    /* ================================================================== E5 */

    @Test
    fun `e5 - unreadable required evidence refuses adoption and auxiliary writers`() {
        val c = ctx()
        c.prefs.data[EventLog.KEY_CREDIT_ID] = 1_000_001L
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "9"
        c.prefs.failReadsForKey = EventLog.KEY_CREDIT_ID       // required credit evidence unreadable
        PassJournal.resetProcessForTests()

        val before = JournalFiles.snapshot(c)
        assertTrue("the START refuses while the evidence is unreadable",
            PassJournal.startPass(c, 1L) is PassJournal.StartResult.Refused)
        assertFalse("no durable break was written either",
            imageExists(c) && imageLine(c, "streakBreak=") != null)
        assertTrue("an auxiliary history append commits nothing",
            PassJournal.appendHistory(c, "aux line").isEmpty())
        assertTrue("the delivery claim refuses too",
            PassJournal.beginDelivery(c, 7L) is PassJournal.DeliveryClaim.Unreadable)
        assertEquals("nothing was written over the failed import",
            before, JournalFiles.snapshot(c))

        // The fault clears: the SAME adoption succeeds cold, and every id folds in.
        c.prefs.failReadsForKey = null
        PassJournal.resetProcessForTests()
        val id = (PassJournal.startPass(c, 1L) as PassJournal.StartResult.Started).id
        assertTrue("the credit evidence raised the floor: $id", id > 1_000_001L)
        assertTrue(PassJournal.finish(c, request(c, 1_000_001L)) is PassJournal.FinishResult.Duplicate)
        assertEquals("no credit was invented", 9, PassJournal.state(c).fixCount)
    }

    @Test
    fun `e5 - a whole legacy group validates together before anything commits`() {
        val c = ctx()
        // Delivery group: a present state whose attempts are UNREADABLE — the group refuses.
        c.prefs.data[PassJournal.KEY_DELIVERY_STATE] = "FAILED"
        c.prefs.failReadsForKey = PassJournal.KEY_DELIVERY_ATTEMPTS
        PassJournal.resetProcessForTests()

        assertTrue("the adoption is refused, not defaulted",
            PassJournal.startPass(c, 1L) is PassJournal.StartResult.Refused)
        assertTrue("retry after the fault clears (cold included)",
            run {
                c.prefs.failReadsForKey = null
                PassJournal.resetProcessForTests()
                val diag = PassJournal.deliveryDiagnostic(android.content.Context(c.prefs))
                diag?.state == PassJournal.DeliveryState.FAILED &&
                    PassJournal.delivery(android.content.Context(c.prefs)).state ==
                    PassJournal.DeliveryState.NONE
            })
    }

    private fun imageExists(c: android.content.Context): Boolean = JournalFiles.image(c) != null

    /* ================================================================== E6 */

    @Test
    fun `e6 - deleting any required line from the live record is refused without rewrite`() {
        val required = listOf(
            "boot=", "seq=", "last=", "schema=", "legacy=", "legacyKnown=", "count=",
            "countEver=", "dedup=", "finPages=", "res=", "retired=", "pending=", "history=",
            "noted=", "alertPosted=", "delivery=", "health=", "lastRunMs=", "creditId=", "logMono="
        )
        for (prefix in required) {
            val c = ctx()
            val done = PassJournal.nextId(c)
            assertTrue(PassJournal.finish(c, request(c, done, "kept")) is PassJournal.FinishResult.Saved)
            assertTrue(PassJournal.begin(c, done + 1, 5_000L))
            val base = JournalFiles.image(c)!!
            val edited = base.lines().filterNot { it.startsWith(prefix) }.joinToString("\n")
            JournalFiles.write(c, edited)
            PassJournal.resetProcessForTests()

            val res = PassJournal.finish(c, request(c, done + 1, "matrix"))
            assertTrue("$prefix: a deleted required line is a strict rejection: $res",
                res is PassJournal.FinishResult.Indeterminate)
            assertEquals("$prefix: no rewrite, no repair", edited, JournalFiles.image(c))
            assertEquals("$prefix: the total never moves (never reset to 1)",
                "1", c.prefs.data[EventLog.KEY_FIX_COUNT])
            val replay = PassJournal.finish(c, request(c, done, "matrix-replay"))
            assertTrue("$prefix: missing evidence never re-credits: $replay",
                replay is PassJournal.FinishResult.Indeterminate)
            assertEquals("1", c.prefs.data[EventLog.KEY_FIX_COUNT])
        }
    }

    @Test
    fun `e6 - ranges, enums, escaping and START-vs-reservation relationships are strict`() {
        fun case(name: String, edit: (String) -> String, check: (android.content.Context) -> Unit) {
            val c = ctx()
            val done = PassJournal.nextId(c)
            assertTrue(PassJournal.finish(c, request(c, done, "kept")) is PassJournal.FinishResult.Saved)
            assertTrue(PassJournal.begin(c, done + 1, 5_000L))
            val base = JournalFiles.image(c)!!
            val edited = edit(base)
            JournalFiles.write(c, edited)
            PassJournal.resetProcessForTests()
            val res = PassJournal.finish(c, request(c, done + 1, "strict"))
            assertTrue("$name: refused, not salvaged: $res",
                res is PassJournal.FinishResult.Indeterminate)
            assertEquals("$name: no rewrite", edited, JournalFiles.image(c))
            check(c)
        }

        case("negative boot", { it.replaceFirst("boot=1\n", "boot=-1\n") }) {
            assertEquals("no credit", "1", it.prefs.data[EventLog.KEY_FIX_COUNT])
        }
        case("schema drift", { it.replaceFirst("schema=1\n", "schema=2\n") }) {
            assertEquals("no credit", "1", it.prefs.data[EventLog.KEY_FIX_COUNT])
        }
        case("duplicate key", { it + "\nlast=99" }) {
            assertEquals("no credit", "1", it.prefs.data[EventLog.KEY_FIX_COUNT])
        }
        case("unknown key", { it + "\nmystery=1" }) {
            assertEquals("no credit", "1", it.prefs.data[EventLog.KEY_FIX_COUNT])
        }
        case("history escape garbage", { it.replace(Regex("history=[^\\n]*"), "history=%ZZ") }) {
            assertEquals("no credit", "1", it.prefs.data[EventLog.KEY_FIX_COUNT])
        }
        case("delivery tuple NONE with attempts",
            { it.replaceFirst(Regex("delivery=[^\\n]*"), "delivery=0:NONE:2") }) {
            assertEquals("no credit", "1", it.prefs.data[EventLog.KEY_FIX_COUNT])
        }
        case(
            "reservation marked retired too",
            { it.replaceFirst("retired=", "retired=${it.lines().first { l -> l.startsWith("res=") }.removePrefix("res=")},") }
        ) {
            assertEquals("no credit", "1", it.prefs.data[EventLog.KEY_FIX_COUNT])
        }
        case("pending not a member of res", { it.replaceFirst(Regex("res=[^\\n]*"), "res=") }) {
            assertEquals("no credit", "1", it.prefs.data[EventLog.KEY_FIX_COUNT])
        }
    }

    @Test
    fun `e6 - the fin-page manifest refuses a torn, foreign or damaged evidence set`() {
        // Base image with evidence.
        val c = ctx()
        val done = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, done, "kept")) is PassJournal.FinishResult.Saved)
        val manifestBefore = imageLine(c, "finPages=")!!
        assertTrue(manifestBefore.contains(":1:"))

        assertTrue(PassJournal.begin(c, done + 1, 5_000L))

        // A deleted page file mismatches the manifest.
        val page = File(JournalFiles.live(c), "fin_${PassJournal.finShardOf(done)}")
        val pageBytes = page.readText()
        page.delete()
        PassJournal.resetProcessForTests()
        assertTrue("a missing vouched page refuses the load",
            PassJournal.finish(c, request(c, done + 1, "torn")) is PassJournal.FinishResult.Indeterminate)
        page.writeText(pageBytes)

        // Damaged page content mismatches the manifest hash (r58-B: digests are v3 now).
        val damaged = pageBytes.replace("v3:", "v9:")
        assertTrue("the fixture really changed the page", damaged != pageBytes)
        page.writeText(damaged)
        PassJournal.resetProcessForTests()
        assertTrue("a hash-mismatched page refuses the load",
            PassJournal.finish(c, request(c, done + 1, "torn")) is PassJournal.FinishResult.Indeterminate)
        page.writeText(pageBytes)

        // A FOREIGN page file the image does not vouch for is fatal too.
        File(JournalFiles.live(c), "fin_${PassJournal.finShardOf(done) + 1}").writeText("999999:v2:xx")
        PassJournal.resetProcessForTests()
        assertTrue("a foreign page refuses the load",
            PassJournal.finish(c, request(c, done + 1, "torn")) is PassJournal.FinishResult.Indeterminate)
        File(JournalFiles.live(c), "fin_${PassJournal.finShardOf(done) + 1}").delete()
        PassJournal.resetProcessForTests()
        val coherent = PassJournal.finish(c, request(c, done + 1, "ok"))
        assertTrue("a coherent evidence set loads again: $coherent",
            coherent is PassJournal.FinishResult.Saved)
    }

    @Test
    fun `e6 - a deleted image with the witness present is damaged, never a fresh install`() {
        val c = ctx()
        val done = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, done, "kept")) is PassJournal.FinishResult.Saved)
        assertNotNull("the witness proves initialization", JournalFiles.witness(c))

        // The whole IMAGE file is deleted while the witness (and any mirrors) survive.
        File(JournalFiles.live(c), FileJournal.IMAGE_NAME).delete()
        PassJournal.resetProcessForTests()

        assertTrue("damaged-initialized refuses the START",
            PassJournal.startPass(c, 9_000L) is PassJournal.StartResult.Refused)
        assertTrue("damaged-initialized refuses completion too",
            PassJournal.finish(c, request(c, done, "again")) is PassJournal.FinishResult.Indeterminate)
        assertFalse("the finalized id was NOT re-allocated above the damage",
            imageExists(c) && PassJournal.readCompletion(c) is PassJournal.Read.Present)
        assertNull("no credit was invented", PassJournal.state(c).fixCount)

        // Contrast: WITHOUT the witness the store is genuinely uninitialized → migration runs.
        val fresh = ctx()
        c.prefs // (unused; fresh install on an empty store initializes live zero)
        assertTrue(PassJournal.nextId(fresh) > 0L)
    }
}
