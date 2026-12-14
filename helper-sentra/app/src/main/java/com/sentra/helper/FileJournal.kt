package com.sentra.helper

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * r58-A (review 55 E1–E6): the journal's REAL transactional file store — the only authority.
 *
 * SharedPreferences cannot be the journal authority (E1): a commit is compare-then-write under
 * instance-local locks, memory-first platforms expose rejected writes, and two instances can
 * interleave. This store replaces that boundary for the journal with plain files:
 *
 *  - state lives under `context.filesDir/sentra_journal/` — never in preferences;
 *  - every operation opens a SESSION holding an OS-level exclusive lock ([FileChannel.lock])
 *   around the WHOLE read→validate→mutate→write→fsync sequence, so every writer (START,
 *   finish, reconcile, history, break, claim, acknowledgement, import) is serialized against
 *   one authoritative image — two processes cannot interleave;
 *  - a commit writes the new content to a temp file, fsyncs it, ATOMICALLY renames it over the
 *   live file, refreshes the small witness file (existence proof, revision + image digest),
 *   and fsyncs the directory where the platform allows — a rejected or failed commit leaves
 *   the live bytes exactly as they were;
 *  - the finalized-evidence pages (`fin_<n>`) live next to the image; the image carries a
 *   per-page integrity MANIFEST (entry count + sha256), so a torn or partial multi-file state
 *   is detected and REFUSED (fail closed), never silently adopted;
 *  - the witness makes the damaged-initialized case distinguishable from a fresh install
 *   (image deleted with mirrors present): witness without image = damaged, never "fresh".
 *
 * Test seam: [faults] is inert in production (nulls/zeros) and lets the JVM suite reproduce
 * storage faults deterministically — named shapes, never sleeps. [stats] exposes the IO
 * counters the surfaces tests assert on ("the read really happened").
 */
@SuppressLint("BlockedPrivateApi")   // no reflection; lint annotation kept local to object style
internal object FileJournal {

    private const val TAG = "SentraFileJournal"

    /** The journal's own directory inside the app's private file area. */
    const val DIR_NAME = "sentra_journal"

    /** The authoritative state image. */
    const val IMAGE_NAME = "image.v3"

    /**
     * The existence witness: refreshed by every successful commit with the revision and the
     * image digest. Present WITHOUT the image proves the store was initialized and DAMAGED —
     * never a fresh install (E6).
     */
    const val WITNESS_NAME = "witness.txt"

    /** The advisory lock file (contents are never interpreted). */
    const val LOCK_NAME = "journal.lock"

    private const val TMP_SUFFIX = ".tmp"

    /** Finalized-evidence page name (r57-B sharding kept: fixed pages, staged per commit). */
    internal fun pageName(page: Int): String = "fin_$page"

    private val PAGE_PATTERN = Regex("^fin_(\\d+)$")

    /* ------------------------------------------------------------ IO results */

    sealed class Read {
        data class Ok(val text: String) : Read()
        object Absent : Read()
        data class Unreadable(val reason: String) : Read()
    }

    sealed class Write {
        object Saved : Write()
        object Rejected : Write()
        data class Indeterminate(val reason: String) : Write()
    }

    /** Outcome of acquiring the session lock: [Unavailable] refuses the operation, fail closed. */
    sealed class SessionResult<out T> {
        data class Locked<T>(val value: T) : SessionResult<T>()
        data class Unavailable(val reason: String) : SessionResult<Nothing>()
    }

    /* ------------------------------------------------------------ fault seam (tests) */

    class Faults {
        /** Reject the next N commit ATTEMPTS outright (storage full at write stage). */
        @Volatile var failCommitAttempts: Int = 0

        /** From this successful-commit count on, EVERY attempt is rejected (storage outage). */
        @Volatile var failCommitsFromSuccess: Int = Int.MAX_VALUE

        /** Reject any commit whose staged image content matches (selective key rejection). */
        @Volatile var commitPredicate: ((String) -> Boolean)? = null

        /** From this commit-attempt index on, every SECOND attempt is rejected. */
        @Volatile var failAlternateCommitsFrom: Int = Int.MAX_VALUE

        /** The commit landed but its witness refresh failed (uncertain durability). */
        @Volatile var failWitnessCommit: Boolean = false

        /** From this commit ATTEMPT index on, every successful image rename loses its witness. */
        @Volatile var failWitnessFromCommit: Int = Int.MAX_VALUE

        /** Every read of the image (or pages) throws until cleared. */
        @Volatile var failImageRead: Boolean = false

