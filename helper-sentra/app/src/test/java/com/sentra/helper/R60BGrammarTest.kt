package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * r60-B (review 57 G8): EXACT grammars per witness/digest version and the WHOLE identity
 * relation, on cold load and pre-commit alike. Every fixture here changes exactly ONE fact
 * and re-seals the witness checksum where the witness itself is the mutated object, so a
 * green run cannot be explained by an incidental integrity mismatch.
 */
class R60BGrammarTest : R60AHarness() {

    private fun seal(body: String): String = body + "end=" + FileJournal.sha256Hex(body)

    /** Replace the live generation's witness with [body], re-sealed (checksum stays valid). */
    private fun reseal(c: android.content.Context, body: String) {
        File(JournalFiles.live(c), FileJournal.WITNESS_NAME).writeText(seal(body))
    }

    private fun liveWitnessBody(c: android.content.Context): String =
        JournalFiles.witness(c)!!.substringBefore("end=")

    @Test
    fun `g8 - witness revision must equal the generation, checksum recomputed`() {
        val c = ctx()
        committed(c, "one"); committed(c, "two")
        val gen = JournalFiles.generations(c).last().name.removePrefix("gen_").toLong()
        val body = liveWitnessBody(c)
        assertTrue("fixture names its own generation", body.contains("rev=$gen\n"))
        reseal(c, body.replace("rev=$gen\n", "rev=901\n"))
        assertTrue("rev=901 for generation $gen is refused even with a valid end=",
            refusedCold(c))
    }

    @Test
    fun `g8 - duplicate page lines in a witness are refused`() {
        val c = ctx()
        committed(c, "one")
        val body = liveWitnessBody(c)
        val pageLine = body.lines().single { it.startsWith("page=") }
        reseal(c, body + pageLine + "\n")
        assertTrue("the same page key twice is not a last-write-wins update", refusedCold(c))
    }

    @Test
    fun `g8 - an unknown witness field is refused`() {
        val c = ctx()
        committed(c, "one")
        reseal(c, liveWitnessBody(c) + "note=unexpected\n")
        assertTrue("the v2 grammar is a closed field set", refusedCold(c))
    }

    @Test
    fun `g8 - the fin manifest has exactly three components`() {
        val c = ctx()
        committed(c, "one")
        val image = JournalFiles.image(c)!!
        val manifest = image.lines().single { it.startsWith("finPages=") }
        JournalFiles.write(c, image.replace(manifest, manifest + ":extra"))
        assertTrue("a 4th manifest component is not ignored", refusedCold(c))
    }

    @Test
    fun `g8 - legacy bare-hex digests are exactly 16 hex chars`() {
        for (n in listOf(17, 31, 47, 63)) {
            val c = ctx()
            val id = committed(c, "seed")
            val shard = PassJournal.finShardOf(id)
            val payload = "$id:${"a".repeat(n)}"
            val image = JournalFiles.image(c)!!.lines().joinToString("\n") { line ->
                if (line.startsWith("finPages=")) "finPages=$shard:1:${FileJournal.sha256Hex(payload)}"
                else line
            }
            JournalFiles.wipeGenerations(c)
            JournalFiles.writeGeneration(c, 1, image, mapOf(shard to payload))
            assertTrue("bare hex of length $n is not a legacy digest", refusedCold(c))
        }
        // Control: the real 16-char legacy form still loads.
        val c = ctx()
        val id = committed(c, "seed")
        val shard = PassJournal.finShardOf(id)
        val payload = "$id:0123456789abcdef"
        val image = JournalFiles.image(c)!!.lines().joinToString("\n") { line ->
            if (line.startsWith("finPages=")) "finPages=$shard:1:${FileJournal.sha256Hex(payload)}"
            else line
        }
        JournalFiles.wipeGenerations(c)
        JournalFiles.writeGeneration(c, 1, image, mapOf(shard to payload))
        assertEquals("16 hex chars remain recognized legacy evidence",
            1, PassJournal.state(cold(c)).fixCount)
    }

    @Test
    fun `g8 - legacy finalized ids cannot overlap indexed, reserved or retired identities`() {
        // finL ∩ indexed fin
        run {
            val c = ctx()
            val id = committed(c, "seed")
            edit(c, "finL", id.toString())
            assertTrue("finL overlapping the indexed fin evidence", refusedCold(c))
        }
        // finL ∩ active reservation
        run {
            val c = ctx()
            committed(c, "seed")
            val second = PassJournal.nextId(c)
            edit(c, "finL", second.toString())
            assertTrue("finL overlapping an active reservation", refusedCold(c))
        }
        // finL ∩ retired
        run {
            val c = ctx()
            val id = PassJournal.nextId(c)
            val restarted = cold(c)
            assertTrue(PassJournal.reconcile(restarted, 5_000L))
            edit(restarted, "finL", id.toString())
            assertTrue("finL overlapping retired evidence", refusedCold(restarted))
        }
    }

    @Test
    fun `g8 - duplicate entries inside one identity set are refused`() {
        run {
            val c = ctx()
            val id = PassJournal.nextId(c)
            edit(c, "res", "$id,$id")
            assertTrue("duplicate reservation entries", refusedCold(c))
        }
        run {
            val c = ctx()
            val id = committed(c, "seed")
            edit(c, "finL", "$id,$id")
            assertTrue("duplicate legacy fin entries", refusedCold(c))
        }
        run {
            val c = ctx()
            val id = PassJournal.nextId(c)
            val restarted = cold(c)
            assertTrue(PassJournal.reconcile(restarted, 5_000L))
            edit(restarted, "retired", "$id,$id")
            assertTrue("duplicate retired entries", refusedCold(restarted))
        }
        run {
            val c = ctx()
            val id = PassJournal.nextId(c)
            edit(c, "owners", "$id:1-deadbeef:1,$id:1-deadbeef:1")
            assertTrue("duplicate owner records", refusedCold(c))
        }
    }

    @Test
    fun `g8 - an owner record requires its own live reservation`() {
        run {
            val c = ctx()
            val id = committed(c, "seed")
            edit(c, "owners", "$id:1-deadbeef:999")
            assertTrue("an owner record for a finalized id is contradictory", refusedCold(c))
        }
        run {
            val c = ctx()
            PassJournal.nextId(c)
            edit(c, "owners", "999999:1-deadbeef:999")
            assertTrue("an owner record for an unreserved id is contradictory", refusedCold(c))
        }
        run {
            val c = ctx()
            val id = PassJournal.nextId(c)
            val restarted = cold(c)
            assertTrue(PassJournal.reconcile(restarted, 5_000L))
            edit(restarted, "owners", "$id:1-deadbeef:999")
            assertTrue("an owner record for a retired id is contradictory", refusedCold(restarted))
        }
    }
}
