package com.sentra.helper

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class R60BWorkBudgetTest : R60AHarness() {
    @Test
    fun eachWrittenPageCountsOnceInUtf8Bytes() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        val entry = request(c, id, "café")
        PassJournal.Work.resetForTests()
        assertTrue(PassJournal.finish(c, entry) is PassJournal.FinishResult.Saved)
        val files = JournalFiles.live(c).listFiles()!!.filter { it.isFile }
        assertTrue(files.any { it.name.startsWith("fin_") })
        assertEquals(files.sumOf { it.length() }, PassJournal.Work.bytesWritten.get())
    }

    @Test
    fun fullScanVerifiesOldPagesWithoutMakingEveryDashboardReadScanHistory() {
        val c = ctx()
        val first = committed(c, "first")
        val last = first + PassJournal.FIN_PAGE_MAX
        assertTrue(PassJournal.begin(c, last, 2_000L))
        assertTrue(PassJournal.finish(c, request(c, last, "last")) is PassJournal.FinishResult.Saved)
        val pageCount = JournalFiles.pages(c).size
        assertEquals(2, pageCount)
        PassJournal.Work.resetForTests()
        assertEquals(last, PassJournal.dashboard(c).completed?.id)
        assertEquals(1L, PassJournal.Work.pagesLoaded.get())
        PassJournal.Work.resetForTests()
        assertTrue(PassJournal.verifyAllPages(c))
        assertEquals(pageCount.toLong(), PassJournal.Work.pagesLoaded.get())

        val oldPage = File(JournalFiles.live(c), PassJournal.finPageName(PassJournal.finShardOf(first)))
        val valid = oldPage.readText()
        oldPage.writeText(valid.dropLast(1) + if (valid.last() == '0') "1" else "0")
        val damaged = JournalFiles.snapshot(c)
        assertEquals(last, PassJournal.dashboard(c).completed?.id)
        assertFalse("the unread page must still fail a full scan", PassJournal.verifyAllPages(c))
        assertEquals(PassJournal.StoredReconcile.Unavailable,
            PassJournal.reconcileRecorded(c, first, request(c, first, "first").report))
        Remediation.markUnsavedForTests(first)
        val dash = PassJournal.dashboard(c)
        assertEquals(EventLog.FieldState.UNREADABLE, dash.completionState)
        assertFalse(dash.unsaved)
        assertEquals(damaged, JournalFiles.snapshot(c))
        oldPage.writeText(valid)
        assertTrue(PassJournal.verifyAllPages(c))
        assertFalse(PassJournal.dashboard(c).unsaved)
        assertEquals(0L, Remediation.lastUnsavedPassId)
    }
}
