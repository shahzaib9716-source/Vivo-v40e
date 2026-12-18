package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * r60-A (review 57 G5/G6): an explicit begin is the SAME reconciled START construction as
 * startPass (owner lease included), and the flat-key migration reads every identity, ordering
 * and provenance member ONCE as a typed result — an unreadable member refuses every adopting
 * writer, an out-of-range member is normalized before it can be committed.
 */
class R60ABeginAndFlatMigrationTest : R60AHarness() {

    /* ================================================================== G5: explicit begin */

    @Test
    fun `g5 - a second context cannot re-begin a live owner's reservation`() {
        val c = ctx()
        val started = PassJournal.startPass(c, 1_000L) as PassJournal.StartResult.Started
        val other = android.content.Context(c.prefs)     // same journal, another owner token
        val before = JournalFiles.snapshot(c)

        assertFalse("the live owner's START is not replaceable by another context",
            PassJournal.begin(other, started.id, 2_000L))
        assertEquals("no stamp was rewritten and no lease was taken",
            before, JournalFiles.snapshot(other))
        val marker = PassJournal.readStart(c)
        assertTrue(marker is PassJournal.Read.Present)
        assertEquals("the original START stamp stands", 1_000L,
            (marker as PassJournal.Read.Present).value.startedMs)
    }

    @Test
    fun `g5 - the owning context may re-begin its own reservation as an idempotent no-op`() {
        val c = ctx()
        val started = PassJournal.startPass(c, 1_000L) as PassJournal.StartResult.Started
        val before = JournalFiles.snapshot(c)

        assertTrue("the authenticated owner retrigger is idempotent",
            PassJournal.begin(c, started.id, 2_000L))
        assertEquals("the owner's own replay rewrites nothing", before, JournalFiles.snapshot(c))
        val marker = PassJournal.readStart(c)
        assertTrue(marker is PassJournal.Read.Present)
        assertEquals("the original stamp stands", 1_000L,
            (marker as PassJournal.Read.Present).value.startedMs)
        assertTrue("the pass still completes under its own ownership",
            PassJournal.finish(c, request(c, started.id, "retrigger")) is PassJournal.FinishResult.Saved)
    }

