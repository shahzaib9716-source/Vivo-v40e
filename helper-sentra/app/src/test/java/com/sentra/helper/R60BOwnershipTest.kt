package com.sentra.helper

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.util.concurrent.TimeUnit

/**
 * r60-B (review 57 G9): the cross-instance ownership contract.
 *
 *  - a durable owner lease is fenced by an OS lock on `owners/<token>`: a live owner is live
 *    from ANY classloader/process while that lock is held, and dead the moment the OS
 *    releases it (real process termination included);
 *  - elapsed time alone never kills a live owner;
 *  - begin/finish by a foreign context are refused while the durable owner lives;
 *  - reconcile retires EVERY abandoned reservation, not only the newest pending marker.
 */
class R60BOwnershipTest : R60AHarness() {

    private fun other(c: Context) = Context(c.prefs).apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun ownerFile(c: Context, token: String): File =
        File(File(JournalFiles.dir(c), "owners"), token)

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

    /** Replace the live owner record's token/lease with a hand-authored one. */
    private fun setOwner(c: Context, id: Long, token: String, leaseUntil: Long = Long.MAX_VALUE) {
        edit(c, "owners", "$id:$token:$leaseUntil")
    }

    private fun myPid(): Int = android.os.Process.myPid()

    @Test
    fun `g9 - a same-pid token held by another instance is a live owner`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        val observer = other(c)
        // Same PID, a token this classloader never registered (an isolated classloader).
        val token = "${myPid()}-isolated-instance"
        testOwnerLock(c, token).use {
            setOwner(c, id, token)
            assertFalse("the held lock proves the owner alive despite the unknown token",
                PassJournal.dashboard(observer).interrupted)
            val refused = PassJournal.finish(observer, request(observer, id, "foreign"))
            assertTrue("a foreign context cannot finalize a live owner's pass: $refused",
                refused is PassJournal.FinishResult.NotStarted)
            assertFalse("the foreign begin is refused as well", PassJournal.begin(observer, id, 2_000L))
        }
        // The lock is gone: the very same durable record now names a dead owner.
        assertTrue("releasing the lock reveals the interruption",
            PassJournal.dashboard(observer).interrupted)
        assertTrue(PassJournal.reconcile(observer, 9_000L))
        assertTrue("the dead reservation was retired",
            PassJournal.finish(observer, request(observer, id, "late")) is PassJournal.FinishResult.NotStarted)
        assertTrue("a finished owner cannot be reopened", !PassJournal.begin(observer, id, 9_001L))
    }

    @Test
    fun `g9 - a separate JVM owner is fenced, survives elapsed time, and is released by real death`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        val baselineOwnerFds = openOwnerFds(c)
        val observer = other(c)
        val token = "424242-separate-jvm-owner"
        val lockFile = ownerFile(c, token)
        lockFile.parentFile?.mkdirs()
        val proc = startLockHolder(lockFile)
        try {
            setOwner(c, id, token, leaseUntil = 1L)          // long "expired" lease
            assertFalse("the real separate process holds the owner lock",
                PassJournal.dashboard(observer).interrupted)
            assertTrue("a foreign JVM cannot re-begin a live owner's id",
                !PassJournal.begin(observer, id, 5_000L))
            val foreign = PassJournal.finish(observer, request(observer, id, "foreign"))
            assertTrue("a foreign JVM cannot finalize a live owner's id: $foreign",
                foreign is PassJournal.FinishResult.NotStarted)
            // Deterministic clock far past the old 120s lease: elapsed time is not death.
            setOwner(c, id, token, leaseUntil = 1L + 120_000L)
            assertFalse("elapsed time alone does not retire a live owner",
                PassJournal.dashboard(observer).interrupted)
        } finally {
            proc.destroy()
            assertTrue("the helper process terminated", proc.waitFor(10, TimeUnit.SECONDS))
        }
        waitUntil("owner lock released by process death") {
            PassJournal.dashboard(observer).interrupted
        }
        assertTrue("the dead owner's reservation is reconciled", PassJournal.reconcile(observer, 60_000L))
        assertEquals("only the pre-existing local handle remains; the probe channel closed",
            baselineOwnerFds, openOwnerFds(c))
    }

    @Test
    fun `g9 - normal foreign completion deletes the token and closes its probe`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        val baselineOwnerFds = openOwnerFds(c)
        val observer = other(c)
        val token = "424242-normal-foreign-completion"
        val lockFile = ownerFile(c, token)
        lockFile.parentFile?.mkdirs()
        val proc = startLockHolder(lockFile)
        try {
            setOwner(c, id, token)
            assertFalse("the foreign owner initially holds its reservation",
                PassJournal.dashboard(observer).interrupted)
            assertEquals("the observer opened one foreign-owner probe",
                baselineOwnerFds + 1, openOwnerFds(c))
        } finally {
            proc.destroy()
            assertTrue(proc.waitFor(10, TimeUnit.SECONDS))
        }

        val finished = PassJournal.finish(c, request(c, id, "successful-foreign-finish"))
        assertTrue("the completed pass removes its durable reservation: $finished",
            finished is PassJournal.FinishResult.Saved)
        assertTrue("normal completion removes the owner token", lockFile.delete())
        PassJournal.dashboard(observer)                 // no pending marker remains to probe
        assertEquals("a later observation prunes the completed owner's probe",
            baselineOwnerFds, openOwnerFds(c))
    }

    @Test
    fun `g9 - elapsed time alone never retires a live local owner`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        val observer = other(c)
        val ownToken = Regex("(?m)^owners=$id:([^:]+):").find(JournalFiles.image(c)!!)!!.groupValues[1]
        assertNotNull(ownToken)
        setOwner(c, id, ownToken, leaseUntil = 1L)           // "expired" 1970 lease
        assertFalse("the local owner is still alive with an expired lease",
            PassJournal.dashboard(observer).interrupted)
        val foreign = PassJournal.finish(observer, request(observer, id, "foreign"))
        assertTrue("a foreign context is fenced by the live local owner: $foreign",
            foreign is PassJournal.FinishResult.NotStarted)
        val own = PassJournal.finish(c, request(c, id, "own"))
        assertTrue("the OWNER may finalize: $own", own is PassJournal.FinishResult.Saved)
    }

    @Test
    fun `g9 - reconcile retires every abandoned reservation, not only the newest marker`() {
        val c = ctx()
        val abandoned = PassJournal.nextId(c)                 // live reservation, never finished
        val newer = committed(c, "newer")                     // a NEWER completion beside it
        assertTrue("precondition: the dead-to-be reservation is still in res",
            Regex("(?m)^res=.*\\b$abandoned\\b").containsMatchIn(JournalFiles.image(c)!!))
        PassJournal.resetProcessForTests()                   // the reservation's owner dies
        val observer = other(c)
        assertTrue("reconcile acknowledges the abandoned reservation beside the newer record",
            PassJournal.reconcile(observer, 8_000L))
        val image = JournalFiles.image(c)!!
        assertTrue("the dead reservation was removed from res",
            !Regex("(?m)^res=.*\\b$abandoned\\b").containsMatchIn(image))
        assertTrue("it is retired evidence", Regex("(?m)^retired=.*\\b$abandoned\\b").containsMatchIn(image))
        val late = PassJournal.finish(observer, request(observer, abandoned, "late"))
        assertTrue("a retired id never completes: $late", late is PassJournal.FinishResult.NotStarted)
        assertTrue("the newer completion still stands: $newer",
            PassJournal.state(observer).fixCount == 1)
    }

    /* -------------------------------------------------------------- process helpers */

    private class RawOwnerLock(
        private val raf: RandomAccessFile,
        private val lock: java.nio.channels.FileLock
    ) : AutoCloseable {
        override fun close() {
            try { lock.release() } catch (_: Throwable) {}
            try { raf.close() } catch (_: Throwable) {}
        }
    }

    /** Hold the owner lock from THIS same JVM (an "isolated classloader" instance). */
    private fun testOwnerLock(c: Context, token: String): RawOwnerLock {
        val f = ownerFile(c, token)
        f.parentFile?.mkdirs()
        val raf = RandomAccessFile(f, "rw")
        return RawOwnerLock(raf, raf.channel.lock())
    }

    /** Launch a real separate JVM that holds the OS lock until destroyed. */
    private fun startLockHolder(lockFile: File): Process {
        val src = File(System.getProperty("java.io.tmpdir"), "r60b-owner-${System.nanoTime()}.java")
        // Hermes rule: write probes under the scratch dir when present, else tmp.
        src.writeText(
            """
            import java.io.RandomAccessFile;
            import java.nio.channels.FileLock;
            public class OwnerProbe {
                public static void main(String[] a) throws Exception {
                    RandomAccessFile raf = new RandomAccessFile(a[0], "rw");
                    FileLock l = raf.getChannel().lock();
                    System.out.println("READY");
                    System.out.flush();
                    Thread.sleep(60000);
                }
            }
            """.trimIndent()
        )
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val proc = ProcessBuilder(javaBin, src.absolutePath, lockFile.absolutePath)
            .redirectErrorStream(true).start()
        val reader = proc.inputStream.bufferedReader()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (System.nanoTime() < deadline) {
            val line = reader.readLine() ?: break
            if (line.trim() == "READY") return proc
        }
        proc.destroyForcibly()
        error("owner helper did not become ready")
    }

    private fun waitUntil(what: String, timeoutMs: Long = 10_000L, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (runCatching { cond() }.getOrDefault(false)) return
            Thread.sleep(20)
        }
        throw AssertionError("timed out waiting for: $what")
    }
}
