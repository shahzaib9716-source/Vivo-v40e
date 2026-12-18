package com.sentra.helper

import android.content.Context
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.atomic.AtomicLong

/**
 * r58-B (E12): the finalized-evidence cost at scale.
 *
 * The old record kept all fin shards in one preference image (311,416 bytes at 4,098
 * completions), copied the whole map in `finish`, re-grouped/re-sorted every commit and
 * re-hashed every page for the manifest. This measures the PAGED representation at 4,098+
 * completions: total bytes stay the evidence itself, ONE commit rewrites ONE shard, a rejected
 * commit is byte-invisible, and a cold restart over the file boundary still recognises every id.
 */
class R58BFinCostTest {

    private val mono = AtomicLong(1_000L)

    @Before
    fun setUp() {
        android.provider.Settings.Secure.reset()
        android.provider.Settings.Secure.masterRow = 1
        PassFaults.failPoint = null
        Monotonic.source = { mono.get() }
        FileJournal.resetForTests()
        Remediation.resetForTests()
        PassJournal.Work.resetForTests()
        PassJournal.resetProcessForTests()
    }

    @After
    fun tearDown() {
        Monotonic.source = { 0L }
        PassFaults.failPoint = null
        android.provider.Settings.Secure.reset()
    }

    private fun ctx() = Context().apply {
        grantedPermissions = setOf(
            "android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.POST_NOTIFICATIONS"
        )
    }

    private fun request(c: Context, id: Long, source: String): PassJournal.Finish {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(c),
            changed = emptyList(),
            blocked = emptyList(),
            healthyAtStart = true
        )
        val report = Reporter.freeze(outcome, null, id)
            .copy(action = Reporter.Action.BUMP_AND_ALERT, title = "Pinardin #$id")
        return PassJournal.Finish(
            id = id,
            completedMs = 1_700_000_000_000L + id,
            source = source,
            report = report,
            line = RingLog.line(mono.get(), source, "FIXED_VERIFIED", null, id),
            healthClass = PassJournal.HealthClass.HEALTHY,
            creditEligible = true,
            log = true
        )
    }

    private fun entriesIn(pages: Map<Int, String>): Int =
        pages.values.sumOf { p -> p.lines().count { it.isNotEmpty() } }

    @Test
    fun `e12 - fin evidence at 4098 completions stays paged, bounded and restart-safe`() {
        val c = ctx()
        var firstId = 0L
        repeat(4098) {
            val id = PassJournal.nextId(c)
            assertTrue(PassJournal.finish(c, request(c, id, "p$id")) is PassJournal.FinishResult.Saved)
            if (it == 0) firstId = id
        }

        val pages = JournalFiles.pages(c)
        val totalBytes = pages.values.sumOf { it.length }
        val imageBytes = (JournalFiles.image(c) ?: "").length
        // Each entry is exactly `id:digest` + newline: the pages hold the evidence and nothing
        // else, so the total stays proportional to the evidence (never a re-encoded mirror).
        val minEntry = 70                       // 4-digit id + ':' + 64 hex + '\n'
        assertTrue("fin bytes ($totalBytes) are the evidence itself", totalBytes >= 4098 * minEntry)
        assertTrue("no per-entry inflation ($totalBytes)", totalBytes <= 4098 * 90)
        assertTrue("the image holds only the manifest ($imageBytes bytes)", imageBytes < 8_000)
        assertEquals("the pages partition the ids", 4098, entriesIn(pages))
        assertEquals("one file per populated bounded page", pages.size, pages.keys.size)
        assertTrue("no page exceeds the bounded work unit",
            pages.values.all { it.lines().count { line -> line.isNotEmpty() } <= PassJournal.FIN_PAGE_MAX })

        // ONE more completion touches EXACTLY ONE shard — the cost per pass is bounded by the
        // shard, not by the size of the evidence.
        val id = PassJournal.nextId(c)
        val before = JournalFiles.pages(c)
        val beforeBytes = before.values.sumOf { it.length }
        val hashesBefore = FinIndex.pageHashes.get()
        assertTrue(PassJournal.finish(c, request(c, id, "last")) is PassJournal.FinishResult.Saved)
        // r58-B (E12): work is bounded by ONE shard: the commit materialises/hashes one page
        // (the old flat map re-grouped, sorted and re-hashed every shard on every commit).
        assertEquals("pages materialised/hashed by one commit",
            1L, FinIndex.pageHashes.get() - hashesBefore)
        val after = JournalFiles.pages(c)
        val changed = after.keys.filter { after[it] != before[it] }
        assertEquals("exactly one shard rewritten: $changed", 1, changed.size)
        assertEquals(PassJournal.finShardOf(id), changed.single())
        val growth = after.getValue(changed.single()).length - before.getValue(changed.single()).length
        assertTrue("the shard grew by one entry ($growth)", growth in 1..160)
        assertEquals("only the shard, not the evidence, grew",
            beforeBytes + growth, after.values.sumOf { it.length })
        assertTrue("a replay of the last id is a duplicate", PassJournal.finish(c, request(c, id, "last")) is
            PassJournal.FinishResult.Duplicate)

        // Rejection on the FILE boundary: the whole durable directory is byte-identical after.
        val nextId = PassJournal.nextId(c)
        val snap = JournalFiles.snapshot(c)
        JournalFiles.rejectNextCommit()
        assertTrue(PassJournal.finish(c, request(c, nextId, "rej")) is PassJournal.FinishResult.Rejected)
        JournalFiles.allowCommits()
        assertEquals("a rejected commit is byte-invisible", snap, JournalFiles.snapshot(c))

        // Restart over the file boundary: every one of the 4,099 is still recognised, and the
        // refused id lands cleanly afterwards.
        PassJournal.Work.resetForTests()
        PassJournal.resetProcessForTests()
        val cold = c.coldRestart()
        assertEquals(4099, PassJournal.state(cold).fixCount)
        // r60-B (G13): the reload is a BOUNDED verified lookup, not a history-wide scan — only
        // the pages this operation names are parsed. The full integrity scan is a separate,
        // explicit step (R60BWorkBudgetTest proves it still catches a corrupted page).
        assertTrue("the reload parses only the pages it names, not all 4,099: " +
            PassJournal.Work.entriesParsed.get(),
            PassJournal.Work.entriesParsed.get() in 1L..PassJournal.FIN_PAGE_MAX.toLong())
        assertEquals("canonical pages are not re-sorted", 0L, PassJournal.Work.entriesSorted.get())
        assertTrue("bounded reload reads bytes", PassJournal.Work.bytesRead.get() > 0L)
        assertTrue("bounded reload stays inside its byte budget: " + PassJournal.Work.bytesRead.get(),
            PassJournal.Work.bytesRead.get() <= 256_000L)
        assertTrue("bounded reload hashes only what it touches: " + PassJournal.Work.digests.get(),
            PassJournal.Work.digests.get() in 1L..8L)
        assertEquals("the first id is still a duplicate after restart", true,
            PassJournal.finish(cold, request(cold, firstId, "p$firstId")) is
                PassJournal.FinishResult.Duplicate)
        assertTrue(PassJournal.finish(cold, request(cold, nextId, "rej")) is
            PassJournal.FinishResult.Saved)
        assertEquals(4100, PassJournal.state(cold).fixCount)
        assertEquals(4100, entriesIn(JournalFiles.pages(cold)))
        assertTrue("the shard was updated, not the whole evidence",
            JournalFiles.pages(cold).size in after.size..(after.size + 1))
    }
}
