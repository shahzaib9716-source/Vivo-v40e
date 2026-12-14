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

    @Test
    fun `unreadable history is not overwritten blindly but is reported as not surviving`() {
        val c = ctx()
        c.prefs.data[logKey] = RingLog.encode(listOf("prior FIXED"))
        c.prefs.failNextReadOnce = true

        val returned = EventLog.push(c, "new pass")

        // the new entry IS durable (a pass may be force-stopped right after)...
        assertTrue(EventLog.list(c).single().contains("new pass"))
        // ...but the caller must not believe the prior history survived being read.
        assertTrue("an unreadable prior must not be reported as a preserved history",
            returned.isEmpty())
    }

    @Test
    fun `readable history push still returns the whole durable list`() {
        val c = ctx()
        c.prefs.data[logKey] = RingLog.encode(listOf("prior FIXED"))
        val returned = EventLog.push(c, "new pass")
        assertEquals(2, returned.size)
        assertTrue(returned.first().contains("new pass"))
    }
}
