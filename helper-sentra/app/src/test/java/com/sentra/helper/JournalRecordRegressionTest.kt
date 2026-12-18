package com.sentra.helper

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Local journal regressions. Each context has a private synthetic filesystem. */
class JournalRecordRegressionTest : R60AHarness() {
    @Test
    fun unreadableSnapshotDoesNotTurnAnOldMarkIntoANewVerdict() {
        val c = ctx()
        val id = committed(c)
        Remediation.markUnsavedForTests(id)
        FileJournal.faults.failImageRead = true
        try {
            val unreadable = PassJournal.dashboard(c)
            assertEquals(EventLog.FieldState.UNREADABLE, unreadable.completionState)
            assertFalse(unreadable.unsaved)
            assertFalse(MainActivity.ConsoleDurability.of(unreadable).warnLines(unreadable)
                .any { it.contains("not saved", ignoreCase = true) })
            assertEquals("read errors must not consume evidence", id, Remediation.lastUnsavedPassId)
        } finally {
            FileJournal.faults.failImageRead = false
        }
        assertFalse(PassJournal.dashboard(c).unsaved)
        assertEquals(0L, Remediation.lastUnsavedPassId)
    }

    @Test
    fun duplicateIdsAcrossOldPagesCannotOverwriteEachOther() {
        for (second in listOf("a", "b")) {
            val c = ctx()
            installPredecessor(c, "flat-page-compatible")
            val dir = JournalFiles.dir(c)
            assertEquals("control must be readable", 1, PassJournal.state(c).fixCount)
            val original = File(dir, "fin_0").readText().trimEnd()
            // Id 1 has old modulo page 1 and block page 0. Both are readable layouts.
            val firstPage = "1:" + "a".repeat(16) + "\n" + original
            val secondPage = "1:" + second.repeat(16)
            File(dir, "fin_0").writeText(firstPage)
            File(dir, "fin_1").writeText(secondPage)
            val imageFile = File(dir, "image.v3")
            val manifest = "finPages=0:2:" + FileJournal.sha256Hex(firstPage) +
                ";1:1:" + FileJournal.sha256Hex(secondPage)
            val image = imageFile.readText().replace(Regex("(?m)^finPages=.*$"), manifest)
            imageFile.writeText(image)
            File(dir, "witness.txt").writeText("witness v1\nrev=1\nsha=" + FileJournal.sha256Hex(image))
            val before = JournalFiles.snapshot(c)
            assertNull("ambiguous legacy data must be rejected", PassJournal.state(c).fixCount)
            assertEquals(before, JournalFiles.snapshot(c))
            val refused = PassJournal.startPass(c, 5_000L)
            assertTrue("rejected for duplicate identity", refused is PassJournal.StartResult.Refused &&
                refused.reason.contains("duplicate fin entry"))
            assertEquals(before, JournalFiles.snapshot(c))
        }
    }

    @Test
    fun olderInterruptionIsReportedOnceEvenIfANewerOneWasNotedFirst() {
        val c = ctx()
        val older = PassJournal.nextId(c)
        val newer = PassJournal.nextId(c)
        assertTrue(older > 0L && newer > older)
        val owner = JournalFiles.image(c)!!.lineSequence().single { it.startsWith("owners=") }
            .removePrefix("owners=").split(',').single { it.startsWith("$older:") }
        edit(c, "owners", owner)
        fun interrupted() = PassJournal.dashboard(c).history.count { "INTERRUPTED" in it }
        assertTrue(PassJournal.reconcile(c, 2_000L))
        assertEquals(1, interrupted())
        assertTrue(JournalFiles.image(c)!!.lines().contains("res=$older"))
        assertTrue(JournalFiles.image(c)!!.lines().contains("retired=$newer"))
        PassJournal.resetProcessForTests()
        assertTrue(PassJournal.reconcile(c, 3_000L))
        assertEquals(2, interrupted())
        val image = JournalFiles.image(c)!!
        assertTrue(image.lines().contains("retired=$older,$newer"))
        assertTrue(image.lines().contains("res="))
        assertTrue(image.lines().contains("noted=$newer"))
        assertTrue(PassJournal.reconcile(c, 4_000L))
        assertEquals(2, interrupted())
        assertEquals(image, JournalFiles.image(c))
    }
}