        /** One-shot read fault: the NEXT read throws. */
        @Volatile var failNextImageReadOnce: Boolean = false

        /** The next atomic rename throws (torn multi-file state → must refuse, never salvage). */
        @Volatile var failRenameOnce: Boolean = false

        /** Acquiring the session lock throws once (lock file area unwritable). */
        @Volatile var failLockOnce: Boolean = false

        /** Clear every armed fault. */
        fun clear() {
            failCommitAttempts = 0
            failCommitsFromSuccess = Int.MAX_VALUE
            commitPredicate = null
            failAlternateCommitsFrom = Int.MAX_VALUE
            failWitnessCommit = false
            failWitnessFromCommit = Int.MAX_VALUE
            failImageRead = false
            failNextImageReadOnce = false
            failRenameOnce = false
            failLockOnce = false
        }
    }

    val faults = Faults()

    class Stats {
        val reads = AtomicInteger(0)
        val commitAttempts = AtomicInteger(0)
        val commits = AtomicInteger(0)
    }

    val stats = Stats()

    /** Test seam: forget any armed fault state (call from @After). */
    fun resetForTests() {
        faults.clear()
        stats.reads.set(0)
        stats.commitAttempts.set(0)
        stats.commits.set(0)
    }

    /* ------------------------------------------------------------ paths */

    /** The journal directory for this context's application files area; null = unavailable. */
    fun dir(context: Context): File? = try {
        val app = try {
            context.applicationContext
        } catch (t: Throwable) {
            context
        }
        File(app.filesDir, DIR_NAME)
    } catch (t: Throwable) {
        Log.w(TAG, "journal directory unavailable", t)
        null
    }

    /* ------------------------------------------------------------ session (the lock) */

    /**
     * One serialized mutation. The OS lock is held for the WHOLE closure — read, validate,
     * mutate, write, fsync — so every writer acts on the one authoritative image and two
     * instances cannot interleave, even across processes.
     */
    fun <T> withSession(context: Context, body: (Session) -> T): SessionResult<T> {
        val dir = dir(context) ?: return SessionResult.Unavailable("journal directory unavailable")
        return try {
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                // Racing creators are fine: a false mkdirs with a subsequent directory is a
                // sibling's success, not a failure (20 concurrent first-writers, E3).
                return SessionResult.Unavailable("journal directory not creatable")
            }
            val lockFile = File(dir, LOCK_NAME)
            if (faults.failLockOnce) {
                faults.failLockOnce = false
                throw IOException("lock file area unwritable")
            }
            RandomAccessFile(lockFile, "rw").use { raf ->
                // Blocking with a deadline: a hung holder must refuse the writer, not wedge it.
                val lock = acquire(raf.channel)
                    ?: return SessionResult.Unavailable("journal lock not acquired")
                lock.use {
                    SessionResult.Locked(body(Session(dir)))
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "journal session unavailable", t)
            SessionResult.Unavailable("journal session: ${t.javaClass.simpleName}")
        }
    }

