package com.sentra.helper

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * r61-C (review 58 H9): typed reads decode the raw observed value from ONE consistent
 * preference snapshot. An asymmetric second presence probe/failing second read can no longer
 * turn an observed-present member into absent or launder it into a default.
 */
class R61CMigrationSnapshotTest : R60AHarness() {

    private fun guardCtx() = Context()

    @Test
    fun `h9 - numeric string values are read once without a second presence probe`() {
        val c = guardCtx()
        c.prefs.data["start"] = "1000001"
        c.prefs.data["boot"] = "201"
        c.prefs.data["seq"] = "55"
        c.prefs.containsAbsentFromCall = mapOf("start" to 2, "boot" to 2, "seq" to 2)
        assertEquals(SafeStore.ReadResult.Present(1_000_001L), SafeStore.readLongValue(c, "start"))
        assertEquals(SafeStore.ReadResult.Present(201L), SafeStore.readLongValue(c, "boot"))
        assertEquals(SafeStore.ReadResult.Present(55L), SafeStore.readLongValue(c, "seq"))

        val d = guardCtx()
        d.prefs.data["start"] = "1000001"
        d.prefs.failReadFromCall = mapOf("start" to 2)
        assertEquals("a failing second read is not a changed value",
            SafeStore.ReadResult.Present(1_000_001L), SafeStore.readLongValue(d, "start"))
        assertEquals("a malformed value stays malformed, never absent",
            SafeStore.ReadResult.Malformed<String>("abc"),
            run {
                val e = guardCtx()
                e.prefs.data["start"] = "abc"
                e.prefs.containsAbsentFromCall = mapOf("start" to 2)
                SafeStore.readLongValue(e, "start")
            })
    }

    @Test
    fun `h9 - long integers and booleans are decoded by observed raw type`() {
        val a = guardCtx()
        a.prefs.data["long"] = 1_000_001L
        a.prefs.containsAbsentFromCall = mapOf("long" to 2)
        assertEquals(SafeStore.ReadResult.Present(1_000_001L), SafeStore.readLongValue(a, "long"))
        assertEquals("a Long raw value is still an Integer read",
            SafeStore.ReadResult.Present(1_000_001), SafeStore.readIntValue(a, "long"))

        val b = guardCtx()
        b.prefs.data["int"] = 1
        b.prefs.containsAbsentFromCall = mapOf("int" to 2)
        assertEquals(SafeStore.ReadResult.Present(1), SafeStore.readIntValue(b, "int"))
        assertEquals("an Int 1 raw value is a true Boolean",
            SafeStore.ReadResult.Present(true), SafeStore.readBooleanValue(b, "int"))

        val c = guardCtx()
        c.prefs.data["bool"] = true
        c.prefs.failReadFromCall = mapOf("bool" to 2)
        assertEquals("a Boolean raw value survives a lost second read",
            SafeStore.ReadResult.Present(true), SafeStore.readBooleanValue(c, "bool"))

        val d = guardCtx()
        d.prefs.data["int"] = 1
        d.prefs.failReadFromCall = mapOf("int" to 2)
        assertEquals(SafeStore.ReadResult.Present(1), SafeStore.readIntValue(d, "int"))
        assertEquals(SafeStore.ReadResult.Present(true), SafeStore.readBooleanValue(d, "int"))
    }

