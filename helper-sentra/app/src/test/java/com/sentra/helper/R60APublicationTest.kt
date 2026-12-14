package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * r60-A (review 57 G1/G3/G4 + the G15 staging debris): enumeration is TYPED evidence, a
 * publication is phase-aware and verified whole, and arithmetic/retention never invents or
 * narrows a generation or page number.
 *
 * Every test arms exactly one fault and compares the WHOLE journal directory before/after:
 * a pre-switch failure leaves the previous generation byte-identical, a post-switch surprise is
 * Indeterminate (never Rejected), and a listing failure is never read as "no published state".
 */
class R60APublicationTest : R60AHarness() {

    /* ================================================================== G1: typed listing */

    @Test
    fun `g1 - a generation listing failure refuses the write instead of migrating over the journal`() {
        val c = ctx()
        val first = committed(c)                       // completion 1000001
        val reserved = PassJournal.nextId(c)           // reservation 1000002
        assertEquals(1_000_002L, reserved)
        val before = JournalFiles.snapshot(c)

        FileJournal.faults.failListingOnce = true
        val started = PassJournal.startPass(c, 7_000L)
        assertTrue("an unresolved listing refuses the START: $started",
            started is PassJournal.StartResult.Refused)
        assertEquals("a refused listing wrote nothing", before, JournalFiles.snapshot(c))

        val cold = cold(c)
        assertEquals("the completed pass still counts once", 1, PassJournal.state(cold).fixCount)
        assertTrue("the completion is not re-issued or re-credited",
            PassJournal.finish(cold, request(cold, first, "seed")) is PassJournal.FinishResult.Duplicate)
        assertTrue("the reservation survived the failed listing",
            PassJournal.readStart(cold) is PassJournal.Read.Present)
    }

