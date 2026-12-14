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
 * r59-A (review 56 F3–F6): identity floors, typed legacy reads, one central no-repair validator
 * and the full delivery transition table.
 *
 *  - F3: acknowledgement evidence is part of the allocation floor (flat import too); an explicit
 *    begin reconciles first and validates the requested id AFTERWARDS; overlapping
 *    reserved/retired/finalized evidence is refused before any commit.
 *  - F4: flat migration reads every historical group as typed evidence (present / absent /
 *    malformed / unreadable) BEFORE building the snapshot: finalized membership first, then
 *    retirement, then the residual reservation; unreadable evidence refuses without an
 *    auxiliary write; missing provenance is explicitly "unknown"; the credit flag is a real
 *    boolean read.
 *  - F5: decoding never repairs: a malformed pending stamp, a pending id that is not a member
 *    of the reservations, duplicate fin ids, a non-canonical digest, a page entry in the wrong
 *    page — each is a cold-refused load, and restoring the bytes recovers.
 *  - F6: the delivery transition table is complete and every invalid/incomplete delivery record
 *    refuses authorization; separator-only history is incomplete and refuses; an arbitrary
 *    positive id cannot be claimed; an identity-less diagnostic stays outside pass delivery.
 */
class R59AValidationRulesTest {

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
        JournalFiles.allowCommits()
    }

    private fun ctx() = android.content.Context().apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun request(c: android.content.Context, id: Long, source: String = "r59v"): PassJournal.Finish {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(c),
            changed = listOf("accessibility master ON"),
            blocked = emptyList(),
            healthyAtStart = false
        )
        val report = Reporter.freeze(outcome, null, id).copy(
            kind = Reporter.Kind.FIXED_VERIFIED, action = Reporter.Action.BUMP_AND_ALERT,
            title = "Pinardin r59v", body = "$source body"
        )
        return PassJournal.Finish(
            id = id,
            completedMs = 1_700_000_000_000L + id,
            source = source,
            report = report,
            line = RingLog.line(mono.get(), source, "FIXED_VERIFIED", null, id),
            healthClass = PassJournal.HealthClass.WARNING,
            creditEligible = true,
            log = true
        )
    }

    private fun cold(c: android.content.Context): android.content.Context {
        PassJournal.resetProcessForTests()
        return c.coldRestart()
    }

    private fun committed(c: android.content.Context, source: String = "seed"): Long {
        val id = PassJournal.nextId(c)
        assertTrue("seed pass saved", PassJournal.finish(c, request(c, id, source)) is PassJournal.FinishResult.Saved)
        return id
    }

    /** Rewrite one `key=...` line of the authoritative image, then re-vouch the generation. */
    private fun edit(c: android.content.Context, key: String, value: String) {
        val image = JournalFiles.image(c) ?: error("no image to edit")
        val edited = Regex("(?m)^$key=.*$").replace(image, "$key=$value")
        assertTrue("fixture edited $key", edited != image || image.contains("$key=$value"))
        JournalFiles.write(c, edited)
    }

    /** Load refusal observed from a COLD process (damaged state is never silently repaired). */
    private fun refusedCold(c: android.content.Context): Boolean {
        val cold = cold(c)
        val started = PassJournal.startPass(cold, 9_000L)
        return started is PassJournal.StartResult.Refused
    }

    /* ================================================================== F3 */

    @Test
    fun `f3 - an acknowledged interruption fences the next allocation from flat import too`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_INTERRUPT_NOTED] = 1_000_005L
        c.prefs.disk.putAll(c.prefs.data)
        PassJournal.resetProcessForTests()

        val id = (PassJournal.startPass(c, 1L) as PassJournal.StartResult.Started).id
        assertTrue("the acknowledgement raised the allocation floor: $id", id > 1_000_005L)
    }

    @Test
    fun `f3 - an explicit begin reconciles first and never contradicts the retired evidence`() {
        val c = ctx()
        val id = PassJournal.nextId(c)                       // START #1000001
        val restarted = cold(c)                              // the START was left behind
        assertTrue("reconcile acknowledges the interruption", PassJournal.reconcile(restarted, 5_000L))

        // The review's counterexample: res=1000001 + retired=1000001 + pending=1000001:900
        // + noted=1000001 — the store's own decoder refuses that state.
        assertFalse("a retired id cannot be reopened by an explicit begin",
            PassJournal.begin(restarted, id, 900L))
        assertEquals("the record still decodes", 0, PassJournal.state(restarted).fixCount)
        val next = PassJournal.nextId(restarted)
        assertTrue("the next id is above every evidence id: $next", next > id)

        // A cold load after the refused begin is still valid (nothing contradictory committed).
        val again = cold(restarted)
        assertTrue("the state is not bricked by the refused begin",
            PassJournal.state(again).fixCount == 0)
    }

    @Test
    fun `f3 - overlapping active, retired and finalized identities are refused before commit`() {
        // reserved ∩ finalized
        val a = ctx()
        val done = committed(a)
        val reserveFin = JournalFiles.image(a)!!
            .lines().joinToString("\n") { if (it.startsWith("res=")) "res=$done" else it }
        JournalFiles.write(a, reserveFin)
        assertTrue("a finalized id cannot also be reserved", refusedCold(a))

        // reserved ∩ retired
        val b = ctx()
        PassJournal.startPass(b, 1_000L)
        val idb = PassJournal.nextId(b)
        edit(b, "retired", idb.toString())
        edit(b, "noted", idb.toString())
        assertTrue("a reserved id cannot also be retired", refusedCold(b))

        // pending id that is not a member of the reservations
        val d = ctx()
        val pendingId = PassJournal.nextId(d)
        d.prefs // no-op
        edit(d, "res", "")
        assertTrue("a pending marker must be reserved", refusedCold(d))
        assertTrue(pendingId > 0L)
    }

    /* ================================================================== F4 */

    private fun flatDone(c: android.content.Context, id: Long, extra: Map<String, Any?> = emptyMap()) {
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "1"
        c.prefs.data[PassJournal.KEY_START_ID] = id
        c.prefs.data[PassJournal.KEY_START_MS] = 900L
        c.prefs.data[PassJournal.KEY_DONE_ID] = id
        c.prefs.data[PassJournal.KEY_DONE_MS] = 1_000L
        c.prefs.data[PassJournal.KEY_DONE_SOURCE] = "legacy"
        c.prefs.data[PassJournal.KEY_DONE_KIND] = Reporter.Kind.FIXED_VERIFIED.name
        c.prefs.data[PassJournal.KEY_DONE_ACTION] = Reporter.Action.BUMP_AND_ALERT.name
        c.prefs.data[PassJournal.KEY_DONE_TITLE] = "legacy title"
        c.prefs.data[PassJournal.KEY_DONE_BODY] = "legacy body"
        c.prefs.data[PassJournal.KEY_DONE_LINE] = "00:00 · legacy"
        c.prefs.data[PassJournal.KEY_DONE_CLASS] = PassJournal.HealthClass.WARNING.name
        c.prefs.data[PassJournal.KEY_DONE_CREDIT] = true
        for ((k, v) in extra) {
            if (v == null) c.prefs.data.remove(k) else c.prefs.data[k] = v
        }
        c.prefs.disk.clear()
        c.prefs.disk.putAll(c.prefs.data)
        PassJournal.resetProcessForTests()
    }

    @Test
    fun `f4 - an overlapping legacy START and DONE is finalized first and never double credited`() {
        val c = ctx()
        flatDone(c, 1_000_001L)

        // The id already HAS a completion: it is finalized membership, not an active reservation.
        val done = PassJournal.readCompletion(c)
        assertTrue("the legacy completion is adopted ($done)", done is PassJournal.Read.Present)
        val state = PassJournal.state(c)
        assertEquals("credit is 1, never double", 1, state.fixCount)
        assertTrue("the finalized id is not pending", PassJournal.readStart(c) is PassJournal.Read.Absent)

        // A replay cannot credit again and the next allocation is above the id.
        val replay = PassJournal.finish(c, request(c, 1_000_001L, "legacy"))
        assertTrue("replay never saves a second credit ($replay)", replay !is PassJournal.FinishResult.Saved)
        assertEquals(1, PassJournal.state(c).fixCount)
        assertTrue(PassJournal.nextId(c) > 1_000_001L)
    }

    @Test
    fun `f4 - an unreadable legacy START stamp refuses adoption without any write`() {
        val c = ctx()
        flatDone(c, 1_000_001L)
        c.prefs.data.remove(PassJournal.KEY_DONE_ID)
        c.prefs.data.remove(PassJournal.KEY_DONE_MS)
        c.prefs.failReadsForKey = PassJournal.KEY_START_MS
        PassJournal.resetProcessForTests()

        assertTrue("an unreadable stamp refuses the START",
            PassJournal.startPass(c, 1L) is PassJournal.StartResult.Refused)
        assertTrue("nothing was committed over the failed import", JournalFiles.snapshot(c).isEmpty())
        assertEquals("the legacy stamp is untouched", 900L, c.prefs.data[PassJournal.KEY_START_MS])

        c.prefs.failReadsForKey = null
        val cold = cold(c)
        assertTrue("the adoption is retried cold",
            PassJournal.startPass(cold, 1L) is PassJournal.StartResult.Started)
    }

    @Test
    fun `f4 - a missing legacy provenance key is the explicit unknown, not an empty string`() {
        val c = ctx()
        flatDone(c, 1_000_001L, mapOf(PassJournal.KEY_DONE_SOURCE to null))
        val done = PassJournal.readCompletion(c)
        assertTrue(done is PassJournal.Read.Present)
        assertEquals("unknown provenance is explicit", PassJournal.SOURCE_UNKNOWN,
            (done as PassJournal.Read.Present).value.source)
        assertTrue("never the empty-string default", done.value.source.isNotEmpty())
    }

    @Test
    fun `f4 - the legacy credit flag is a typed read, not a defaulting boolean`() {
        // Historically an Int 1: credited.
        val a = ctx()
        flatDone(a, 1_000_001L, mapOf(PassJournal.KEY_DONE_CREDIT to 1))
        val doneA = PassJournal.readCompletion(a)
        assertEquals("an Int 1 credit flag is true", true, (doneA as PassJournal.Read.Present).value.credited)

        // Garbled credit evidence is malformed: the completion is not silently uncredited.
        val b = ctx()
        flatDone(b, 1_000_001L, mapOf(PassJournal.KEY_DONE_CREDIT to 7))
        assertTrue("garbled credit is invalid, not a defaulted false",
            PassJournal.readCompletion(b) is PassJournal.Read.Invalid)

        // Present-but-unreadable credit evidence refuses the adoption without a write.
        val d = ctx()
        flatDone(d, 1_000_001L)
        d.prefs.failReadsForKey = PassJournal.KEY_DONE_CREDIT
        PassJournal.resetProcessForTests()
        assertTrue("unreadable credit evidence refuses the START",
            PassJournal.startPass(d, 1L) is PassJournal.StartResult.Refused)
        assertTrue("no auxiliary image was written", JournalFiles.snapshot(d).isEmpty())
    }

    @Test
    fun `f4 - an unreadable completion group is refused, never committed as doneMalformed`() {
        val c = ctx()
        flatDone(c, 1_000_001L)
        c.prefs.failReadsForKey = PassJournal.KEY_DONE_BODY
        PassJournal.resetProcessForTests()

        assertEquals("refused load keeps the store unchanged", emptyMap<String, String>(), JournalFiles.snapshot(c))
        assertTrue("the unreadable group refuses the START",
            PassJournal.startPass(c, 1L) is PassJournal.StartResult.Refused)
        assertTrue("nothing was committed over the failed group", JournalFiles.snapshot(c).isEmpty())
        assertEquals("the legacy evidence is untouched", "legacy body", c.prefs.data[PassJournal.KEY_DONE_BODY])

        // The fault clears: the completion is adopted whole (evidence NOT lost).
        c.prefs.failReadsForKey = null
        val cold = cold(c)
        val done = PassJournal.readCompletion(cold)
        assertTrue("the evidence survives the fault ($done)", done is PassJournal.Read.Present)
        assertEquals("legacy body", (done as PassJournal.Read.Present).value.body)
        assertEquals(1, PassJournal.state(cold).fixCount)
    }

    /* ================================================================== F5 */

    @Test
    fun `f5 - a malformed pending stamp is refused, not repaired to zero`() {
        for (bad in listOf("1000002:", "1000002:abc", "1000002:-5")) {
            val c = ctx()
            PassJournal.nextId(c)
            val id = PassJournal.nextId(c)
            val image = JournalFiles.image(c)!!
            assertTrue("precondition: the pending marker is recorded",
                image.contains("pending=$id:"))
            edit(c, "pending", bad)
            assertTrue("pending=$bad is an unreadable stamp", refusedCold(c))

            // Repairing the bytes recovers: nothing about the refusal rewrote the record.
            JournalFiles.write(c, image)
            assertEquals("the restored record loads again",
                0, PassJournal.state(cold(c)).fixCount)
        }
    }

    @Test
    fun `f5 - fin page entries must be canonical, unique and owned by their page`() {
        fun baseImage(): String {
            val c = ctx()
            val id = committed(c)
            val image = JournalFiles.image(c)!!
            JournalFiles.wipeGenerations(c)
            return image
        }

        fun withManifest(image: String, shard: Int, count: Int, payload: String): String {
            val sha = FileJournal.sha256Hex(payload)
            var replaced = false
            val out = image.lines().map { line ->
                if (line.startsWith("finPages=")) {
                    replaced = true
                    "finPages=$shard:$count:$sha"
                } else line
            }.toMutableList()
            assertTrue("fixture replaced the manifest", replaced)
            return out.joinToString("\n")
        }

        val id = 1_000_001L
        val shard = PassJournal.finShardOf(id)

        // (1) duplicate ids in ONE page: an overwrite would silently shrink the evidence.
        run {
            val c = ctx()
            val payload = "$id:0123456789abcdef\n$id:0123456789abcdef"
            val image = withManifest(baseImage(), shard, 2, payload)
            JournalFiles.writeGeneration(c, 1, image, mapOf(shard to payload))
            assertTrue("a duplicate fin id is refused", refusedCold(c))
        }

        // (2) a page entry the image does not own (wrong shard for the id).
        run {
            val c = ctx()
            val wrong = 0
            assertTrue("precondition: the id belongs to another shard", wrong != shard)
            val payload = "$id:0123456789abcdef"
            val image = withManifest(baseImage(), wrong, 1, payload)
            JournalFiles.writeGeneration(c, 1, image, mapOf(wrong to payload))
            assertTrue("a fin entry in the wrong page is refused", refusedCold(c))
        }

        // (3) a non-canonical digest is refused even though it is a nonempty string.
        run {
            val c = ctx()
            val payload = "$id:not-a-digest"
            val image = withManifest(baseImage(), shard, 1, payload)
            JournalFiles.writeGeneration(c, 1, image, mapOf(shard to payload))
            assertTrue("a non-canonical digest is refused", refusedCold(c))
        }

        // (4) the same hand-authored shape with a canonical digest and the right page loads.
        run {
            val c = ctx()
            val payload = "$id:0123456789abcdef"
            val image = withManifest(baseImage(), shard, 1, payload)
            JournalFiles.writeGeneration(c, 1, image, mapOf(shard to payload))
            assertEquals("the canonical, owned, unique page loads", 1, PassJournal.state(cold(c)).fixCount)
        }
    }

    /* ================================================================== F6 */

    /** A store whose delivery record is ACCEPTED (posted) for one completed pass. */
    private fun acceptedStore(): Pair<android.content.Context, Long> {
        val c = ctx()
        val id = committed(c)
        assertTrue(PassJournal.beginDelivery(c, id) is PassJournal.DeliveryClaim.Publish)
        PassJournal.markPosted(c, id)
        val d = PassJournal.delivery(c)
        assertEquals(PassJournal.DeliveryState.ACCEPTED, d.state)
        assertEquals(id, d.id)
        assertEquals(1, d.attempts)
        assertEquals("posted marker", id, PassJournal.alertPostedId(c))
        return c to id
    }

    @Test
    fun `f6 - the full delivery transition table refuses every invalid tuple`() {
        val id = 1_000_001L
        val tuples = listOf(
            "NONE with attempts" to ("delivery" to "0:NONE:2"),
            "NONE with identity" to ("delivery" to "$id:NONE:0"),
            "ACCEPTED without attempts" to ("delivery" to "$id:ACCEPTED:0"),
            "ACCEPTED without identity" to ("delivery" to "0:ACCEPTED:1"),
            "FAILED without attempts" to ("delivery" to "$id:FAILED:0"),
            "attempts above the cap" to ("delivery" to "$id:ACCEPTED:99"),
            "ACCEPTED not posted" to ("alertPosted" to "0"),
            "posted above the alert state" to ("alertState" to "0"),
            "delivery above the ordering floor" to ("delivery" to "1000002:ACCEPTED:1")
        )
        for ((name, editPair) in tuples) {
            val (c, _) = acceptedStore()
            edit(c, editPair.first, editPair.second)
            assertTrue("$name is refused on load", refusedCold(c))
        }
    }

    @Test
    fun `f6 - a delivery above the alert state is refused for an attempted claim too`() {
        val c = ctx()
        val id = committed(c)
        assertTrue(PassJournal.beginDelivery(c, id) is PassJournal.DeliveryClaim.Publish)
        edit(c, "alertState", "0")
        assertTrue("attempted delivery without its alert intent is refused", refusedCold(c))
    }

    @Test
    fun `f6 - incomplete evidence refuses delivery authorization and incomplete history refuses a pass`() {
        // dedup=0 with delivery=1000001:FAILED:1 used to be authorized.
        val c = ctx()
        val id = committed(c)
        val second = PassJournal.nextId(c)                   // an outstanding pass to finish
        edit(c, "dedup", "0")
        edit(c, "delivery", "$id:FAILED:1")
        edit(c, "alertState", id.toString())
        val cold = cold(c)
        val claim = PassJournal.beginDelivery(cold, id)
        assertTrue("unreadable finalized evidence never authorizes: $claim",
            claim is PassJournal.DeliveryClaim.Unreadable)
        assertTrue("a new pass is refused too",
            PassJournal.finish(cold, request(cold, second)) is PassJournal.FinishResult.Indeterminate)

        // Separator-only history is incomplete evidence: it does not quietly recover.
        val h = ctx()
        committed(h)
        val hsecond = PassJournal.nextId(h)
        edit(h, "history", "\u0003\u0003")
        val hcold = cold(h)
        assertTrue("separator-only history refuses a new pass",
            PassJournal.finish(hcold, request(hcold, hsecond)) is PassJournal.FinishResult.Indeterminate)
    }

    @Test
    fun `f6 - beginDelivery accepts only ids this store issued and keeps diagnostics outside delivery`() {
        val c = ctx()
        val id = committed(c)

        // An arbitrary positive id that was never issued.
        val unknown = PassJournal.beginDelivery(c, 999_999L)
        assertTrue("an unknown positive id is not authorized: $unknown",
            unknown is PassJournal.DeliveryClaim.Unreadable)
        val above = PassJournal.beginDelivery(c, id + 50)
        assertTrue("an id above the floor is not authorized: $above",
            above is PassJournal.DeliveryClaim.Unreadable)
        assertEquals("nothing was recorded for the refused claims",
            PassJournal.DeliveryState.NONE, PassJournal.delivery(c).state)

        // The issued id is authorized; the identity-less diagnostic (0) stays outside delivery.
        assertTrue("the issued id is authorized",
            PassJournal.beginDelivery(c, id) is PassJournal.DeliveryClaim.Publish)
        val beforeDiag = JournalFiles.snapshot(c)
        assertTrue("a diagnostic is still publishable",
            PassJournal.beginDelivery(c, 0L) is PassJournal.DeliveryClaim.Publish)
        assertEquals("the diagnostic wrote no delivery state", beforeDiag, JournalFiles.snapshot(c))
        assertEquals("the pass keeps its own delivery record", id, PassJournal.delivery(c).id)
    }
}
