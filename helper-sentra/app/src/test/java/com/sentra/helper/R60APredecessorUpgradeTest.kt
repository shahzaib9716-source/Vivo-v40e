package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * r60-A (review 57 G2): the immediately preceding release (414152b) is a REAL upgrade source.
 *
 * The directories below were written by the pinned predecessor classes themselves (modulo-32
 * `fin_<id % 32>` ownership, a flat `image.v3`, a `witness v1` carrying only the image digest).
 * A generation-zero decoder must verify THAT evidence under its own rules, repartition the
 * entries into block pages in memory and publish exactly one new generation; a refused
 * verification leaves the predecessor directory byte-for-byte untouched.
 */
class R60APredecessorUpgradeTest : R60AHarness() {

    private fun predecessor(variant: String): android.content.Context {
        val c = ctx()
        installPredecessor(c, variant)
        PassJournal.resetProcessForTests()
        return c
    }

    @Test
    fun `g2 - an ordinary completed predecessor journal opens and keeps its completions`() {
        val c = predecessor("flat-main")

        assertEquals("four passes are already on record", 4, PassJournal.state(c).fixCount)
        val completed = PassJournal.readCompletion(c)
        assertTrue("the newest predecessor completion decodes: $completed",
            completed is PassJournal.Read.Present)
        assertEquals(300_000_001L, (completed as PassJournal.Read.Present).value.id)

        for (id in listOf(1_000_001L, 1_000_002L, 150_000_002L, 300_000_001L)) {
            // A replay with a DIFFERENT payload is E7's Conflict; both outcomes prove the id
            // is still finalized evidence. Neither may ever be a new Saved pass.
            val replay = PassJournal.finish(c, request(c, id, "upgrade"))
            assertTrue("predecessor fin entry #$id stays finalized, never a new pass: $replay",
                replay is PassJournal.FinishResult.Duplicate || replay is PassJournal.FinishResult.Conflict)
        }
        assertEquals("the accepted predecessor delivery is preserved",
            PassJournal.DeliveryState.ACCEPTED, PassJournal.delivery(c).state)
        assertEquals("the predecessor alert watermark is preserved",
            1_000_002L, PassJournal.alertPostedId(c))
    }

    @Test
    fun `g2 - the first commit repartitions modulo pages into one verified block generation`() {
        val c = predecessor("flat-main")

        val next = PassJournal.nextId(c)
        assertTrue("allocation continues above every predecessor identity: $next",
            next > 300_000_010L)
        assertEquals("one generation transaction superseded the flat layout",
            listOf("gen_1"), JournalFiles.generations(c).map { it.name })
        assertFalse("the flat image is retired", File(JournalFiles.dir(c), "image.v3").exists())
        assertFalse("the flat witness is retired", File(JournalFiles.dir(c), "witness.txt").exists())
        assertFalse("no modulo-32 page survives",
            File(JournalFiles.dir(c), "fin_1").exists() || File(JournalFiles.dir(c), "fin_2").exists())

        val manifest = JournalFiles.image(c) ?: error("no image")
        assertTrue("block pages carry the repartitioned evidence: $manifest",
            manifest.contains("finPages=7812:") &&
                manifest.contains("1171875:") && manifest.contains("2343750:"))

        val cold = cold(c)
        assertEquals(4, PassJournal.state(cold).fixCount)
        for (id in listOf(1_000_001L, 1_000_002L, 150_000_002L, 300_000_001L)) {
            val replay = PassJournal.finish(cold, request(cold, id, "upgrade"))
            assertTrue("#$id is still finalized evidence after the repartition: $replay",
                replay is PassJournal.FinishResult.Duplicate || replay is PassJournal.FinishResult.Conflict)
        }
        assertTrue(PassJournal.readCompletion(cold) is PassJournal.Read.Present)
    }

    @Test
    fun `g2 - a predecessor image that does not match its v1 witness is refused untouched`() {
        val c = predecessor("flat-page-compatible")
        val witness = File(JournalFiles.dir(c), "witness.txt")
        witness.writeText(witness.readText().replace(Regex("sha=[0-9a-f]{64}"),
            "sha=" + "0".repeat(64)))
        val before = JournalFiles.snapshot(c)

        assertEquals("the predecessor witness is verified, not ignored",
            null, PassJournal.state(c).fixCount)
        val started = PassJournal.startPass(c, 5_000L)
        assertTrue("a wrong image digest refuses every writer: $started",
            started is PassJournal.StartResult.Refused)
        assertEquals("the predecessor files are left exactly as they were",
            before, JournalFiles.snapshot(c))
    }

    @Test
    fun `g2 - a deleted predecessor witness is not a fresh install beside an existing image`() {
        val c = predecessor("flat-page-compatible")
        File(JournalFiles.dir(c), "witness.txt").delete()
        val before = JournalFiles.snapshot(c)

        assertNull(PassJournal.state(c).fixCount)
        assertTrue(PassJournal.startPass(c, 5_000L) is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))
    }

    @Test
    fun `g2 - a predecessor page in the wrong modulo page refuses the adoption`() {
        val c = predecessor("flat-page-compatible")
        val dir = JournalFiles.dir(c)
        // Move the real entry (id 32, owner page 0) into page 1 and re-vouch the image/witness
        // under the predecessor's own grammar: content digests match, ownership does not.
        val payload = File(dir, "fin_0").readText()
        File(dir, "fin_0").delete()
        File(dir, "fin_1").writeText(payload)
        val image = File(dir, "image.v3").readText()
        val edited = image.replace(Regex("finPages=0:1:[0-9a-f]{64}"),
            "finPages=1:1:" + sha(payload))
        File(dir, "image.v3").writeText(edited)
        File(dir, "witness.txt").writeText("witness v1\nrev=1\nsha=" + sha(edited) + "\n")
        val before = JournalFiles.snapshot(c)

        assertNull("modulo-32 ownership is verified under the predecessor rules",
            PassJournal.state(c).fixCount)
        assertTrue(PassJournal.startPass(c, 5_000L) is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))
    }

    @Test
    fun `g2 - a foreign predecessor page file refuses the adoption instead of being ignored`() {
        val c = predecessor("flat-page-compatible")
        File(JournalFiles.dir(c), "fin_7").writeText("7:v3:" + "a".repeat(64))
        val before = JournalFiles.snapshot(c)

        assertNull(PassJournal.state(c).fixCount)
        assertTrue(PassJournal.startPass(c, 5_000L) is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))
    }

    private fun sha(text: String): String = java.security.MessageDigest.getInstance("SHA-256")
        .digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
}