    @Test
    fun `g1 - a generation name outside Long range is unresolved metadata not an absent generation`() {
        val c = ctx()
        committed(c)
        File(JournalFiles.dir(c), "gen_99999999999999999999999").mkdirs()
        val before = JournalFiles.snapshot(c)

        val started = PassJournal.startPass(c, 7_000L)
        assertTrue("unparseable generation metadata refuses the write: $started",
            started is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))
        File(JournalFiles.dir(c), "gen_99999999999999999999999").deleteRecursively()
        assertEquals("the committed generation still loads after the debris is removed",
            1, PassJournal.state(cold(c)).fixCount)
    }

    @Test
    fun `g1 - a page enumeration failure refuses a writer even with an empty manifest`() {
        val c = ctx()
        assertTrue(PassJournal.nextId(c) > 0L)          // initialized store, no fin pages
        val before = JournalFiles.snapshot(c)

        FileJournal.faults.failPageListingOnce = true
        assertEquals("an unresolved page listing refuses the next reservation",
            0L, PassJournal.nextId(c))
        assertEquals(before, JournalFiles.snapshot(c))
    }

    @Test
    fun `g1 - an unparseable page name is refused instead of silently dropped from the page set`() {
        val c = ctx()
        committed(c)
        val decoy = File(JournalFiles.dir(c), "gen_2/fin_99999999999999999999")
        decoy.writeText("1000001:v3:bad")
        val before = JournalFiles.snapshot(c)

        val started = PassJournal.startPass(c, 7_000L)
        assertTrue("page metadata that cannot be interpreted refuses the write: $started",
            started is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))

        decoy.delete()
        assertTrue("the store itself was never damaged",
            PassJournal.startPass(cold(c), 8_000L) is PassJournal.StartResult.Started)
    }

    /* ================================================================== G3: phased publication */

    @Test
    fun `g3 - a staged page lost before the witness never reports Saved`() {
        val c = ctx()
        committed(c)
        val id = PassJournal.nextId(c)
        val before = JournalFiles.snapshot(c)

        FileJournal.faults.onStagingForTests = { staged ->
            staged.listFiles().orEmpty().filter { it.name.startsWith("fin_") }.forEach { it.delete() }
        }
        val result = PassJournal.finish(c, request(c, id, "staged-loss"))
        FileJournal.faults.onStagingForTests = null
        assertTrue("the staged generation is verified BEFORE the switch: $result",
            result is PassJournal.FinishResult.Rejected ||
                result is PassJournal.FinishResult.Indeterminate)
        assertEquals("the previous generation is byte-identical", before, JournalFiles.snapshot(c))
        assertEquals("the old completion still stands", 1, PassJournal.state(cold(c)).fixCount)
    }

    @Test
    fun `g3 - a post-switch stat surprise is Indeterminate never Rejected`() {
        val c = ctx()
        committed(c)
        val id = PassJournal.nextId(c)

        FileJournal.faults.failPostSwitchStatOnce = true
        val result = PassJournal.finish(c, request(c, id, "post-switch"))
        assertTrue("the generation was already published, so the outcome is uncertain: $result",
            result is PassJournal.FinishResult.Indeterminate)

        val cold = cold(c)
        assertTrue("a cold restart reconciles the completion that really landed",
            PassJournal.finish(cold, request(cold, id, "post-switch")) is PassJournal.FinishResult.Duplicate)
        assertEquals(2, PassJournal.state(cold).fixCount)
    }

    @Test
    fun `g3 - the whole published generation is verified before Saved`() {
        val c = ctx()
        committed(c)
        val id = PassJournal.nextId(c)

        FileJournal.faults.onPublishedForTests = { published ->
            published.listFiles().orEmpty().filter { it.name.startsWith("fin_") }.forEach { it.delete() }
        }
        val result = PassJournal.finish(c, request(c, id, "published-loss"))
        FileJournal.faults.onPublishedForTests = null
        assertTrue("a generation whose pages do not read back is not Saved: $result",
            result is PassJournal.FinishResult.Indeterminate)
        assertTrue("cold reconciliation refuses the damaged generation instead of trusting Saved",
            refusedCold(c))
    }

    @Test
    fun `g3 - the parent directory sync barrier is part of the publication outcome`() {
        val c = ctx()
        committed(c)
        val id = PassJournal.nextId(c)
        val before = JournalFiles.snapshot(c)

        FileJournal.faults.failParentDirFsyncOnce = true
        val result = PassJournal.finish(c, request(c, id, "parent-fsync"))
        assertTrue("a failed rename durability barrier is not Saved: $result",
            result is PassJournal.FinishResult.Indeterminate)
        assertTrue("the previous generation's bytes are still on disk",
            before.entries.all { (name, bytes) ->
                !name.startsWith("gen_2/") || JournalFiles.snapshot(c)[name]?.contentEquals(bytes) == true
            })
        val cold = cold(c)
        assertTrue("a cold restart reconciles whatever actually landed",
            PassJournal.finish(cold, request(cold, id, "parent-fsync")) is PassJournal.FinishResult.Duplicate)
    }

    @Test
    fun `g3 - a staging directory sync failure refuses before the switch`() {
        val c = ctx()
        committed(c)
        val id = PassJournal.nextId(c)
        val before = JournalFiles.snapshot(c)

        FileJournal.faults.failStagingDirFsyncOnce = true
        val result = PassJournal.finish(c, request(c, id, "staging-fsync"))
        assertTrue("an unsynced staging directory never publishes: $result",
            result is PassJournal.FinishResult.Rejected ||
                result is PassJournal.FinishResult.Indeterminate)
        assertEquals(before, JournalFiles.snapshot(c))
        assertEquals(1, PassJournal.state(cold(c)).fixCount)
    }

    @Test
    fun `g3 - a carried page whose sync fails rejects the commit and keeps the old generation`() {
        val c = ctx()
        committed(c)                                     // fin page 0 exists
        val far = 1_000_000_000L                         // a different block page
        assertTrue(PassJournal.begin(c, far, 5_000L))
        val before = JournalFiles.snapshot(c)

        FileJournal.faults.failCarriedPageSyncOnce = true
        val result = PassJournal.finish(c, request(c, far, "carried-sync"))
        assertTrue("a carried page that could not be synced is not Saved: $result",
            result is PassJournal.FinishResult.Rejected ||
                result is PassJournal.FinishResult.Indeterminate)
        assertEquals(before, JournalFiles.snapshot(c))

        val retry = PassJournal.finish(c, request(c, far, "carried-sync"))
        assertTrue("the same pass completes once the sync works again: $retry",
            retry is PassJournal.FinishResult.Saved)
    }

    /* ================================================================== G4: arithmetic + retention */

    @Test
    fun `g4 - an allocation above the supported block range refuses before reserving`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_ALERT_STATE_ID] = 274_877_906_944L
        c.prefs.disk.putAll(c.prefs.data)
        PassJournal.resetProcessForTests()
        val before = JournalFiles.snapshot(c)

        val started = PassJournal.startPass(c, 1_000L)
        assertTrue("the unsupported id is rejected BEFORE any reservation: $started",
            started is PassJournal.StartResult.Refused)
        assertEquals("no image, no page and no negative page key was published",
            before, JournalFiles.snapshot(c))
        assertFalse(JournalFiles.dir(c).listFiles().orEmpty().any {
            it.name.contains("-2147475836")
        })
    }

    @Test
    fun `g4 - the largest supported id round-trips through its block page`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_ALERT_STATE_ID] = 274_877_906_944L
        c.prefs.disk.putAll(c.prefs.data)
        PassJournal.resetProcessForTests()
        val largest = 274_877_906_944L

        assertTrue("the boundary id itself is still representable",
            PassJournal.begin(c, largest, 1_000L))
        assertTrue(PassJournal.finish(c, request(c, largest, "boundary")) is PassJournal.FinishResult.Saved)

        val cold = cold(c)
        assertTrue("the completion decodes after a cold restart",
            PassJournal.readCompletion(cold) is PassJournal.Read.Present)
        assertTrue(PassJournal.finish(cold, request(cold, largest, "boundary")) is PassJournal.FinishResult.Duplicate)
        assertFalse("no negative page key was ever encoded",
            (JournalFiles.image(cold) ?: "").contains("finPages=-"))
    }

    @Test
    fun `g4 - generation exhaustion refuses the commit without touching committed bytes`() {
        val c = ctx()
        committed(c)
        val id = PassJournal.nextId(c)
        val exhausted = File(JournalFiles.dir(c), "gen_${Long.MAX_VALUE}.staging")
        exhausted.mkdirs()
        File(exhausted, "junk").writeText("junk")
        val before = JournalFiles.snapshot(c)

        val result = PassJournal.finish(c, request(c, id, "exhaustion"))
        assertTrue("no generation number is available, so nothing is published: $result",
            result is PassJournal.FinishResult.Rejected)
        assertEquals(before, JournalFiles.snapshot(c))
        assertFalse(JournalFiles.dir(c).listFiles().orEmpty().any { it.name.startsWith("gen_-") })
        assertEquals("the old completion is still the only one", 1, PassJournal.state(cold(c)).fixCount)

        exhausted.deleteRecursively()
        assertTrue("the pass completes once a generation number exists again",
            PassJournal.finish(c, request(c, id, "exhaustion")) is PassJournal.FinishResult.Saved)
    }

    @Test
    fun `g4 - retention keeps the newest ACTUAL generations and reclaims staging debris`() {
        val c = ctx()
        committed(c, "one")
        committed(c, "two")                              // generations 1..4
        val debris = File(JournalFiles.dir(c), "gen_9.staging")
        debris.mkdirs()
        File(debris, "junk").writeText("junk")

        assertTrue("the next reservation still publishes above every directory seen",
            PassJournal.nextId(c) > 0L)                  // generation 10
        assertEquals("the previous REAL generation is retained beside the new one",
            listOf("gen_4", "gen_10"), JournalFiles.generations(c).map { it.name })
        assertFalse("abandoned staging debris is collected after a verified publication",
            debris.exists())
        assertEquals(2, PassJournal.state(cold(c)).fixCount)
    }

    @Test
    fun `g4 - a failed staging cleanup is reclaimed by the next success which keeps its parent`() {
        val c = ctx()
        committed(c, "one")
        committed(c, "two")
        val debris = File(JournalFiles.dir(c), "gen_9.staging")
        debris.mkdirs()
        File(debris, "junk").writeText("junk")

        FileJournal.faults.failStagingCleanupOnce = true
        assertTrue(PassJournal.nextId(c) > 0L)           // generation 10, cleanup refused
        assertTrue("a failed cleanup leaves the debris for the next publication", debris.exists())
        assertEquals(listOf("gen_4", "gen_10"), JournalFiles.generations(c).map { it.name })

        assertTrue(PassJournal.nextId(c) > 0L)           // generation 11, cleanup succeeds
        assertFalse("the retry reclaims the abandoned staging directory", debris.exists())
        assertEquals(listOf("gen_10", "gen_11"), JournalFiles.generations(c).map { it.name })
        assertEquals(2, PassJournal.state(cold(c)).fixCount)
    }
}
