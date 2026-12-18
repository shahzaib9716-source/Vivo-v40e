package com.sentra.helper

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * r61-D (review 58 H14): one-invariant fixtures with valid recomputed checksums and positive
 * controls, each killing one surviving production mutant at a behavioral assertion.
 */
class R61DH14FixturesTest : R60AHarness() {

    private fun seal(body: String): String = body + "end=" + FileJournal.sha256Hex(body)

    private fun liveWitnessBody(c: Context): String =
        JournalFiles.witness(c)!!.substringBefore("end=")

    private fun reseal(c: Context, body: String) {
        File(JournalFiles.live(c), FileJournal.WITNESS_NAME).writeText(seal(body))
    }

    private fun baseBlobLines(): List<String> = listOf(
        "boot=1", "seq=0", "last=1000001", "schema=1", "legacy=", "legacyKnown=1",
        "count=", "countEver=0", "dedup=1", "fin=", "res=", "retired=", "pending=",
        "history=", "noted=0", "alertState=0", "alertPosted=0", "delivery=0:NONE:0",
        "health=", "lastRunMs=0", "creditId=0", "logMono=0"
    )

    /* ================================================================== witness comparisons */

    @Test
    fun `h14 - witness generation and rev changed together are refused with a valid checksum`() {
        val c = ctx()
        committed(c, "seed")                               // gen_2: START + completion
        val gen = JournalFiles.generations(c).last().name.removePrefix("gen_").toLong()
        val body = liveWitnessBody(c)
            .replace("gen=$gen\n", "gen=901\n")
            .replace("rev=$gen\n", "rev=901\n")
        assertTrue(body.contains("gen=901\n") && body.contains("rev=901\n"))
        reseal(c, body)
        assertTrue("only the generation comparison can catch gen+rev together", refusedCold(c))

        val control = ctx()
        committed(control, "seed")
        assertEquals("positive control: the untouched generation loads", 1,
            PassJournal.state(cold(control)).fixCount)
    }

    @Test
    fun `h14 - witness image SHA changed alone is refused with a valid end checksum`() {
        val c = ctx()
        committed(c, "seed")
        val body = liveWitnessBody(c).replace(
            Regex("(?m)^image=[0-9a-f]{64}$"),
            "image=" + "0".repeat(64)
        )
        assertTrue(body.contains("image=" + "0".repeat(64)))
        reseal(c, body)
        assertTrue("only the image-SHA comparison can catch this", refusedCold(c))

        val control = ctx()
        committed(control, "seed")
        assertEquals("positive control: intact image SHA loads", 1,
            PassJournal.state(cold(control)).fixCount)
    }

    /* ================================================================== duplicate page entries */

    @Test
    fun `h14 - a duplicate equal page entry with a unique-count manifest is refused`() {
        val c = ctx()
        val id = committed(c, "seed")
        val page = PassJournal.finShardOf(id)
        val single = JournalFiles.pages(c).getValue(page)
        val duplicate = "$single\n$single"
        assertFalse(duplicate == single)
        val image = JournalFiles.image(c)!!
            .replace(Regex("(?m)^finPages=.*$"),
                "finPages=$page:1:${FileJournal.sha256Hex(duplicate)}")
        JournalFiles.wipeGenerations(c)
        JournalFiles.writeGeneration(c, 1, image, mapOf(page to duplicate))
        assertFalse("the duplicate entry fails the full scan", PassJournal.verifyAllPages(c))
        assertTrue("START refuses the duplicate page",
            PassJournal.startPass(c, 9_000L) is PassJournal.StartResult.Refused)
    }

    @Test
    fun `h14 - the unique page positive control still loads`() {
        val c = ctx()
        val id = committed(c, "seed")
        val page = PassJournal.finShardOf(id)
        val payload = JournalFiles.pages(c).getValue(page)
        assertEquals(1, payload.lines().count { it.isNotEmpty() })
        assertTrue(PassJournal.verifyAllPages(c))
        assertEquals(1, PassJournal.state(cold(c)).fixCount)
    }

    /* ================================================================== begin reconciliation */

    @Test
    fun `h14 - direct begin on an unreconciled abandoned START retires it first`() {
        val c = ctx()
        val old = PassJournal.nextId(c)                   // START committed, never finished
        assertTrue(old > 0L)
        PassJournal.resetProcessForTests()                // owner dies; START is abandoned
        val survivor = c.coldRestart()
        val next = old + 1L

        assertTrue("begin directly on an unreconciled abandoned START must reconcile first",
            PassJournal.begin(survivor, next, 9_000L))
        val dash = PassJournal.dashboard(survivor)
        assertEquals("the new START is active", next, dash.start?.id)
        assertTrue("the abandoned START left an interruption record: ${dash.history}",
            dash.history.any { it.contains("INTERRUPTED") })
        assertTrue("the abandoned reservation was retired before the new START",
            PassJournal.finish(survivor, request(survivor, old, "late")) is
                PassJournal.FinishResult.NotStarted)

        val control = ctx()
        val cid = PassJournal.nextId(control)
        assertTrue(PassJournal.finish(control, request(control, cid, "ok")) is
            PassJournal.FinishResult.Saved)
        assertEquals(1, PassJournal.state(cold(control)).fixCount)
    }

