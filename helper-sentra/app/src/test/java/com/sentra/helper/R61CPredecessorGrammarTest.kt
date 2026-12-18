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
}
