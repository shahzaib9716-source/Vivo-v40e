package com.sentra.helper

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * r61-C (review 58 H8): reservation ownership is a per-reservation handle, indeterminate
 * START/release outcomes are reconciled before returning, same-owner begin is idempotent and
 * completed reservations close their owner resources.
 */
class R61CReservationOwnershipTest : R60AHarness() {

    private fun other(c: Context) = Context(c.prefs).apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun ownerFiles(c: Context): List<File> =
        File(JournalFiles.dir(c), "owners").listFiles()?.toList() ?: emptyList()

    private fun openOwnerFds(c: Context): Int {
        val owners = File(JournalFiles.dir(c), "owners").canonicalPath
        val fds = File("/proc/self/fd").listFiles() ?: return 0
        return fds.count { fd ->
            try {
                java.nio.file.Files.readSymbolicLink(fd.toPath()).toString().startsWith(owners)
            } catch (_: Throwable) {
                false
            }
        }
    }

    private fun ownerToken(c: Context, id: Long): String {
        val owners = JournalFiles.image(c)!!.lineSequence()
            .single { it.startsWith("owners=") }.removePrefix("owners=")
        return owners.split(',').single { it.startsWith("$id:") }.split(':')[1]
    }

    private fun resLine(c: Context): String =
        JournalFiles.image(c)!!.lineSequence().single { it.startsWith("res=") }

    @Test
    fun `h8 - indeterminate START reconciles by proposed id and strands nothing`() {
        val c = ctx()
        FileJournal.faults.failParentDirFsyncOnce = true
        val started = PassJournal.startPass(c, 1_000L)
        FileJournal.faults.failParentDirFsyncOnce = false
        assertTrue("an unconfirmed START is not reported as started: $started",
            started is PassJournal.StartResult.Refused)
        assertFalse("no live START remains behind an unstarted result",
            PassJournal.dashboard(c).inFlight)
        assertTrue(PassJournal.reconcile(c, Long.MAX_VALUE))
        assertTrue("the abandoned id is no longer an active reservation: ${resLine(c)}",
            !resLine(c).contains("1000001"))
        assertTrue("the uncertain id is retained as historical evidence: ${JournalFiles.image(c)}",
            JournalFiles.image(c)!!.lineSequence().any { it.startsWith("retired=") && it.contains("1000001") })
        assertEquals("no owner lock survives the abandoned START", 0, ownerFiles(c).size)

        val next = PassJournal.startPass(c, 2_000L)
        assertTrue("a later START succeeds cleanly: $next", next is PassJournal.StartResult.Started)
        assertEquals(1_000_002L, (next as PassJournal.StartResult.Started).id)
        assertEquals("res=${next.id}", resLine(c))
        assertEquals("only the new reservation owns a lock", 1, ownerFiles(c).size)
        assertTrue(PassJournal.finish(c, request(c, next.id, "after-indeterminate")) is
            PassJournal.FinishResult.Saved)
        assertEquals(0, ownerFiles(c).size)
    }

    @Test
    fun `h8 - unverified START cleanup still leaves the owner dead and reconcilable`() {
        val c = ctx()
        FileJournal.faults.failVerifyFromCommit = 1
        val started = PassJournal.startPass(c, 1_000L)
        FileJournal.faults.failVerifyFromCommit = Int.MAX_VALUE
        assertTrue(started is PassJournal.StartResult.Refused)
        assertFalse(PassJournal.dashboard(c).inFlight)
        assertEquals("the owner handle was closed even when the cleanup commit failed",
            0, ownerFiles(c).size)
        assertTrue(PassJournal.reconcile(c, Long.MAX_VALUE))
        assertTrue(!resLine(c).contains("1000001"))
        val next = PassJournal.startPass(c, 2_000L)
        assertTrue(next is PassJournal.StartResult.Started)
        assertEquals(1_000_002L, (next as PassJournal.StartResult.Started).id)
        assertEquals("res=${next.id}", resLine(c))
    }

    @Test
    fun `h8 - a rejected release clears inFlight and retries safely`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        JournalFiles.rejectNextCommit()
        assertFalse("the failed release is reported honestly", PassJournal.releaseOwnership(c, id))
        JournalFiles.allowCommits()
        assertFalse("no live owner remains after the release attempt", PassJournal.dashboard(c).inFlight)
        assertEquals("the owner handle was closed even when the release commit was rejected",
            0, ownerFiles(c).size)

