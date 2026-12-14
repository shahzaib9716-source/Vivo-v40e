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
 * r58-A (review 55 E1–E6) / r59-A (review 56 F1/F2): the journal's REAL transactional file
 * store — the only authority.
 *
 * SharedPreferences cannot be the journal authority (E1): a commit is compare-then-write under
 * instance-local locks, memory-first platforms expose rejected writes, and two instances can
 * interleave. This store replaces that boundary for the journal with plain files:
 *
 *  - state lives under `context.filesDir/sentra_journal/` — never in preferences;
 *  - every operation opens a SESSION holding an OS-level exclusive lock ([FileChannel.lock])
 *    around the WHOLE read→validate→mutate→write→fsync sequence, so every writer (START,
 *    finish, reconcile, history, break, claim, acknowledgement, import) is serialized against
 *    one authoritative generation — two processes cannot interleave;
 *  - (F1) a commit is a GENERATION, not a pile of independent renames: the whole new
 *    generation (image + every changed page + a witness carrying the durable generation
 *    number and the full integrity of the generation) is written and fsynced inside a
 *    `gen_<n>.staging` directory, then ONE authoritative rename publishes it as `gen_<n>`.
 *    The previous generation — every page it references included — stays untouched and
 *    readable until that switch is durable, so an interruption at ANY stage leaves either the
 *    complete new generation or the complete old one; obsolete generations are deleted only
 *    afterwards, best-effort;
 *  - (F2) the witness is VERIFIED on load, never just written: it names the generation, the
 *    image digest and `sha256:length` of every page, so a swapped image, a torn witness or a
 *    foreign page is refused instead of accepted beside each other. The generation number
 *    comes from the directory listing, so it survives a process restart (the old revision was
 *    a process-local counter);
 *  - a failed publish (rename refused / threw) is never reported as success: the caller sees
 *    [Write.Indeterminate] and the previous generation stays authoritative.
 *
 * Upgrade compat: a store written by the pre-r59 single-image layout (image + pages + witness
 * directly in the journal directory) is read as generation 0 and superseded by the first
 * commit, which publishes generation 1 and then deletes the flat files.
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

    /** The authoritative state image inside ONE generation. */
    const val IMAGE_NAME = "image.v3"

    /**
     * The generation witness: existence proof AND integrity of exactly one generation (the
     * generation number, the image digest, every page digest and the witness' own checksum).
     * Present WITHOUT the image proves the store was initialized and DAMAGED — never a fresh
     * install (E6).
     */
    const val WITNESS_NAME = "witness.txt"

    /** The advisory lock file (contents are never interpreted). */
    const val LOCK_NAME = "journal.lock"

    /** Generation directory prefix. A directory only counts once it lost its `.staging` suffix. */
    const val GEN_PREFIX = "gen_"

    private const val STAGING_SUFFIX = ".staging"
    private const val TMP_SUFFIX = ".tmp"

    /** How many generations are kept after a successful switch (the live one and its parent). */
    private const val GEN_KEEP = 2

    /** Finalized-evidence page name (r57-B sharding kept: fixed pages, linked per generation). */
    internal fun pageName(page: Int): String = "fin_$page"

    internal fun generationName(generation: Long): String = "$GEN_PREFIX$generation"

    private val PAGE_PATTERN = Regex("^fin_(\\d+)$")
    private val GEN_PATTERN = Regex("^gen_(\\d+)$")
    private val STAGING_PATTERN = Regex("^gen_(\\d+)\\.staging$")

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

        /** The staged WITNESS cannot be written (the publish never happens). */
        @Volatile var failStagingWitnessOnce: Boolean = false

        /** From this commit ATTEMPT index on, the witness of every staged generation is lost. */
        @Volatile var failWitnessFromCommit: Int = Int.MAX_VALUE

        /** The staged IMAGE cannot be written (the publish never happens). */
        @Volatile var failStagingImageOnce: Boolean = false

        /** One staged PAGE cannot be written (the publish never happens). */
        @Volatile var failStagingPageOnce: Boolean = false

        /** Publishing (staging → generation rename) fails once — the switch never happens. */
        @Volatile var failSwitchOnce: Boolean = false

        /** Post-switch garbage collection of obsolete generations fails (debris is kept). */
        @Volatile var failObsoleteDelete: Boolean = false

        /** From this commit ATTEMPT index on, the read-back verification fails. */
        @Volatile var failVerifyFromCommit: Int = Int.MAX_VALUE

        /** Every read of the image (or pages) throws until cleared. */
        @Volatile var failImageRead: Boolean = false

        /** One-shot read fault: the NEXT read throws. */
        @Volatile var failNextImageReadOnce: Boolean = false

        /** A single low-level rename fails once (torn staging state → must refuse, never salvage). */
        @Volatile var failRenameOnce: Boolean = false

        /** Acquiring the session lock throws once (lock file area unwritable). */
        @Volatile var failLockOnce: Boolean = false

        /** Clear every armed fault. */
        fun clear() {
            failCommitAttempts = 0
            failCommitsFromSuccess = Int.MAX_VALUE
            commitPredicate = null
            failAlternateCommitsFrom = Int.MAX_VALUE
            failStagingWitnessOnce = false
            failWitnessFromCommit = Int.MAX_VALUE
            failStagingImageOnce = false
            failStagingPageOnce = false
            failSwitchOnce = false
            failObsoleteDelete = false
            failVerifyFromCommit = Int.MAX_VALUE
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
        /** Post-switch deletion of obsolete generations really ran. */
        val collections = AtomicInteger(0)
    }

    val stats = Stats()

    /** Test seam: forget any armed fault state (call from @After). */
    fun resetForTests() {
        faults.clear()
        stats.reads.set(0)
        stats.commitAttempts.set(0)
        stats.commits.set(0)
        stats.collections.set(0)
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
     * mutate, write, fsync — so every writer acts on the one authoritative generation and two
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

        /** Published generations, descending (0 for none). Staging debris is invisible. */
        fun generations(): List<Long> = try {
            dir.listFiles { f -> f.isDirectory && GEN_PATTERN.matches(f.name) }
                ?.mapNotNull { it.name.removePrefix(GEN_PREFIX).toLongOrNull() }
                ?.sortedDescending()
                ?: emptyList()
        } catch (t: Throwable) {
            emptyList()
        }

        fun generationDir(generation: Long): File = File(dir, generationName(generation))

        /** The generation a new commit must be published AS (one above every directory seen). */
        fun nextGeneration(): Long {
            val published = generations().maxOrNull() ?: 0L
            val staged = try {
                dir.listFiles { f -> STAGING_PATTERN.matches(f.name) }
                    ?.mapNotNull { STAGING_PATTERN.matchEntire(it.name)?.groupValues?.get(1)?.toLongOrNull() }
                    ?.maxOrNull() ?: 0L
            } catch (t: Throwable) {
                0L
            }
            return maxOf(published, staged) + 1L
        }

        fun readImage(generation: Long): Read = guarded {
            FileJournal.stats.reads.incrementAndGet()
            readUtf8(File(generationDir(generation), IMAGE_NAME))
        }

        fun readWitness(generation: Long): Read = guarded {
            FileJournal.stats.reads.incrementAndGet()
            readUtf8(File(generationDir(generation), WITNESS_NAME))
        }

        fun readPage(generation: Long, page: Int): Read = guarded {
            FileJournal.stats.reads.incrementAndGet()
            readUtf8(File(generationDir(generation), pageName(page)))
        }

        /** The pre-r59 flat layout: the image directly in the journal directory (generation 0). */
        fun readLegacyImage(): Read = guarded {
            FileJournal.stats.reads.incrementAndGet()
            readUtf8(File(dir, IMAGE_NAME))
        }

        fun readLegacyWitness(): Read = guarded {
            FileJournal.stats.reads.incrementAndGet()
            readUtf8(File(dir, WITNESS_NAME))
        }

        fun readLegacyPage(page: Int): Read = guarded {
            FileJournal.stats.reads.incrementAndGet()
            readUtf8(File(dir, pageName(page)))
        }

        /** Names of every fin page file present in a generation (torn-debris detection, E6). */
        fun presentPageNames(generation: Long?): Set<Int> {
            val where = if (generation == null) dir else generationDir(generation)
            return try {
                where.listFiles { f -> PAGE_PATTERN.matches(f.name) }
                    ?.mapNotNull { it.name.substringAfter("fin_").toIntOrNull() }
                    ?.toSet()
                    ?: emptySet()
            } catch (t: Throwable) {
                emptySet()
            }
        }

        private inline fun guarded(body: () -> Read): Read {
            if (FileJournal.faults.failImageRead) return Read.Unreadable("image read fault")
            if (FileJournal.faults.failNextImageReadOnce) {
                FileJournal.faults.failNextImageReadOnce = false
                return Read.Unreadable("one-shot image read fault")
            }
            return body()
        }

        /**
         * Publish ONE new generation.
         *
         * Everything is written into `gen_<n>.staging` and fsynced there — the image (whose
         * manifest vouches for its pages), the changed pages, hard links (or copies) of every
         * unchanged page the new image still references, and the witness naming the generation
         * and the integrity of all of it. The single atomic rename staging → `gen_<n>` is the
         * ONLY thing that makes it current; the previous generation is left exactly as it was
         * until then. Obsolete generations are removed after the switch, best-effort.
         *
         * [sourceGeneration] is the generation the unchanged pages are linked from (null when
         * the state came from the flat predecessor layout, which cannot share pages).
         */
        fun commit(
            imageText: String,
            pageWrites: Map<Int, String>,
            pageShas: Map<Int, String>,
            sourceGeneration: Long?,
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

            val generation = nextGeneration()
            val staging = File(dir, generationName(generation) + STAGING_SUFFIX)
            try {
                if (staging.exists()) staging.deleteRecursively()
                if (!staging.mkdirs()) return Write.Rejected
                // 1. The changed pages.
                for ((page, payload) in pageWrites) {
                    if (f.failStagingPageOnce) {
                        f.failStagingPageOnce = false
                        throw IOException("injected page write failure")
                    }
                    writeDurably(File(staging, pageName(page)), payload)
                }
                // 2. Every UNCHANGED page the new image still references is carried forward —
                //    a hard link where the platform allows it, a byte copy otherwise.
                val source = sourceGeneration?.let { generationDir(it) }
                for ((page, sha) in pageShas) {
                    if (page in pageWrites) continue
                    val from = source?.let { File(it, pageName(page)) }
                    val to = File(staging, pageName(page))
                    if (from == null || !from.isFile) {
                        throw IOException("vouched page $page missing from the source generation")
                    }
                    if (f.failRenameOnce) {
                        f.failRenameOnce = false
                        throw IOException("injected link failure")
                    }
                    try {
                        Files.createLink(to.toPath(), from.toPath())
                    } catch (t: Throwable) {
                        Files.copy(from.toPath(), to.toPath())
                    }
                    durable(to)
                }
                // 3. The image — last data file, so the witness can describe the whole set.
                if (f.failStagingImageOnce) {
                    f.failStagingImageOnce = false
                    throw IOException("injected image write failure")
                }
                writeDurably(File(staging, IMAGE_NAME), imageText)
                // 4. The witness: generation + full integrity of the generation still staged.
                if (f.failStagingWitnessOnce || attempts >= f.failWitnessFromCommit) {
                    f.failStagingWitnessOnce = false
                    // The generation is complete but unvouched: publishing it would be an
                    // unverifiable generation, so the switch is not even attempted.
                    throw IOException("injected witness write failure")
                }
                val witness = witnessFor(generation, imageText, pageShas)
                writeDurably(File(staging, WITNESS_NAME), witness)
                fsyncDir(staging)

                // 5. THE switch — one rename. From here on the old generation is history.
                val published = File(dir, generationName(generation))
                try {
                    if (f.failSwitchOnce) {
                        f.failSwitchOnce = false
                        throw IOException("injected publish failure")
                    }
                    Files.move(staging.toPath(), published.toPath(), StandardCopyOption.ATOMIC_MOVE)
                } catch (t: Throwable) {
                    Log.w(TAG, "generation $generation not published", t)
                    staging.deleteRecursively()
                    return Write.Indeterminate("generation switch failed")
                }
                if (!published.isDirectory) {
                    return Write.Indeterminate("generation switch did not land")
                }
                fsyncDir(dir)
                // 5b. READ-BACK: the switch must be verified from the published bytes before
                //     anyone may call it Saved. A failed read-back is Indeterminate, never Saved.
                if (attempts >= f.failVerifyFromCommit) {
                    return Write.Indeterminate("published generation unreadable")
                }
                val backImage = readUtf8(File(published, IMAGE_NAME))
                val backWitness = readUtf8(File(published, WITNESS_NAME))
                if (backImage !is Read.Ok || backWitness !is Read.Ok ||
                    backImage.text != imageText || backWitness.text != witness
                ) {
                    Log.w(TAG, "generation $generation did not read back as written")
                    return Write.Indeterminate("published generation does not read back")
                }
                FileJournal.stats.commits.incrementAndGet()
                // 6. Only now: obsolete generations (and the flat predecessor files).
                collect(published, generation)
                return Write.Saved
            } catch (t: Throwable) {
                Log.w(TAG, "journal commit failed — the committed generation is untouched", t)
                try {
                    staging.deleteRecursively()
                } catch (ignored: Throwable) {
                    // Debris is invisible to the loader; only a stale directory lingers.
                }
                return Write.Rejected
            }
        }

        /** Delete every generation except the newest [GEN_KEEP] and the flat predecessor files. */
        private fun collect(current: File, generation: Long) {
            try {
                if (FileJournal.faults.failObsoleteDelete) {
                    FileJournal.faults.failObsoleteDelete = false
                    throw IOException("injected collection failure")
                }
                val keep = (1..GEN_KEEP).map { generationName(generation - it + 1) }.toSet()
                dir.listFiles()?.forEach { entry ->
                    val obsolete = (entry.isDirectory && GEN_PATTERN.matches(entry.name) &&
                        entry.name !in keep) ||
                        (entry.isFile && (entry.name == IMAGE_NAME || entry.name == WITNESS_NAME ||
                            PAGE_PATTERN.matches(entry.name)))
                    if (obsolete && entry.absolutePath != current.absolutePath) {
                        if (!entry.deleteRecursively()) throw IOException("delete ${entry.name}")
                    }
                }
                FileJournal.stats.collections.incrementAndGet()
            } catch (t: Throwable) {
                // Debris only: the newest generation is durable and verified regardless.
                Log.w(TAG, "obsolete journal generations not collected", t)
            }
        }
    }

    private fun writeDurably(target: File, content: String) {
        val bytes = content.toByteArray(StandardCharsets.UTF_8)
        PassJournal.Work.bytesWritten.addAndGet(bytes.size.toLong())
        FileOutputStream(target).use { fos ->
            fos.write(bytes)
            fos.flush()
            fos.fd.sync()                       // the data is on the plate before it exists
        }
    }

    private fun durable(target: File) {
        try {
            FileOutputStream(target, true).use { it.fd.sync() }
        } catch (t: Throwable) {
            // A linked page is a finished file; a failed re-fsync is the weaker platform, not wrong.
        }
    }

    private fun readUtf8(file: File): Read = try {
        if (!file.isFile) Read.Absent
        else {
            val bytes = Files.readAllBytes(file.toPath())
            PassJournal.Work.bytesRead.addAndGet(bytes.size.toLong())
            Read.Ok(String(bytes, StandardCharsets.UTF_8))
        }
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

    /**
     * Witness payload (v2): the DURABLE generation number, the image digest, `sha:length` of
     * every page this generation carries, and a checksum over the whole description, so a
     * truncated or edited witness is detectable on its own.
     */
    private fun witnessFor(generation: Long, imageText: String, pageShas: Map<Int, String>): String {
        val head = buildString {
            append("witness v2\n")
            append("gen=").append(generation).append('\n')
            append("rev=").append(generation).append('\n')
            append("image=").append(sha256Hex(imageText)).append('\n')
            for ((page, sha) in pageShas.toSortedMap()) append("page=").append(page)
                .append(':').append(sha).append('\n')
        }
        return head + "end=" + sha256Hex(head)
    }

    internal fun sha256Hex(text: String): String = sha256Hex(text.toByteArray(StandardCharsets.UTF_8))

    internal fun sha256Hex(bytes: ByteArray): String {
        PassJournal.Work.digests.incrementAndGet()
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
