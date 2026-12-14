package com.sentra.helper

import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * r59-A (review 56 F1/F2): the journal commit is a RECOVERABLE GENERATION, and the witness is
 * VERIFIED rather than merely written.
 *
 *  - F1: one commit = the whole new generation staged (image + changed pages + witness), fsynced,
 *    then ONE authoritative rename `gen_<n>.staging` → `gen_<n>`. Every named storage fault at
 *    every stage leaves either the complete new generation or the complete old one — the
 *    committed generation is byte-identical after a rejected commit and still loads after a
 *    cold restart. Obsolete generations are deleted only AFTER the switch is durable, and every
 *    page the committed generation references stays alive until then.
 *  - F2: the witness names the durable generation number (from the directory listing, not a
 *    process counter), the image digest and every page digest. A swapped image, a foreign
 *    witness or a witness of another generation refuses the load. A refused publish rename (or
 *    a failed read-back) is Indeterminate/Rejected, never Saved.
 */
class R59AGenerationCommitTest {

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

    private fun request(c: android.content.Context, id: Long, source: String = "r59a"): PassJournal.Finish {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(c),
            changed = listOf("accessibility master ON"),
            blocked = emptyList(),
            healthyAtStart = false
        )
        val report = Reporter.freeze(outcome, null, id).copy(
            kind = Reporter.Kind.FIXED_VERIFIED, action = Reporter.Action.BUMP_AND_ALERT,
            title = "Pinardin r59a", body = "$source body"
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

    /* ================================================================== F1 */

    @Test
    fun `f1 - every pre-publish storage fault leaves the committed generation byte-identical`() {
        val faults = listOf(
            "page write" to { FileJournal.faults.failStagingPageOnce = true },
            "image write" to { FileJournal.faults.failStagingImageOnce = true },
            "witness write" to { FileJournal.faults.failStagingWitnessOnce = true },
            "publish switch" to { FileJournal.faults.failSwitchOnce = true },
            "whole commit refused" to { FileJournal.faults.failCommitAttempts = 1 }
        )
        for ((name, arm) in faults) {
            val c = ctx()
            val first = committed(c, "first")
            assertEquals("precondition ($name): the generation was published",
                true, JournalFiles.generations(c).isNotEmpty())
            val next = PassJournal.nextId(c)
            val before = JournalFiles.snapshot(c)
            val countBefore = PassJournal.state(c).fixCount

            arm()
            val outcome = PassJournal.finish(c, request(c, next, "second"))
            assertTrue("$name: a failed commit is never Saved ($outcome)",
                outcome is PassJournal.FinishResult.Rejected || outcome is PassJournal.FinishResult.Indeterminate)
            assertEquals("$name: the committed generation is byte-identical",
                before, JournalFiles.snapshot(c))

            // Cold restart: the old generation is intact and readable; no page was replaced.
            val restarted = cold(c)
            assertEquals("$name: cold restart reads the untouched generation",
                countBefore, PassJournal.state(restarted).fixCount)
            assertTrue("$name: the first pass is still finalized evidence",
                PassJournal.finish(restarted, request(restarted, first, "first")) is PassJournal.FinishResult.Duplicate)

            // The next attempt without the fault publishes a complete new generation.
            val retry = PassJournal.finish(restarted, request(restarted, next, "second"))
            assertTrue("$name: retry after the fault saves ($retry)",
                retry is PassJournal.FinishResult.Saved)
            assertEquals("$name: sequence continues 5 → 6", 2, PassJournal.state(restarted).fixCount)
            assertFalse("$name: no staging debris survives a successful commit",
                JournalFiles.dir(restarted).list()?.any { it.endsWith(".staging") } == true)
        }
    }

    @Test
    fun `f1 - obstructing the switch never lands a new page beside the old image`() {
        val c = ctx()
        val first = committed(c, "first")
        // The next pass writes a fin page in ANOTHER shard: with per-file renames that page
        // would already sit beside the old image when the image rename is obstructed.
        var second = PassJournal.nextId(c)
        while (PassJournal.finShardOf(second) == PassJournal.finShardOf(first)) second = PassJournal.nextId(c)
        val firstPage = JournalFiles.live(c).name
        val before = JournalFiles.snapshot(c)
        val pageBefore = JournalFiles.pages(c)

        FileJournal.faults.failSwitchOnce = true
        val blocked = PassJournal.finish(c, request(c, second, "second"))
        assertTrue("the obstructed switch is Indeterminate, never Saved ($blocked)",
            blocked is PassJournal.FinishResult.Indeterminate)
        assertEquals("the whole journal directory is unchanged — no orphan page",
            before, JournalFiles.snapshot(c))
        assertEquals("no new fin page landed beside the old image", pageBefore, JournalFiles.pages(c))
        assertEquals("last generation unchanged", firstPage, JournalFiles.live(c).name)

        val restarted = cold(c)
        assertEquals("the loader reads the old directory cleanly", 1, PassJournal.state(restarted).fixCount)
        assertTrue("the outstanding START is still recoverable",
            PassJournal.finish(restarted, request(restarted, second, "second")) is PassJournal.FinishResult.Saved)
    }

    @Test
    fun `f1 - the committed generation keeps every referenced page alive until the switch lands`() {
        val c = ctx()
        // 40 passes spread across the fixed shards, each committing a new generation.
        val ids = ArrayList<Long>()
        repeat(40) { ids.add(PassJournal.nextId(c)); assertTrue(PassJournal.finish(c, request(c, ids.last())) is PassJournal.FinishResult.Saved) }
        // Reserve the next pass FIRST (that START commit is what moves the collection window),
        // then take the now-committed generation the next switch must leave alive.
        val next = PassJournal.nextId(c)
        val previous = JournalFiles.generations(c).dropLast(1).last()
        val previousSnapshot = previous.walkTopDown().filter { it.isFile }.associate { it.name to it.readText() }
        assertTrue("the previous generation references the fin pages",
            previousSnapshot.keys.any { it.startsWith("fin_") })

        // Obstruct the next switch: the newer generation must not be published, and the
        // previous generation must be intact with every page it references.
        FileJournal.faults.failSwitchOnce = true
        assertTrue(PassJournal.finish(c, request(c, next)) is PassJournal.FinishResult.Indeterminate)
        val after = previous.walkTopDown().filter { it.isFile }.associate { it.name to it.readText() }
        assertEquals("every page of the committed generation survives the failed switch",
            previousSnapshot, after)

        val latestBefore = JournalFiles.generations(c).last()
        // Now let the switch land: the superseded generation is still kept (GEN_KEEP window)
        // with its pages, and the newest generation alone is a complete, self-consistent set.
        val saved = PassJournal.finish(c, request(c, next))
        assertTrue("the switch lands on retry ($saved)", saved is PassJournal.FinishResult.Saved)
        val gens = JournalFiles.generations(c)
        assertTrue("the superseded generation is still kept", gens.any { it.name == latestBefore.name })
        val live = gens.last()
        val witness = File(live, FileJournal.WITNESS_NAME).readText()
        val image = File(live, FileJournal.IMAGE_NAME).readText()
        assertTrue("the newest witness names its own image digest",
            witness.contains("image=" + FileJournal.sha256Hex(image)))
        val pages = JournalFiles.pages(c)
        assertTrue("the newest generation carries pages", pages.isNotEmpty())
        for ((page, payload) in pages) {
            assertTrue("the witness carries page $page",
                witness.contains("page=$page:" + FileJournal.sha256Hex(payload)))
        }

        // Restart from the cold directory: the newest generation loads and all 42 passes are
        // still finalized evidence.
        val restarted = cold(c)
        assertEquals(41, PassJournal.state(restarted).fixCount)
        for (id in ids) {
            assertTrue("pass #$id resolves as a duplicate after restart",
                PassJournal.finish(restarted, request(restarted, id)) is PassJournal.FinishResult.Duplicate)
        }
    }

    @Test
    fun `f1 - obsolete generations are deleted only after the switch, and debris is harmless`() {
        val c = ctx()
        repeat(3) { committed(c, "g$it") }
        val before = JournalFiles.generations(c).map { it.name }
        assertEquals("collection keeps the newest window only", listOf("gen_5", "gen_6"), before)

        // Collection failure after the switch: the commit is Saved, the old generations stay.
        val next = PassJournal.nextId(c)
        FileJournal.faults.failObsoleteDelete = true
        val saved = PassJournal.finish(c, request(c, next))
        assertTrue("collection failure does not undo the commit ($saved)", saved is PassJournal.FinishResult.Saved)
        val withDebris = JournalFiles.generations(c).map { it.name }
        assertTrue("old generations linger as harmless debris", withDebris.size > 2)

        val restarted = cold(c)
        assertEquals("debris does not confuse the loader", 4, PassJournal.state(restarted).fixCount)
        assertTrue("the newest pass is readable", PassJournal.finish(restarted, request(restarted, next)) is PassJournal.FinishResult.Duplicate)

        // The next commit collects the debris; the newest generation is untouched.
        val last = PassJournal.nextId(restarted)
        val liveBefore = JournalFiles.live(restarted).name
        val liveBytes = JournalFiles.live(restarted).walkTopDown().filter { it.isFile }
            .associate { it.name to it.readText() }
        assertTrue(PassJournal.finish(restarted, request(restarted, last)) is PassJournal.FinishResult.Saved)
        assertTrue("collection keeps at most the newest window",
            JournalFiles.generations(restarted).size <= 2)
        assertTrue("the previously live generation is preserved",
            JournalFiles.generations(restarted).any { it.name == liveBefore })
        assertEquals("its bytes did not move", liveBytes,
            File(JournalFiles.dir(restarted), liveBefore).walkTopDown().filter { it.isFile }
                .associate { it.name to it.readText() })
    }

    /* ================================================================== F2 */

    @Test
    fun `f2 - a swapped image beside the generation witness is refused`() {
        val a = ctx()
        committed(a, "a1"); committed(a, "a2")
        val other = android.content.Context().apply {
            grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
        }
        committed(other, "b1"); committed(other, "b2")
        val foreignImage = JournalFiles.image(other)!!
        val ownImage = JournalFiles.image(a)!!

        // The review's counterexample: a completed image accepted beside a witness that names
        // other bytes (sha 21ab70b9 next to 060a1ec6).
        JournalFiles.writeRaw(a, foreignImage)
        val restarted = cold(a)
        assertTrue("a swapped image with a stale witness refuses the load",
            PassJournal.finish(restarted, request(restarted, 1_000_002L)) is PassJournal.FinishResult.Indeterminate)
        assertTrue("the store does not silently start over either",
            PassJournal.startPass(restarted, 9_000L) is PassJournal.StartResult.Refused)

        // Restoring the original bytes restores the store.
        JournalFiles.writeRaw(a, ownImage)
        val back = cold(a)
        assertEquals("the original generation loads again", 2, PassJournal.state(back).fixCount)
    }

    @Test
    fun `f2 - a witness naming another generation or another digest is refused`() {
        val c = ctx()
        committed(c, "x"); committed(c, "y")
        val gens = JournalFiles.generations(c)
        val newest = gens.last()
        val older = gens.first()
        val witness = File(newest, FileJournal.WITNESS_NAME).readText()
        val image = File(newest, FileJournal.IMAGE_NAME).readText()

        // Witness of the OLDER generation placed on the newest: generation + digest disagree.
        File(newest, FileJournal.WITNESS_NAME).writeText(File(older, FileJournal.WITNESS_NAME).readText())
        var restarted = cold(c)
        assertTrue("a foreign witness is refused",
            PassJournal.finish(restarted, request(restarted, 1_000_002L)) is PassJournal.FinishResult.Indeterminate)

        // A re-sealed witness whose image digest is wrong is refused as well (the checksum
        // over the witness itself is valid, so only the image comparison can catch it).
        val wrongDigest = witness.replace(
            Regex("image=[0-9a-f]{64}"),
            "image=" + "0".repeat(64)
        )
        assertNotNull(wrongDigest)
        File(newest, FileJournal.WITNESS_NAME).writeText(wrongDigest)
        restarted = cold(c)
        assertTrue("a wrong image digest in the witness is refused",
            PassJournal.finish(restarted, request(restarted, 1_000_002L)) is PassJournal.FinishResult.Indeterminate)

        // A witness whose own checksum no longer holds (torn witness) is refused.
        File(newest, FileJournal.WITNESS_NAME).writeText(witness.trimEnd() + "0")
        restarted = cold(c)
        assertTrue("a torn witness checksum is refused",
            PassJournal.finish(restarted, request(restarted, 1_000_002L)) is PassJournal.FinishResult.Indeterminate)

        // And the intact witness lets the newest image load.
        File(newest, FileJournal.WITNESS_NAME).writeText(witness)
        assertEquals("image is intact", image, File(newest, FileJournal.IMAGE_NAME).readText())
        restarted = cold(c)
        assertEquals("intact witness loads", 2, PassJournal.state(restarted).fixCount)
    }

    @Test
    fun `f2 - the witness generation is durable, not a process counter`() {
        val c = ctx()
        committed(c, "one")
        val firstWitness = JournalFiles.witness(c)!!
        assertTrue("witness names its generation", firstWitness.contains("gen=2\n"))

        // A cold process continues the durable generation numbering.
        val restarted = cold(c)
        committed(restarted, "two")
        val gens = JournalFiles.generations(restarted)
        assertEquals(listOf("gen_3", "gen_4"), gens.map { it.name })
        val secondWitness = File(gens.last(), FileJournal.WITNESS_NAME).readText()
        assertTrue("the second generation names itself", secondWitness.contains("gen=4\n"))
        assertTrue("rev is the generation number, surviving the restart",
            secondWitness.contains("rev=4\n"))

        // Deleting only the newest generation rolls back to the previous COMPLETE generation.
        gens.last().deleteRecursively()
        val rolled = cold(restarted)
        assertEquals("the previous fully valid generation is chosen", 1, PassJournal.state(rolled).fixCount)
        assertTrue("it is the first pass", PassJournal.finish(rolled, request(rolled, 1_000_001L, "one")) is PassJournal.FinishResult.Duplicate)
    }

    @Test
    fun `f2 - a lost read-back after the switch is Indeterminate and the generation still lands`() {
        val c = ctx()
        committed(c, "seed")
        val next = PassJournal.nextId(c)
        val before = JournalFiles.snapshot(c)
        FileJournal.faults.failVerifyFromCommit = 1
        val outcome = PassJournal.finish(c, request(c, next))
        assertTrue("the unconfirmed publish is Indeterminate, never Saved ($outcome)",
            outcome is PassJournal.FinishResult.Indeterminate)
        assertTrue("the switch did land durably", JournalFiles.snapshot(c) != before)
        val restarted = cold(c)
        assertEquals("the cold store sees the completed pass", 2, PassJournal.state(restarted).fixCount)
    }
}
