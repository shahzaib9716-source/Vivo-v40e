package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * REVIEW 46 item 3: the `\u0000MISSING` sentinel conflated "absent" with "read failed", so a
 * transient failure (or a wrong-typed / invalid value) reset a stored counter 17 → 1, wrapped at
 * Int.MAX_VALUE, and let EventLog.push replace a whole history it could not read.
 *
 * The explicit storage read result must keep the three cases APART all the way to the consumers.
 */
class SafeStoreReadTest {

    private fun ctx() = android.content.Context()

    private val countKey = "enforcement_fix_count"
    private val logKey = "enforcement_log"

    @Test
    fun `read result separates present, absent and unreadable`() {
        val c = ctx()
        c.prefs.data[countKey] = "17"
        assertEquals(SafeStore.ReadResult.Present("17"), SafeStore.readStringValue(c, countKey))

        assertEquals(SafeStore.ReadResult.Absent, SafeStore.readStringValue(c, "never_written"))

        c.prefs.failNextReadOnce = true
        assertEquals(SafeStore.ReadResult.Unreadable, SafeStore.readStringValue(c, countKey))
    }

    @Test
    fun `wrong typed value is unreadable, not absent`() {
        val c = ctx()
        c.prefs.data[countKey] = 17 // an Integer where String is written
        assertEquals(SafeStore.ReadResult.Unreadable, SafeStore.readStringValue(c, countKey))
    }

    @Test
    fun `one shot read failure cannot turn a stored 17 into 1`() {
        val c = ctx()
        c.prefs.data[countKey] = "17"
        c.prefs.failNextReadOnce = true

        assertEquals("a failed bump must refuse the write", 0, EventLog.bumpFixCount(c))
        assertEquals(0, c.prefs.writes)
        assertEquals("17", c.prefs.data[countKey])
        assertEquals(17, EventLog.fixCount(c))
    }

    @Test
    fun `wrong typed counter is not silently reset`() {
        val c = ctx()
        c.prefs.data[countKey] = 17

        assertEquals(0, EventLog.bumpFixCount(c))
        assertEquals(0, c.prefs.writes)
        assertEquals(17, c.prefs.data[countKey])
    }

    @Test
    fun `negative counter is invalid and is not reset`() {
        val c = ctx()
        c.prefs.data[countKey] = "-3"

        assertEquals(0, EventLog.bumpFixCount(c))
        assertEquals(0, c.prefs.writes)
        assertEquals("-3", c.prefs.data[countKey])
    }

    @Test
    fun `Int MAX_VALUE does not wrap`() {
        val c = ctx()
        c.prefs.data[countKey] = Int.MAX_VALUE.toString()

        assertEquals(Int.MAX_VALUE, EventLog.bumpFixCount(c))
        assertEquals(0, c.prefs.writes)
        assertEquals(Int.MAX_VALUE.toString(), c.prefs.data[countKey])
    }

    @Test
    fun `readable absent counter is a genuine first fix`() {
        val c = ctx()
        assertEquals(1, EventLog.bumpFixCount(c))
        assertEquals("1", c.prefs.data[countKey])
    }

    @Test
    fun `readable valid counter increments`() {
        val c = ctx()
        c.prefs.data[countKey] = "17"
        assertEquals(18, EventLog.bumpFixCount(c))
        assertEquals("18", c.prefs.data[countKey])
    }

    /**
     * REVIEW 47 item 1: an unreadable prior must not be REPLACED. The old push committed
     * [new] over [second, first] and merely returned emptyList — the two earlier passes were
     * gone. Now there is no commit at all: return before writing, caller-visible result stays
     * empty (unchanged contract), and the stored encoded history PLUS the key's write count
     * are untouched.
     */
    @Test
    fun `unreadable prior push does not overwrite the stored history`() {
        val c = ctx()
        val stored = RingLog.encode(listOf("second", "first"))
        c.prefs.data[logKey] = stored
        c.prefs.failNextReadOnce = true

        val returned = EventLog.push(c, "new pass")

        assertEquals("caller-visible result stays empty for an unproven read", emptyList<String>(), returned)
        assertEquals("the stored history must be untouched", stored, c.prefs.data[logKey])
        assertEquals("no commit may happen after an unreadable prior", 0, c.prefs.writes)
        assertEquals(listOf("second", "first"), EventLog.list(c))
    }

    @Test
    fun `readable history push still returns the whole durable list`() {
        val c = ctx()
        c.prefs.data[logKey] = RingLog.encode(listOf("prior FIXED"))
        val returned = EventLog.push(c, "new pass")
        assertEquals(2, returned.size)
        assertTrue(returned.first().contains("new pass"))
        assertEquals(1, c.prefs.writes)
    }

    // ------------------------------------------------------------------ review 47 item F

    @Test
    fun `legacy text timestamp still parses on a type mismatch`() {
        val c = ctx()
        c.prefs.data["enforcement_last_run_ms"] = "1234567"

        assertEquals(SafeStore.ReadResult.Present(1234567L),
            SafeStore.readLongValue(c, "enforcement_last_run_ms"))
    }

    /**
     * The legacy String fallback must fire on a TYPE MISMATCH only. A genuine storage fault
     * during the read stays Unreadable — the old code re-read as text on every Throwable and
     * turned a transient fault into a confident value from the shadow read.
     */
    @Test
    fun `storage fault during a long read stays unreadable even with a parseable legacy value`() {
        val c = ctx()
        c.prefs.data["enforcement_last_run_ms"] = "1234567" // would parse if the fallback ran
        c.prefs.failNextReadOnce = true

        assertEquals(SafeStore.ReadResult.Unreadable,
            SafeStore.readLongValue(c, "enforcement_last_run_ms"))
    }

    @Test
    fun `wrong typed long is unreadable, not absent`() {
        val c = ctx()
        c.prefs.data["enforcement_last_run_ms"] = 17 // an Integer where a Long is written

        assertEquals(SafeStore.ReadResult.Unreadable,
            SafeStore.readLongValue(c, "enforcement_last_run_ms"))
    }

    @Test
    fun `present null snapshot member is unreadable, not absent`() {
        val c = ctx()
        val key = "present_null"
        @Suppress("UNCHECKED_CAST")
        (c.prefs.data as MutableMap<String, Any?>)[key] = null

        val snap = SafeStore.readPrefSnapshot(c, SafeStore.FILE)
        assertTrue("the snapshot must be readable: $snap", snap is SafeStore.ReadResult.Present)
        val value = (snap as SafeStore.ReadResult.Present).value
        assertTrue("a present-null key is contained", value.contains(key))
        assertEquals(SafeStore.ReadResult.Unreadable, value.string(key))
        assertEquals(SafeStore.ReadResult.Unreadable, value.long(key))
        assertEquals(SafeStore.ReadResult.Unreadable, value.int(key))
        assertEquals(SafeStore.ReadResult.Unreadable, value.boolean(key))
        assertEquals(SafeStore.ReadResult.Unreadable, SafeStore.readStringValue(c, key))
        assertEquals(SafeStore.ReadResult.Unreadable, SafeStore.readLongValue(c, key))
        assertEquals(SafeStore.ReadResult.Unreadable, SafeStore.readIntValue(c, key))
        assertEquals(SafeStore.ReadResult.Unreadable, SafeStore.readBooleanValue(c, key))
    }
}