        assertTrue("the retry completes the release", PassJournal.releaseOwnership(c, id))
        assertEquals(0, ownerFiles(c).size)
        assertTrue("a repeated release is an idempotent success", PassJournal.releaseOwnership(c, id))
        assertTrue(PassJournal.reconcile(c, Long.MAX_VALUE))
        assertTrue(!resLine(c).contains(id.toString()) || resLine(c) == "res=")
    }

    @Test
    fun `h8 - a session lock failure still closes the owner before reconciliation`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        FileJournal.faults.failLockOnce = true

        PassJournal.clearInFlight(c, id)

        assertFalse("inFlight is cleared even when the session lock fails",
            PassJournal.dashboard(c).inFlight)
        assertEquals("the owner handle closes before the session is acquired",
            0, ownerFiles(c).size)
        assertTrue(PassJournal.reconcile(c, Long.MAX_VALUE))
        val next = PassJournal.startPass(c, 2_000L)
        assertTrue(next is PassJournal.StartResult.Started)
        assertEquals("res=${(next as PassJournal.StartResult.Started).id}", resLine(c))
    }

    @Test
    fun `h8 - a transient filesDir failure still closes the reservation owner`() {
        val base = ctx()
        val c = object : Context(base.prefs) {
            var failDirectory = false
            override val filesDir: File
                get() {
                    if (failDirectory) {
                        failDirectory = false
                        throw RuntimeException("temporary filesDir failure")
                    }
                    return super.filesDir
                }
        }
        c.grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
        val id = PassJournal.nextId(c)
        c.failDirectory = true

        PassJournal.clearInFlight(c, id)

        assertEquals("a directory lookup failure does not retain the live owner",
            0, ownerFiles(base).size)
        assertTrue(PassJournal.reconcile(base, Long.MAX_VALUE))
        val next = PassJournal.startPass(base, 2_000L)
        assertTrue(next is PassJournal.StartResult.Started)
        assertEquals("res=${(next as PassJournal.StartResult.Started).id}", resLine(base))
    }

    @Test
    fun `h8 - same owner begin is an idempotent no-op`() {
        val c = ctx()
        val started = PassJournal.startPass(c, 1_000L) as PassJournal.StartResult.Started
        val before = JournalFiles.snapshot(c)

        assertTrue(PassJournal.begin(c, started.id, 2_000L))
        assertEquals("the active START timestamp was not rewritten", before, JournalFiles.snapshot(c))
        val marker = PassJournal.readStart(c)
        assertTrue(marker is PassJournal.Read.Present)
        assertEquals(1_000L, (marker as PassJournal.Read.Present).value.startedMs)
        assertTrue(PassJournal.finish(c, request(c, started.id, "idempotent")) is
            PassJournal.FinishResult.Saved)
    }

    @Test
    fun `h8 - closing one reservation handle leaves other live reservations fenced`() {
        val c = ctx()
        val first = (PassJournal.startPass(c, 1_000L) as PassJournal.StartResult.Started).id
        val second = (PassJournal.startPass(c, 2_000L) as PassJournal.StartResult.Started).id
        assertNotEquals("each reservation gets its own handle", ownerToken(c, first), ownerToken(c, second))
        assertEquals(2, ownerFiles(c).size)

        assertTrue(PassJournal.finish(c, request(c, first, "first")) is PassJournal.FinishResult.Saved)
        assertEquals("only the finished reservation's owner resource is closed", 1, ownerFiles(c).size)
        assertTrue(File(File(JournalFiles.dir(c), "owners"), ownerToken(c, second)).isFile)

        val foreign = other(c)
        val fenced = PassJournal.finish(foreign, request(foreign, second, "foreign"))
        assertTrue("the second reservation is still owned by its live owner: $fenced",
            fenced is PassJournal.FinishResult.NotStarted)
        assertTrue(PassJournal.finish(c, request(c, second, "second")) is PassJournal.FinishResult.Saved)
        assertEquals(0, ownerFiles(c).size)
        assertEquals("no descriptor stays open after both reservations conclude", 0, openOwnerFds(c))
    }

    @Test
    fun `h8 - thirty one completed contexts leave no owner descriptors or files`() {
        val base = ctx()
        repeat(31) { i ->
            val c = Context(base.prefs).apply {
                grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
            }
            val started = PassJournal.startPass(c, 1_000L + i)
            assertTrue(started is PassJournal.StartResult.Started)
            val id = (started as PassJournal.StartResult.Started).id
            assertTrue(PassJournal.finish(c, request(c, id, "ctx-$i")) is PassJournal.FinishResult.Saved)
        }
        assertEquals("completed contexts keep no owner files", 0, ownerFiles(base).size)
        assertEquals("completed contexts keep no owner descriptors", 0, openOwnerFds(base))
        assertEquals(31, PassJournal.state(base).fixCount)
    }
}