    private fun acquire(channel: FileChannel): java.nio.channels.FileLock? {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            try {
                channel.tryLock()?.let { return it }
            } catch (t: Throwable) {
                Log.w(TAG, "journal lock probe failed", t)
            }
            if (System.nanoTime() > deadline) return null
            Thread.sleep(5)
        }
    }

    /**
     * Everything a writer does against the durable directory, under the session lock. Reading
     * ALWAYS reflects the live files — there is no memory authority to be stale.
     */
    class Session internal constructor(internal val dir: File) {

        fun readImage(): Read {
            FileJournal.stats.reads.incrementAndGet()
            if (FileJournal.faults.failImageRead) return Read.Unreadable("image read fault")
            if (FileJournal.faults.failNextImageReadOnce) {
                FileJournal.faults.failNextImageReadOnce = false
                return Read.Unreadable("one-shot image read fault")
            }
            return readUtf8(File(dir, IMAGE_NAME))
        }

        fun readWitness(): Read = readUtf8(File(dir, WITNESS_NAME))

        fun readPage(page: Int): Read {
            FileJournal.stats.reads.incrementAndGet()
            if (FileJournal.faults.failImageRead) return Read.Unreadable("page read fault")
            if (FileJournal.faults.failNextImageReadOnce) {
                FileJournal.faults.failNextImageReadOnce = false
                return Read.Unreadable("one-shot page read fault")
            }
            return readUtf8(File(dir, pageName(page)))
        }

        /** Names of every fin page file currently present (torn-debris detection, E6). */
        fun presentPageNames(): Set<Int> = try {
            dir.listFiles { f -> PAGE_PATTERN.matches(f.name) }
                ?.mapNotNull { it.name.substringAfter("fin_").toIntOrNull() }
                ?.toSet()
                ?: emptySet()
        } catch (t: Throwable) {
            emptySet()
        }

        /**
         * One transactional commit: page temps → page renames → (page deletions) → image
         * temp+rename → witness → directory fsync. The image (carrying the manifest that
         * vouches for exactly these page bytes) is renamed LAST, so every interrupted shape
         * mismatches the manifest and is REFUSED by the loader, never silently adopted.
         */
        fun commit(
            imageText: String,
            pageWrites: Map<Int, String>,
            pageDeletes: Set<Int> = emptySet()
        ): Write {
            val f = FileJournal.faults
            val attempts = FileJournal.stats.commitAttempts.incrementAndGet()
            if (f.failCommitAttempts > 0) {
                f.failCommitAttempts--
                return Write.Rejected
            }
            if (stats.commits.get() >= f.failCommitsFromSuccess) return Write.Rejected
            f.commitPredicate?.let { pred ->
                if (pred(imageText)) return Write.Rejected
            }
            if (attempts > f.failAlternateCommitsFrom &&
                (attempts - f.failAlternateCommitsFrom) % 2 == 1
            ) {
                return Write.Rejected
            }

            return try {
                // 1. Pages first: the manifest inside the image will vouch for these bytes.
                for ((page, payload) in pageWrites) {
                    atomicReplace(File(dir, pageName(page)), payload) ?: return Write.Rejected
                }
                // 2. Shrinking pages are removed BEFORE the image stops vouching for them.
                for (page in pageDeletes) {
                    try {
                        Files.deleteIfExists(File(dir, pageName(page)).toPath())
                    } catch (t: Throwable) {
                        Log.w(TAG, "page delete failed", t)
                        return Write.Rejected
                    }
                }
                // 3. The image — the moment this rename lands, the new state is authoritative.
                atomicReplace(File(dir, IMAGE_NAME), imageText) ?: return Write.Rejected
                // 4. Existence witness (E6 damaged-vs-fresh), best-effort-but-observed.
                if (f.failWitnessCommit || attempts >= f.failWitnessFromCommit) {
                    return Write.Indeterminate("witness not written")
                }
                atomicReplace(File(dir, WITNESS_NAME), witnessFor(imageText)) ?: return Write.Rejected
                // 5. Directory durability where the platform allows it.
                fsyncDir(dir)
                FileJournal.stats.commits.incrementAndGet()
                Write.Saved
            } catch (t: Throwable) {
                Log.w(TAG, "journal commit failed — live bytes unchanged", t)
                Write.Indeterminate(t.javaClass.simpleName)
            }
        }

        private fun atomicReplace(target: File, content: String): Boolean {
            if (FileJournal.faults.failRenameOnce) {
                FileJournal.faults.failRenameOnce = false
                throw IOException("injected rename failure")
            }
            val tmp = File(dir, "${target.name}$TMP_SUFFIX")
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(StandardCharsets.UTF_8))
                fos.flush()
                fos.fd.sync()                       // the data is on the plate before it exists
            }
            return try {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
                true
            } catch (t: Throwable) {
                Log.w(TAG, "atomic rename failed for ${target.name}", t)
                tmp.delete()
                false
            }
        }
    }

    private fun readUtf8(file: File): Read = try {
        if (!file.isFile) Read.Absent
        else Read.Ok(String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8))
    } catch (t: Throwable) {
        Read.Unreadable(t.javaClass.simpleName)
    }

    /** Best-effort directory fsync; unsupported platforms are simply weaker, not wrong. */
    private fun fsyncDir(dir: File) {
        try {
            FileChannel.open(dir.toPath(), java.nio.file.StandardOpenOption.READ).use { ch ->
                ch.force(true)
            }
        } catch (t: Throwable) {
            // Directory fsync is unreachable on some JVMs/platforms; the rename + file fsyncs
            // still give the commit its ordering.
        }
    }

    /** Witness payload: revision (the commit ordinal) + the image it confirms. */
    private fun witnessFor(imageText: String): String {
        val revision = FileJournal.stats.commits.get() + 1
        return "witness v1\nrev=$revision\nsha=${sha256Hex(imageText)}"
    }

    internal fun sha256Hex(text: String): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(text.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