    /* ================================================================== decodable predecessor */

    @Test
    fun `h14 - a genuinely decodable predecessor with pending plus startMalformed is refused`() {
        val c = ctx()
        val lines = baseBlobLines().map {
            when {
                it.startsWith("pending=") -> "pending=1000001:1000"
                else -> it
            }
        } + "startMalformed=1"
        JournalFiles.seedPredecessor(c, (listOf(PassJournal.MAGIC_V2) + lines).joinToString("\n"))
        PassJournal.resetProcessForTests()
        val before = JournalFiles.snapshot(c)
        val rejected = PassJournal.startPass(c, 5_000L)
        assertTrue("the predecessor candidate must be rejected before adoption",
            rejected is PassJournal.StartResult.Refused)
        assertTrue("the pre-commit startMalformed/pending validator (not a later round-trip " +
            "failure) must reject it: $rejected",
            (rejected as PassJournal.StartResult.Refused).reason
                .contains("startMalformed with a pending marker"))
        assertTrue("the refused candidate writes nothing", before == JournalFiles.snapshot(c))
        assertTrue("the contradictory marker is unreadable, not adopted",
            PassJournal.readStart(c) is PassJournal.Read.Unreadable)

        val control = ctx()
        val okLines = baseBlobLines().map {
            when {
                it.startsWith("pending=") -> "pending=1000001:1000"
                else -> it
            }
        }
        JournalFiles.seedPredecessor(control, (listOf(PassJournal.MAGIC_V2) + okLines).joinToString("\n"))
        PassJournal.resetProcessForTests()
        val start = PassJournal.readStart(control)
        assertTrue("positive control: the decodable predecessor loads: $start",
            start is PassJournal.Read.Present)
        assertEquals(1_000_001L, (start as PassJournal.Read.Present).value.id)
    }

    @Test
    fun `h14 - migrated identity-less attempts render neutral diagnostics on the real path`() {
        for (state in listOf("UNCONFIRMED", "FAILED", "ATTEMPTED")) {
            val c = ctx()
            val lines = baseBlobLines().map {
                if (it.startsWith("delivery=")) "delivery=0:$state:1" else it
            }
            JournalFiles.seedPredecessor(c,
                (listOf(PassJournal.MAGIC_V2) + lines).joinToString("\n"))
            PassJournal.resetProcessForTests()

            val dash = PassJournal.dashboard(c)
            assertEquals(PassJournal.DeliveryState.NONE, dash.delivery.state)
            assertNotNull("the historical attempt is separated as a diagnostic",
                dash.deliveryDiagnostic)
            val warnings = MainActivity.ConsoleDurability.of(dash).warnLines(dash)
            assertTrue("the migrated diagnostic renders neutrally: $warnings",
                warnings.any { it.contains("Notification not confirmed") &&
                    it.contains("identity", ignoreCase = true) })
            assertFalse(warnings.any { it.contains("#0") || it.contains("EARLIER") })
        }
    }

    /* ================================================================== delivery evidence */

    @Test
    fun `h14 - historical indexed delivery evidence sets both deliveryRecorded and deliveryEvidence`() {
        val c = ctx()
        val older = committed(c, "older")
        val newer = committed(c, "newer")
        assertTrue(newer > older)
        edit(c, "delivery", "$older:FAILED:1")
        edit(c, "alertPosted", "0")
        val dash = PassJournal.dashboard(c)
        assertEquals(newer, dash.completed?.id)
        assertEquals(older, dash.delivery.id)
        assertTrue("historical indexed evidence is recorded on the dashboard", dash.deliveryRecorded)
        assertEquals(PassJournal.DeliveryEvidence.FINALIZED_WITHOUT_PAYLOAD, dash.deliveryEvidence)
        val lines = MainActivity.ConsoleDurability.of(dash).warnLines(dash)
        assertTrue("the warning names finalized evidence: $lines",
            lines.any { it.contains("EARLIER check #$older") && it.contains("on record") })

        // Legacy adopted evidence exercises the other indexed-evidence arm.
        val legacy = ctx()
        val lid = committed(legacy, "legacy-old")
        val lnew = committed(legacy, "legacy-new")
        val live = JournalFiles.live(legacy)
        live.listFiles().orEmpty().filter { it.name.startsWith("fin_") }.forEach { it.delete() }
        val base = JournalFiles.image(legacy)!!
            .replace(Regex("(?m)^finPages=.*$"), "finPages=")
            .replace(Regex("(?m)^delivery=.*$"), "delivery=$lid:FAILED:1")
            .replace(Regex("(?m)^alertPosted=.*$"), "alertPosted=0")
        val legacyImage = if (Regex("(?m)^finL=").containsMatchIn(base)) {
            base.replace(Regex("(?m)^finL=.*$"), "finL=$lid,$lnew")
        } else "$base\nfinL=$lid,$lnew"
        JournalFiles.write(legacy, legacyImage)
        val legacyDash = PassJournal.dashboard(legacy)
        assertEquals(lnew, legacyDash.completed?.id)
        assertTrue("legacy adopted evidence is recorded", legacyDash.deliveryRecorded)
        assertEquals(PassJournal.DeliveryEvidence.FINALIZED_WITHOUT_PAYLOAD, legacyDash.deliveryEvidence)
    }
}
