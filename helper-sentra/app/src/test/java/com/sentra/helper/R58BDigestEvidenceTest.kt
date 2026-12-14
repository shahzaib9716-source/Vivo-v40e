package com.sentra.helper

import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * r58-B (review 55 E7): the payload digest was AMBIGUOUS.
 *
 * The v2 encoding joined every field with one separator and no boundaries, so
 *   - `extra = ["one, two"]` and `extra = ["one", "two"]` hashed identically,
 *   - `bootLine = null` and `bootLine = ""` hashed identically,
 *   - the `log` flag (and `force`, which decides whether a line is recorded at all) was not in
 *     the payload at all,
 *   - and the existing "changed boot" fixture also changed `extra`, so it never proved the boot
 *     line was bound on its own.
 *
 * The fix is a CANONICAL, length-prefixed, typed encoding under a NEW version (`v3`). Every
 * regression below moves exactly ONE input. Compatibility is deliberate: a `v2` digest stored by
 * the r57 build is still compared with the v2 encoding of the incoming payload, so an upgraded
 * record keeps detecting conflicts instead of silently degrading to "unknown payload"; only an
 * unversioned (pre-r57 FNV) digest stays unknown-payload legacy evidence.
 */
class R58BDigestEvidenceTest {

    private val mono = AtomicLong(2_000L)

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
        extra: List<String> = emptyList(),
        bootLine: String? = null,
        log: Boolean = true,
        force: Boolean = false
    ): PassJournal.Finish {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(c),
            changed = listOf("accessibility master ON"),
            blocked = emptyList(),
            healthyAtStart = false
        )
        val report = Reporter.freeze(outcome, null, id).copy(
            kind = Reporter.Kind.FIXED_VERIFIED, action = Reporter.Action.BUMP_AND_ALERT,
            title = "Pinardin FIXED_VERIFIED", body = "body"
        )
        return PassJournal.Finish(
            id = id,
            completedMs = 1_700_000_000_000L + id,
            source = "r58b",
            report = report,
            line = RingLog.line(mono.get(), "r58b", "FIXED_VERIFIED", null, id),
            healthClass = PassJournal.HealthClass.WARNING,
            creditEligible = true,
            log = log,
            force = force,
            extra = extra,
            bootLine = bootLine
        )
    }

    private fun saved(c: android.content.Context, req: PassJournal.Finish) {
        val r = PassJournal.finish(c, req)
        assertTrue("the first record must be Saved: $r", r is PassJournal.FinishResult.Saved)
    }

    private fun digestOf(c: android.content.Context, id: Long): String =
        JournalFiles.pages(c).values
            .flatMap { it.split("\n").filter(String::isNotEmpty) }
            .first { it.startsWith("$id:") }
            .substringAfter(':')

    @Test
    fun `e7 - the stored digest is explicitly versioned`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        saved(c, request(c, id))
        assertTrue("a v3 digest carries its version prefix: ${digestOf(c, id)}",
            digestOf(c, id).startsWith("v3:"))
    }

    @Test
    fun `e7 - a comma inside one extra is not two extras`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        saved(c, request(c, id, extra = listOf("one, two")))

        val split = PassJournal.finish(c, request(c, id, extra = listOf("one", "two")))
        assertTrue("two extras differ from one comma-joined extra: $split",
            split is PassJournal.FinishResult.Conflict)
        val replay = PassJournal.finish(c, request(c, id, extra = listOf("one, two")))
        assertTrue("the faithful replay stays a duplicate: $replay",
            replay is PassJournal.FinishResult.Duplicate)
    }

    @Test
    fun `e7 - a null boot line differs from an empty boot line`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        saved(c, request(c, id, bootLine = null))

        val empty = PassJournal.finish(c, request(c, id, bootLine = ""))
        assertTrue("an empty boot line differs from no boot line: $empty",
            empty is PassJournal.FinishResult.Conflict)
        val text = PassJournal.finish(c, request(c, id, bootLine = "booted"))
        assertTrue("a boot line differs from none: $text", text is PassJournal.FinishResult.Conflict)
    }

    @Test
    fun `e7 - the boot line is bound on its own`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        saved(c, request(c, id, bootLine = "boot A"))
        // Every other input is identical here — only the boot surface's output moved.
        val changed = PassJournal.finish(c, request(c, id, bootLine = "boot B"))
        assertTrue("a changed boot line alone is a conflict: $changed",
            changed is PassJournal.FinishResult.Conflict)
    }

    @Test
    fun `e7 - the log outcome flag is bound`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        saved(c, request(c, id, log = true))
        val changed = PassJournal.finish(c, request(c, id, log = false))
        assertTrue("the log decision changes the transaction: $changed",
            changed is PassJournal.FinishResult.Conflict)
    }

    @Test
    fun `e7 - the force flag is bound`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        saved(c, request(c, id, force = false))
        val changed = PassJournal.finish(c, request(c, id, force = true))
        assertTrue("the throttle bypass changes the transaction: $changed",
            changed is PassJournal.FinishResult.Conflict)
    }

    @Test
    fun `e7 - a changed extra order is a different payload`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        saved(c, request(c, id, extra = listOf("a", "b")))
        assertTrue(PassJournal.finish(c, request(c, id, extra = listOf("b", "a")))
            is PassJournal.FinishResult.Conflict)
    }

    @Test
    fun `e7 - an empty extra list differs from no extra list`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        saved(c, request(c, id, extra = emptyList()))
        assertTrue(PassJournal.finish(c, request(c, id, extra = listOf("")))
            is PassJournal.FinishResult.Conflict)
    }

    @Test
    fun `e7 - a versioned record never moves a byte`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        saved(c, request(c, id))
        val before = JournalFiles.snapshot(c)
        assertTrue(PassJournal.finish(c, request(c, id)) is PassJournal.FinishResult.Duplicate)
        assertEquals("the duplicate left the durable directory intact", before, JournalFiles.snapshot(c))
    }

    @Test
    fun `e7 - a v2 digest still conflicts on a changed payload`() {
        // An r57-era record: the predecessor blob carries a v2 digest for the id.
        val c = ctx()
        val id = 1_000_001L
        val faithful = request(c, id, extra = listOf("one", "two"), bootLine = "boot")
        val blob = listOf(
            PassJournal.MAGIC_V2, "boot=1", "seq=0", "last=$id", "schema=1", "legacy=17",
            "legacyKnown=1", "count=17", "countEver=1", "dedup=1",
            "fin=$id:${PassJournal.digestV2ForTests(faithful)}", "finL=1000000", "res=",
            "pending=", "history=", "noted=0", "alertPosted=0", "delivery=0:NONE:0",
            "lastRunMs=1700", "creditId=1000000", "logMono=0"
        ).joinToString("\n")
        JournalFiles.seedPredecessor(c, blob)
        PassJournal.resetProcessForTests()

        assertTrue("the migrated v2 payload replays as a duplicate",
            PassJournal.finish(c, faithful) is PassJournal.FinishResult.Duplicate)
        assertTrue("a changed payload against a v2 digest is still a conflict",
            PassJournal.finish(c, request(c, id, extra = listOf("one", "two,three"), bootLine = "boot"))
                is PassJournal.FinishResult.Conflict)
    }

    @Test
    fun `e7 - an unversioned digest stays unknown-payload legacy evidence`() {
        val c = ctx()
        val id = 1_000_001L
        val blob = listOf(
            PassJournal.MAGIC_V2, "boot=1", "seq=0", "last=$id", "schema=1", "legacy=17",
            "legacyKnown=1", "count=17", "countEver=1", "dedup=1",
            "fin=$id:0123456789abcdef", "finL=1000000", "res=",
            "pending=", "history=", "noted=0", "alertPosted=0", "delivery=0:NONE:0",
            "lastRunMs=1700", "creditId=1000000", "logMono=0"
        ).joinToString("\n")
        JournalFiles.seedPredecessor(c, blob)
        PassJournal.resetProcessForTests()

        assertTrue("a pre-r57 digest cannot be compared — a duplicate, never a conflict",
            PassJournal.finish(c, request(c, id, extra = listOf("anything")))
                is PassJournal.FinishResult.Duplicate)
    }
}
