package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regressions for the two FileJournal review blockers:
 *  - staged carried pages are hard links, so corrupting several of them in place must restore
 *    every aliased live page (not only the first one) before refusing the commit;
 *  - pagebackup objects are keyed by page sha and must be collected once no retained
 *    generation references them, without deleting backups for live/retained page evidence.
 */
class FileJournalHardLinkBackupRegressionTest : R60AHarness() {

    @Test
    fun `multi-page staged carried corruption restores every aliased live page and refuses`() {
        val c = ctx()
        committed(c)                                 // page carrying #1000001
        val second = 1_000_000_000L                  // another page
        assertTrue(PassJournal.begin(c, second, 5_000L))
        assertTrue("second pass saves",
            PassJournal.finish(c, request(c, second, "second")) is PassJournal.FinishResult.Saved)
        val third = 2_000_000_000L                   // a third page (permitted id space)
        assertTrue(PassJournal.begin(c, third, 5_000L))
        val livePages = JournalFiles.pages(c)
        assertTrue("fixture has at least two carried pages: ${livePages.keys}",
            livePages.size >= 2)
        val before = JournalFiles.snapshot(c)

        var corrupted = 0
        FileJournal.faults.onStagingForTests = { staged ->
            val carried = staged.listFiles().orEmpty()
                .filter { it.name.startsWith("fin_") }
                .filter { f -> livePages.containsKey(f.name.removePrefix("fin_").toIntOrNull()) }
            corrupted = carried.size
            carried.forEach { it.writeText("corrupted-in-place") }
        }
        val result = PassJournal.finish(c, request(c, third, "third"))
        FileJournal.faults.onStagingForTests = null

        assertTrue("the fixture corrupted multiple carried pages", corrupted >= 2)
        assertTrue("corrupted staged pages refuse publication: $result",
            result is PassJournal.FinishResult.Rejected ||
                result is PassJournal.FinishResult.Indeterminate)
        assertEquals("every live page (and its backup) is restored", before, JournalFiles.snapshot(c))

        val cold = cold(c)
        assertEquals("the unchanged live generation still decodes", 2, PassJournal.state(cold).fixCount)
        assertTrue("the live generation still verifies", PassJournal.verifyAllPages(cold))
        assertTrue("the retry saves after restoration",
            PassJournal.finish(cold, request(cold, third, "third")) is PassJournal.FinishResult.Saved)
    }

    @Test
    fun `repeated completions collect obsolete page backups while preserving live evidence`() {
        val c = ctx()
        repeat(32) { index -> committed(c, "repeat-$index") }

        val backupDir = File(JournalFiles.dir(c), "pagebackup")
        val backups = backupDir.listFiles().orEmpty().filter { it.isFile }.map { it.name }.sorted()
        assertTrue("32 completions must not retain 32 backup objects: ${backups.size}",
            backups.size <= 2)

        val restarted = cold(c)
        assertEquals(32, PassJournal.state(restarted).fixCount)
        assertTrue(PassJournal.verifyAllPages(restarted))
        for ((page, payload) in JournalFiles.pages(restarted)) {
            val sha = FileJournal.sha256Hex(payload)
            assertTrue("clean backup for live page $page is retained",
                File(backupDir, sha).isFile)
        }

        committed(restarted, "repeat-next")
        val after = backupDir.listFiles().orEmpty().filter { it.isFile }.size
        assertTrue("backup retention stays bounded after another completion: $after", after <= 2)
        val again = cold(restarted)
        assertEquals(33, PassJournal.state(again).fixCount)
        assertTrue(PassJournal.verifyAllPages(again))
        for ((page, payload) in JournalFiles.pages(again)) {
            val sha = FileJournal.sha256Hex(payload)
            assertTrue("clean backup for live page $page is still retained",
                File(backupDir, sha).isFile)
        }
    }
}