    @Test
    fun `h9 - migration keeps the stored id and the boot and sequence floors`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_START_ID] = "1000001"   // numeric string
        c.prefs.data[PassJournal.KEY_START_MS] = "900"       // numeric string
        c.prefs.data[PassJournal.KEY_BOOT] = "201"           // numeric string
        c.prefs.data[PassJournal.KEY_SEQ] = 55L              // Long raw
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "2"
        c.prefs.disk.putAll(c.prefs.data)
        c.prefs.containsAbsentFromCall = mapOf(
            PassJournal.KEY_START_ID to 2,
            PassJournal.KEY_START_MS to 2,
            PassJournal.KEY_BOOT to 2
        )
        c.prefs.failReadFromCall = mapOf(PassJournal.KEY_SEQ to 2)
        PassJournal.resetProcessForTests()

        val marker = PassJournal.readStart(c)
        assertTrue("the numeric-string START marker is observed present: $marker",
            marker is PassJournal.Read.Present)
        assertEquals(1_000_001L, (marker as PassJournal.Read.Present).value.id)
        assertEquals(900L, marker.value.startedMs)
        assertEquals("the stored total is adopted", 2, PassJournal.state(c).fixCount)

        val started = PassJournal.startPass(c, 5_000L)
        assertTrue("the preserved ordering floor still allocates: $started",
            started is PassJournal.StartResult.Started)
        val id = (started as PassJournal.StartResult.Started).id
        assertTrue("boot=201 still fences the new id: $id", id > 201_000_000L)
        assertTrue("the stored reservation id is never reissued: $id", id != 1_000_001L)
        val cold = cold(c)
        assertEquals("the preserved ordering floor still holds on a cold restart",
            id, PassJournal.state(cold).start?.id)
        assertTrue("the stored id is now retired historical evidence: ${JournalFiles.image(c)}",
            JournalFiles.image(c)!!.lineSequence().any { it.startsWith("retired=") && it.contains("1000001") })
    }

    @Test
    fun `h9 - legacy completion and delivery groups use one snapshot for booleans and ints`() {
        val c = ctx()
        c.prefs.data[EventLog.KEY_FIX_COUNT] = "1"
        c.prefs.data[EventLog.KEY_LAST] = 1_000L
        c.prefs.data[EventLog.KEY_CREDIT_ID] = 1_000_001L
        c.prefs.data[PassJournal.KEY_DONE_ID] = 1_000_001L
        c.prefs.data[PassJournal.KEY_DONE_MS] = 1_000L
        c.prefs.data[PassJournal.KEY_DONE_SOURCE] = "legacy"
        c.prefs.data[PassJournal.KEY_DONE_KIND] = Reporter.Kind.FIXED_VERIFIED.name
        c.prefs.data[PassJournal.KEY_DONE_ACTION] = Reporter.Action.BUMP_AND_ALERT.name
        c.prefs.data[PassJournal.KEY_DONE_TITLE] = "legacy title"
        c.prefs.data[PassJournal.KEY_DONE_BODY] = "legacy body"
        c.prefs.data[PassJournal.KEY_DONE_LINE] = "00:00 legacy"
        c.prefs.data[PassJournal.KEY_DONE_CLASS] = PassJournal.HealthClass.WARNING.name
        c.prefs.data[PassJournal.KEY_DONE_CREDIT] = true
        c.prefs.data[PassJournal.KEY_DELIVERY_ID] = 1_000_001L
        c.prefs.data[PassJournal.KEY_DELIVERY_STATE] = PassJournal.DeliveryState.FAILED.name
        c.prefs.data[PassJournal.KEY_DELIVERY_ATTEMPTS] = 2
        c.prefs.disk.putAll(c.prefs.data)
        c.prefs.failReadFromCall = mapOf(
            PassJournal.KEY_DONE_CREDIT to 2,
            PassJournal.KEY_DELIVERY_ATTEMPTS to 2
        )
        PassJournal.resetProcessForTests()

        val done = PassJournal.readCompletion(c)
        assertTrue("the completion group is adopted: $done", done is PassJournal.Read.Present)
        assertEquals(true, (done as PassJournal.Read.Present).value.credited)
        assertEquals(2, PassJournal.delivery(c).attempts)
        assertEquals(PassJournal.DeliveryState.FAILED, PassJournal.delivery(c).state)
        assertFalse("the adopted provenance is not marked invalid", PassJournal.state(c).legacyInvalid)
    }
}