    @Test
    fun `g5 - begin over a malformed legacy START clears the flag before committing`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_START_ID] = "not-a-number"
        c.prefs.data[PassJournal.KEY_START_MS] = 900L
        c.prefs.disk.putAll(c.prefs.data)
        PassJournal.resetProcessForTests()

        assertTrue("the explicit START itself is valid", PassJournal.begin(c, 1_000_001L, 900L))
        val cold = cold(c)
        assertTrue("the persisted image passes its own decoder",
            PassJournal.readStart(cold) is PassJournal.Read.Present)
        assertFalse("no startMalformed flag survives beside a valid marker",
            PassJournal.startPass(cold, 5_000L) is PassJournal.StartResult.Refused)
    }

    @Test
    fun `g5 - a migrated start flag beside a valid pending record fails the pre-commit validator`() {
        val source = ctx()
        PassJournal.nextId(source)                        // a real pending START record
        val blob = JournalFiles.image(source)!! + "\nstartMalformed=1"
        val c = ctx()
        JournalFiles.seedPredecessor(c, blob)
        PassJournal.resetProcessForTests()
        val before = JournalFiles.snapshot(c)

        PassJournal.breakStableStreak(c)                  // auxiliary adopting writer
        assertEquals("an auxiliary writer cannot persist a state its own decoder rejects",
            before, JournalFiles.snapshot(c))
        assertTrue("the contradictory record is refused, never adopted as a valid state",
            PassJournal.readStart(c) is PassJournal.Read.Unreadable)
        val cold = cold(c)
        assertEquals("a cold restart sees exactly the same untouched bytes",
            before, JournalFiles.snapshot(cold))
        assertTrue("the invalid record was never committed as if it were valid",
            PassJournal.startPass(cold, 5_000L) is PassJournal.StartResult.Refused)
    }

    /* ================================================================== G6: typed flat reads */

    @Test
    fun `g6 - an unreadable START marker refuses adoption instead of reissuing the id`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_START_ID] = 1_000_046L
        c.prefs.data[PassJournal.KEY_START_MS] = 900L
        c.prefs.data[PassJournal.KEY_BOOT] = 1L
        c.prefs.data[PassJournal.KEY_SEQ] = 45L
        c.prefs.disk.putAll(c.prefs.data)
        PassJournal.resetProcessForTests()
        c.prefs.failReadsForKey = PassJournal.KEY_START_ID
        val before = JournalFiles.snapshot(c)

        val started = PassJournal.startPass(c, 1_000L)
        assertTrue("unreadable identity evidence refuses the START: $started",
            started is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))

        c.prefs.failReadsForKey = null
        val cold = cold(c)
        val marker = PassJournal.readStart(cold)
        assertTrue("the original marker is adopted once it reads again",
            marker is PassJournal.Read.Present)
        assertEquals(1_000_046L, (marker as PassJournal.Read.Present).value.id)
    }

    @Test
    fun `g6 - an unreadable boot seed refuses adoption instead of allocating from zero`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_BOOT] = 300L
        c.prefs.data[PassJournal.KEY_SEQ] = 10L
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "3"
        c.prefs.disk.putAll(c.prefs.data)
        PassJournal.resetProcessForTests()
        c.prefs.failReadsForKey = PassJournal.KEY_BOOT
        val before = JournalFiles.snapshot(c)

        assertTrue(PassJournal.startPass(c, 1_000L) is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))
        PassJournal.breakStableStreak(c)
        assertEquals("an auxiliary writer adopts nothing over an unreadable ordering seed",
            before, JournalFiles.snapshot(c))
    }

    @Test
    fun `g6 - an unreadable sequence seed refuses adoption instead of allocating from zero`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_BOOT] = 300L
        c.prefs.data[PassJournal.KEY_SEQ] = 10L
        c.prefs.disk.putAll(c.prefs.data)
        PassJournal.resetProcessForTests()
        c.prefs.failReadsForKey = PassJournal.KEY_SEQ
        val before = JournalFiles.snapshot(c)

        assertTrue(PassJournal.startPass(c, 1_000L) is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))
    }

    @Test
    fun `g6 - an unreadable legacy count refuses the auxiliary adopting write`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_LEGACY_COUNT] = "2"
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "5"
        c.prefs.disk.putAll(c.prefs.data)
        PassJournal.resetProcessForTests()
        c.prefs.failReadsForKey = PassJournal.KEY_LEGACY_COUNT
        val before = JournalFiles.snapshot(c)

        PassJournal.breakStableStreak(c)
        assertEquals("unreadable provenance is not laundered into the readable total",
            before, JournalFiles.snapshot(c))
        assertTrue(PassJournal.startPass(c, 1_000L) is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))
    }

    @Test
    fun `g6 - a negative legacy count stays explicit unknown provenance and still loads cold`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_LEGACY_COUNT] = "-1"
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "3"
        c.prefs.disk.putAll(c.prefs.data)
        PassJournal.resetProcessForTests()

        PassJournal.breakStableStreak(c)                  // auxiliary adopting writer
        val cold = cold(c)
        assertEquals("the readable total survives", 3, PassJournal.state(cold).fixCount)
        assertTrue("the provenance is explicitly unknown, never a committed -1",
            PassJournal.state(cold).legacyInvalid)
    }

    @Test
    fun `g6 - an out-of-range legacy sequence is normalized before any commit`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_BOOT] = 1L
        c.prefs.data[PassJournal.KEY_SEQ] = 1_000_000L
        c.prefs.disk.putAll(c.prefs.data)
        PassJournal.resetProcessForTests()

        PassJournal.breakStableStreak(c)
        val cold = cold(c)
        assertTrue("the committed image passes its own strict decoder",
            PassJournal.startPass(cold, 5_000L) is PassJournal.StartResult.Started)
        val id = (PassJournal.startPass(cold, 6_000L) as PassJournal.StartResult.Started).id
        assertTrue("the normalized seed never reissues an id below the legacy ordering: $id",
            id > 1_000_000L)
    }
}
