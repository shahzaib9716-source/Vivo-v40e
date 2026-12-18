package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * r61-C (review 58 H7): the pinned v1 predecessor format (414152b) owns fin entries EXCLUSIVELY
 * by modulo-32. A witness v1 with a valid grammar does not authorize block ownership.
 */
class R61CPredecessorGrammarTest : R60AHarness() {

    private fun sha(text: String): String = FileJournal.sha256Hex(text)

    private fun predecessor(variant: String): android.content.Context {
        val c = ctx()
        installPredecessor(c, variant)
        PassJournal.resetProcessForTests()
        return c
    }

    @Test
    fun `h7 - a valid v1 witness with id 1 in fin_0 is refused`() {
        val c = predecessor("flat-page-compatible")
        val dir = JournalFiles.dir(c)
        val original = File(dir, "fin_0").readText()
        val inserted = "1:v3:" + "b".repeat(64) + "\n" + original
        File(dir, "fin_0").writeText(inserted)
        val image = File(dir, "image.v3").readText()
        val edited = image.replace(Regex("finPages=0:1:[0-9a-f]{64}"),
            "finPages=0:2:${sha(inserted)}")
        File(dir, "image.v3").writeText(edited)
        File(dir, "witness.txt").writeText("witness v1\nrev=13\nsha=${sha(edited)}")
        val before = JournalFiles.snapshot(c)

        assertNull("id 1 belongs to modulo page 1, not block page 0; the v1 witness stays valid",
            PassJournal.state(c).fixCount)
        assertTrue(PassJournal.startPass(c, 5_000L) is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))
    }

    @Test
    fun `h7 - a valid v1 witness with id 1 in its modulo page 1 is the positive control`() {
        val c = predecessor("flat-page-compatible")
        val dir = JournalFiles.dir(c)
        val inserted = "1:v3:" + "b".repeat(64)
        File(dir, "fin_1").writeText(inserted)
        val image = File(dir, "image.v3").readText()
        val originalPage = File(dir, "fin_0").readText()
        val edited = image.replace(Regex("finPages=0:1:[0-9a-f]{64}"),
            "finPages=0:1:${sha(originalPage)};1:1:${sha(inserted)}")
        File(dir, "image.v3").writeText(edited)
        File(dir, "witness.txt").writeText("witness v1\nrev=13\nsha=${sha(edited)}")

        assertEquals("the modulo-owned v1 page loads", 1, PassJournal.state(c).fixCount)
        val done = PassJournal.readCompletion(c)
        assertTrue("the completion is preserved: $done", done is PassJournal.Read.Present)
        assertEquals(32L, (done as PassJournal.Read.Present).value.id)
        assertTrue(PassJournal.startPass(c, 5_000L) is PassJournal.StartResult.Started)
    }

    @Test
    fun `h7 - the recorded predecessor fixture still opens under exclusive modulo ownership`() {
        val c = predecessor("flat-main")
        assertEquals(4, PassJournal.state(c).fixCount)
        assertTrue(PassJournal.startPass(c, 5_000L) is PassJournal.StartResult.Started)
    }

    @Test
    fun `h7 - a legacy modulo shard larger than the block page limit still loads`() {
        val c = predecessor("flat-page-compatible")
        val dir = JournalFiles.dir(c)
        // 129 entries all belong to modulo page 0 (id % 32 == 0). The predecessor placed
        // them in fin_0 without any per-shard cap; the block-page cap (128) must not reject it.
        val ids = (1..129).map { it * 32L }
        val payload = ids.joinToString("\n") { "$it:v3:" + "c".repeat(64) }
        File(dir, "fin_0").writeText(payload)
        val image = File(dir, "image.v3").readText()
        val edited = image
            .replace(Regex("finPages=0:1:[0-9a-f]{64}"),
                "finPages=0:${ids.size}:${sha(payload)}")
            .replace(Regex("(?m)^last=32$"), "last=${ids.last()}")
            .replace(Regex("(?m)^count=1$"), "count=${ids.size}")
        File(dir, "image.v3").writeText(edited)
        File(dir, "witness.txt").writeText("witness v1\nrev=13\nsha=${sha(edited)}")

        val started = PassJournal.startPass(c, 5_000L)
        assertTrue("the over-limit legacy shard loads: $started", started is PassJournal.StartResult.Started)
        assertEquals("the over-limit legacy shard loads", ids.size, PassJournal.state(c).fixCount)
        for (id in ids) {
            val replay = PassJournal.finish(c, request(c, id, "legacy-large"))
            assertTrue("#$id is preserved finalized evidence: $replay",
                replay is PassJournal.FinishResult.Duplicate ||
                    replay is PassJournal.FinishResult.Conflict)
        }
        assertTrue(PassJournal.startPass(c, 5_000L) is PassJournal.StartResult.Started)
    }

    @Test
    fun `h7 - contradictory duplicate inline predecessor fin entries are refused`() {
        fun record(fin: String): String {
            val lines = listOf(
                "boot=1", "seq=0", "last=1000001", "schema=1", "legacy=", "legacyKnown=1",
                "count=", "countEver=0", "dedup=1", "fin=$fin", "res=", "retired=", "pending=",
                "history=", "noted=0", "alertState=0", "alertPosted=0", "delivery=0:NONE:0",
                "health=", "lastRunMs=0", "creditId=0", "logMono=0"
            )
            return (listOf(PassJournal.MAGIC_V2) + lines).joinToString("\n")
        }
        val a = "v3:" + "a".repeat(64)
        val b = "v3:" + "b".repeat(64)
        val c = ctx()
        JournalFiles.seedPredecessor(c, record("1:$a,1:$b"))
        PassJournal.resetProcessForTests()
        val before = JournalFiles.snapshot(c)
        assertTrue("contradictory duplicates must not be adopted",
            PassJournal.startPass(c, 5_000L) is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))

        val control = ctx()
        JournalFiles.seedPredecessor(control, record("1:$a"))
        PassJournal.resetProcessForTests()
        assertTrue("the unique inline entry remains a positive control",
            PassJournal.startPass(control, 5_000L) is PassJournal.StartResult.Started)
    }
}
