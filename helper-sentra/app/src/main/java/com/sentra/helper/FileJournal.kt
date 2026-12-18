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
import java.nio.file.NoSuchFileException
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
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

    /** r61-D (H13): durable clean-page backup objects (source for staged-corruption restore). */
    private const val BACKUP_DIR = "pagebackup"

    internal fun generationName(generation: Long): String = "$GEN_PREFIX$generation"

    private val PAGE_PATTERN = Regex("^fin_(\\d+)$")
    private val GEN_PATTERN = Regex("^gen_(\\d+)$")
    private val STAGING_PATTERN = Regex("^gen_(\\d+)\\.staging$")
    private val SHA256_NAME = Regex("^[0-9a-f]{64}$")

    /* ------------------------------------------------------------ IO results */

    sealed class Read {
        class Ok(val text: String, val bytes: ByteArray) : Read()
        object Absent : Read()
        data class Unreadable(val reason: String) : Read()
    }

    sealed class Write {
        object Saved : Write()
        object Rejected : Write()
        data class Indeterminate(
            val reason: String,
            val cause: IndeterminateCause = IndeterminateCause.OTHER
        ) : Write()
    }

    /** r61-A (H2): typed cause so finish/reconcile never collapses a barrier/verify failure. */
    enum class IndeterminateCause {
        SWITCH_FAILED,
        SWITCH_NOT_LANDED,
        POST_SWITCH_STAT,
        DURABILITY_BARRIER,
        PUBLISHED_UNVERIFIED,
        OTHER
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

        /**
         * r60-B (G11): read faults ARMED by commit attempt index — a START can succeed and
         * the finish's own read (and its retry, and the reconcile) fail deterministically.
         * [imageReadFailureBudget] bounds how many reads fail once armed.
         */
        @Volatile var failImageReadsFromAttempt: Int = Int.MAX_VALUE
        @Volatile var imageReadFailureBudget: Int = 0

        /** A single low-level rename fails once (torn staging state → must refuse, never salvage). */
        @Volatile var failRenameOnce: Boolean = false

        /** Acquiring the session lock throws once (lock file area unwritable). */
        @Volatile var failLockOnce: Boolean = false

        /* ---- r60-A (review 57 G1/G3/G4/G15) named publication/enumeration faults ---- */

        /** The generation directory listing fails once (a storage fault, not "no generations"). */
        @Volatile var failListingOnce: Boolean = false

        /** The fin-page name listing of one generation fails once. */
        @Volatile var failPageListingOnce: Boolean = false

        /** Runs against the STAGED generation right before its witness is created. */
        @Volatile var onStagingForTests: ((File) -> Unit)? = null

        /** Runs against the PUBLISHED generation right after the switch, before verification. */
        @Volatile var onPublishedForTests: ((File) -> Unit)? = null

        /** The post-switch stat of the freshly published generation throws once. */
        @Volatile var failPostSwitchStatOnce: Boolean = false

        /* ---- r61-A (review 58 H1): exception-reporting metadata faults ---- */

        /** One directory-entry metadata stat (by exact entry name) fails once. */
        @Volatile var failStatOnceFor: String? = null

        /** The generation listing's directory metadata throws once (no false "no generations"). */
        @Volatile var failGenerationStatOnce: Boolean = false

        /** A page-name listing's file metadata throws once. */
        @Volatile var failPageStatOnce: Boolean = false

        /** fsync of the STAGING directory fails once. */
        @Volatile var failStagingDirFsyncOnce: Boolean = false

        /** fsync of the PARENT directory (the rename durability barrier) fails once. */
        @Volatile var failParentDirFsyncOnce: Boolean = false

        /** Re-syncing a carried-forward (linked/copied) page fails once. */
        @Volatile var failCarriedPageSyncOnce: Boolean = false

        /** r61-D: force the byte-copy carry fallback (platforms without hard links). */
        @Volatile var forcePageCopyForTests: Boolean = false

        /** Reclaiming abandoned staging directories fails once. */
        @Volatile var failStagingCleanupOnce: Boolean = false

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
            failImageReadsFromAttempt = Int.MAX_VALUE
            imageReadFailureBudget = 0
            failRenameOnce = false
            failLockOnce = false
            failListingOnce = false
            failPageListingOnce = false
            onStagingForTests = null
            onPublishedForTests = null
            failPostSwitchStatOnce = false
            failStatOnceFor = null
            failGenerationStatOnce = false
            failPageStatOnce = false
            failStagingDirFsyncOnce = false
            failParentDirFsyncOnce = false
            failCarriedPageSyncOnce = false
            forcePageCopyForTests = false
            failStagingCleanupOnce = false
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
                    val result = try {
                        SessionResult.Locked(body(Session(dir)))
                    } finally {
                        // r60-B (G13): releasing the session is instrumented work too.
                        PassJournal.Work.timed("release") { lock.release() }
                    }
                    result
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
     * r61-A (H1): exception-reporting metadata. A boolean File.isDirectory() folds every
     * stat failure into "false"; [Meta] separates confirmed absence from an inaccessible or
     * contradictory entry so a listing can never mistake a storage fault for "no generations".
     */
    private sealed class Meta {
        data class Present(val attrs: BasicFileAttributes) : Meta()
        object Absent : Meta()
        data class Unreadable(val reason: String) : Meta()
    }

    private fun meta(file: File): Meta {
        val f = FileJournal.faults
        if (f.failStatOnceFor == file.name || f.failStatOnceFor == file.absolutePath) {
            f.failStatOnceFor = null
            return Meta.Unreadable("injected metadata failure for ${file.name}")
        }
        return try {
            Meta.Present(Files.readAttributes(file.toPath(), BasicFileAttributes::class.java))
        } catch (e: NoSuchFileException) {
            Meta.Absent
        } catch (t: Throwable) {
            Meta.Unreadable("${t.javaClass.simpleName}: ${t.message ?: "metadata unavailable"}")
        }
    }

    /**
     * Everything a writer does against the durable directory, under the session lock. Reading
     * ALWAYS reflects the live files — there is no memory authority to be stale.
     */
    class Session internal constructor(internal val dir: File) {

        /* ------------------------------------------------------------ typed enumeration (r60-A G1) */

        /** A directory listing is EVIDENCE: [Unreadable] is never "no such entries". */
        sealed class Listing {
            data class Ok(val generations: List<Long>) : Listing()
            data class Unreadable(val reason: String) : Listing()
        }

        /** The page-name set of one generation, or the reason it could not be enumerated. */
        sealed class PageNames {
            data class Ok(val pages: Set<Int>) : PageNames()
            data class Unreadable(val reason: String) : PageNames()
        }

        /**
         * Published generations, descending. A listing that fails, or a `gen_` name that does
         * not fit a Long, is [Listing.Unreadable] — NEVER an empty list, because an empty list
         * is what authorizes the legacy migration over an initialized journal.
         */
        fun generationListing(): Listing {
            if (FileJournal.faults.failListingOnce) {
                FileJournal.faults.failListingOnce = false
                return Listing.Unreadable("injected generation listing failure")
            }
            if (FileJournal.faults.failGenerationStatOnce) {
                FileJournal.faults.failGenerationStatOnce = false
                return Listing.Unreadable("injected generation metadata failure")
            }
            val entries = try {
                dir.listFiles()
            } catch (t: Throwable) {
                null
            } ?: return Listing.Unreadable("journal directory could not be listed")
            val generations = ArrayList<Long>()
            for (entry in entries) {
                val name = entry.name
                if (!name.startsWith(GEN_PREFIX)) continue
                if (name.endsWith(STAGING_SUFFIX)) {
                    val match = STAGING_PATTERN.matchEntire(name)
                        ?: return Listing.Unreadable("non-canonical staging name $name")
                    val number = match.groupValues[1].toLongOrNull()
                        ?: return Listing.Unreadable("unparseable staging name $name")
                    if (name != generationName(number) + STAGING_SUFFIX) {
                        return Listing.Unreadable("non-canonical staging name $name")
                    }
                    when (val m = meta(entry)) {
                        is Meta.Present -> if (!m.attrs.isDirectory) {
                            return Listing.Unreadable("staging entry $name is not a directory")
                        }
                        Meta.Absent -> return Listing.Unreadable("staging entry $name disappeared")
                        is Meta.Unreadable -> return Listing.Unreadable(
                            "staging entry $name metadata: ${m.reason}"
                        )
                    }
                    continue
                }
                if (!GEN_PATTERN.matches(name)) {
                    return Listing.Unreadable("non-canonical generation name $name")
                }
                val number = name.removePrefix(GEN_PREFIX).toLongOrNull()
                    ?: return Listing.Unreadable("unparseable generation name $name")
                if (name != generationName(number)) {
                    return Listing.Unreadable("non-canonical generation name $name")
                }
                when (val m = meta(entry)) {
                    is Meta.Present -> if (!m.attrs.isDirectory) {
                        return Listing.Unreadable("generation entry $name is not a directory")
                    }
                    Meta.Absent -> return Listing.Unreadable("generation entry $name disappeared")
                    is Meta.Unreadable -> return Listing.Unreadable(
                        "generation entry $name metadata: ${m.reason}"
                    )
                }
                generations.add(number)
            }
            generations.sortDescending()
            return Listing.Ok(generations)
        }

        /** Published generations, descending (empty only on a SUCCESSFUL empty listing). */
        fun generations(): List<Long> = when (val l = generationListing()) {
            is Listing.Ok -> l.generations
            is Listing.Unreadable -> emptyList()
        }

        fun generationDir(generation: Long): File = File(dir, generationName(generation))

        /**
         * The generation a new commit must be published AS (one above every directory seen).
         * null = the enumeration was unresolved OR the number space is exhausted; both refuse
         * the write before a single committed byte is touched (never a wrapped negative name).
         */
        fun nextGeneration(): Long? {
            val published = when (val l = generationListing()) {
                is Listing.Ok -> l.generations.maxOrNull() ?: 0L
                is Listing.Unreadable -> return null
            }
            val staged = try {
                dir.listFiles()
            } catch (t: Throwable) {
                null
            } ?: return null
            var highestStaged = 0L
            for (entry in staged) {
                val name = entry.name
                if (!name.startsWith(GEN_PREFIX) || !name.endsWith(STAGING_SUFFIX)) continue
                val number = STAGING_PATTERN.matchEntire(name)?.groupValues?.get(1)?.toLongOrNull()
                    ?: return null
                if (name != generationName(number) + STAGING_SUFFIX) return null
                when (val m = meta(entry)) {
                    is Meta.Present -> if (!m.attrs.isDirectory) return null
                    else -> return null
                }
                if (number > highestStaged) highestStaged = number
            }
            val highest = maxOf(published, highestStaged)
            if (highest == Long.MAX_VALUE) return null          // checked, never wraps
            return highest + 1L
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
        fun pageNames(generation: Long?): PageNames {
            val where = if (generation == null) dir else generationDir(generation)
            if (FileJournal.faults.failPageListingOnce) {
                FileJournal.faults.failPageListingOnce = false
                return PageNames.Unreadable("injected page listing failure")
            }
            if (FileJournal.faults.failPageStatOnce) {
                FileJournal.faults.failPageStatOnce = false
                return PageNames.Unreadable("injected page metadata failure")
            }
            val entries = try {
                where.listFiles()
            } catch (t: Throwable) {
                null
            } ?: return PageNames.Unreadable("page directory could not be listed")
            val pages = HashSet<Int>()
            for (entry in entries) {
                val name = entry.name
                if (!name.startsWith("fin_")) continue
                val page = if (PAGE_PATTERN.matches(name)) {
                    name.substringAfter("fin_").toIntOrNull()
                        ?: return PageNames.Unreadable("unparseable page name $name")
                } else return PageNames.Unreadable("non-canonical page name $name")
                if (name != pageName(page)) {
                    return PageNames.Unreadable("non-canonical page name $name")
                }
                when (val m = meta(entry)) {
                    is Meta.Present -> if (!m.attrs.isRegularFile) {
                        return PageNames.Unreadable("page entry $name is not a regular file")
                    }
                    Meta.Absent -> return PageNames.Unreadable("page entry $name disappeared")
                    is Meta.Unreadable -> return PageNames.Unreadable(
                        "page entry $name metadata: ${m.reason}"
                    )
                }
                pages.add(page)
            }
            return PageNames.Ok(pages)
        }

        private inline fun guarded(body: () -> Read): Read {
            if (FileJournal.faults.failImageRead) return Read.Unreadable("image read fault")
            if (stats.commitAttempts.get() >= FileJournal.faults.failImageReadsFromAttempt &&
                FileJournal.faults.imageReadFailureBudget > 0
            ) {
                FileJournal.faults.imageReadFailureBudget--
                return Read.Unreadable("commit-armed image read fault")
            }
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
            indexMarker: String? = null,
            extraFiles: Map<String, String> = emptyMap(),
            pageCounts: Map<Int, Int> = emptyMap(),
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

            // r60-A (G1/G4): the enumeration AND the next number are resolved BEFORE anything is
            // staged. An unresolved listing or an exhausted number space refuses the write; the
            // published set is captured now so retention can keep the newest ACTUAL generations.
            val publishedBefore = when (val l = generationListing()) {
                is Listing.Ok -> l.generations
                is Listing.Unreadable -> {
                    Log.w(TAG, "commit refused: ${l.reason}")
                    return Write.Rejected
                }
            }
            val generation = nextGeneration() ?: run {
                Log.w(TAG, "commit refused: generation enumeration unresolved or exhausted")
                return Write.Rejected
            }
            val staging = File(dir, generationName(generation) + STAGING_SUFFIX)
            val backupDir = File(dir, BACKUP_DIR)
            val newBackups = ArrayList<File>()
            val expectedStats = LinkedHashMap<Int, PageStat>()
            val stagedExtra = LinkedHashMap<String, String>(extraFiles)
            var expectedStat: String? = null
            var switched = false
            try {
                // 0. Packed metadata (r62-B): whenever the image carries an authenticated
                // packed marker, this generation MUST publish the exact matching finmeta.
                // A modified tree supplies its new bytes; a loaded/unchanged tree carries
                // the source generation's authenticated bytes; anything missing, unreadable
                // or mismatched refuses the commit before a single byte is published.
                if (indexMarker != null) {
                    val rootCount = FinTree.parseMarker(indexMarker)
                        ?: throw IOException("packed index marker malformed")
                    val supplied = stagedExtra[PassJournal.FIN_TREE_FILE]
                    val metaBytes: ByteArray
                    val metaText: String
                    if (supplied != null) {
                        metaText = supplied
                        metaBytes = supplied.toByteArray(StandardCharsets.US_ASCII)
                        if (!FinTree.bytesMatch(metaBytes, rootCount.first, rootCount.second)) {
                            throw IOException("staged finmeta does not match the index marker")
                        }
                    } else {
                        val sourceDir = sourceGeneration?.let { generationDir(it) }
                            ?: throw IOException("packed generation has no source finmeta")
                        val sourceMeta = File(sourceDir, PassJournal.FIN_TREE_FILE)
                        val r = readUtf8(sourceMeta)
                        if (r !is Read.Ok) {
                            throw IOException("source finmeta is missing or unreadable")
                        }
                        if (!FinTree.bytesMatch(r.bytes, rootCount.first, rootCount.second)) {
                            throw IOException("source finmeta does not match the index marker")
                        }
                        metaBytes = r.bytes
                        metaText = r.text
                        stagedExtra[PassJournal.FIN_TREE_FILE] = metaText
                        // Keep the exact authenticated ASCII bytes, never a decoded re-encoding.
                        if (!metaBytes.contentEquals(metaText.toByteArray(StandardCharsets.US_ASCII))) {
                            throw IOException("source finmeta is not canonical ASCII")
                        }
                    }
                    stagedExtra[PassJournal.FIN_TREE_FILE] = metaText
                } else if (stagedExtra.containsKey(PassJournal.FIN_TREE_FILE)) {
                    throw IOException("packed metadata supplied without an index marker")
                }
                if (staging.exists()) staging.deleteRecursively()
                if (!staging.mkdirs()) return Write.Rejected
                // 1. The changed pages (each also leaves a durable clean backup object).
                PassJournal.Work.timed("stage-pages") {
                    for ((page, payload) in pageWrites) {
                        if (f.failStagingPageOnce) {
                            f.failStagingPageOnce = false
                            throw IOException("injected page write failure")
                        }
                        val target = File(staging, pageName(page))
                        writeDurably(target, payload)
                        expectedStats[page] = statOf(target)
                            ?: throw IOException("staged page $page metadata unavailable")
                        val sha = pageShas[page]
                            ?: throw IOException("staged page $page has no authenticated sha")
                        PassJournal.Work.timed("backup-write") {
                            ensureBackup(backupDir, sha, payload.toByteArray(StandardCharsets.UTF_8), newBackups)
                        }
                    }
                }
                // 2. Every UNCHANGED page the new image still references is carried forward as
                //    an immutable hard link (bounded bytes), with a byte-copy fallback.
                val source = sourceGeneration?.let { generationDir(it) }
                for ((page, sha) in pageShas) {
                    if (page in pageWrites) continue
                    val from = source?.let { File(it, pageName(page)) }
                    val to = File(staging, pageName(page))
                    val fromMeta = from?.let { meta(it) }
                    if (from == null || fromMeta !is Meta.Present || !fromMeta.attrs.isRegularFile) {
                        throw IOException("vouched page $page missing from the source generation")
                    }
                    if (f.failRenameOnce) {
                        f.failRenameOnce = false
                        throw IOException("injected staging copy failure")
                    }
                    // r61-D (H13): once-only clean backup of the immutable page, used to restore
                    // an in-place staging corruption without touching the backup itself.
                    val backup = File(backupDir, sha)
                    if (!backup.isFile) {
                        PassJournal.Work.timed("backup-read") {
                            val bytes = Files.readAllBytes(from.toPath())
                            PassJournal.Work.bytesRead.addAndGet(bytes.size.toLong())
                            PassJournal.Work.reads.incrementAndGet()
                            FileJournal.sha256Hex(bytes) // instrumented integrity digest
                            ensureBackup(backupDir, sha, bytes, newBackups)
                        }
                    }
                    PassJournal.Work.timed("carry-link") {
                        try {
                            if (f.forcePageCopyForTests) throw UnsupportedOperationException("copy forced")
                            Files.createLink(to.toPath(), from.toPath())
                            PassJournal.Work.links.incrementAndGet()
                        } catch (_: Throwable) {
                            // Platform without hard links: isolate by copying (instrumented).
                            PassJournal.Work.timed("carry-copy") {
                                PassJournal.Work.copies.incrementAndGet()
                                Files.copy(from.toPath(), to.toPath())
                                val copied = Files.size(from.toPath())
                                PassJournal.Work.bytesRead.addAndGet(copied)
                                PassJournal.Work.bytesWritten.addAndGet(copied)
                            }
                        }
                    }
                    PassJournal.Work.timed("carry-sync") { durable(to) }
                    expectedStats[page] = statOf(to)
                        ?: throw IOException("staged carried page $page metadata unavailable")
                }
                // 2b. Extra metadata files (the packed authenticated tree for a large index,
                // including the carried finmeta of an unchanged loaded tree).
                PassJournal.Work.timed("stage-extra") {
                    for ((name, content) in stagedExtra) writeDurably(File(staging, name), content)
                }
                // 2c. The bounded authentication sidecar for page-stat trust checks.
                val stat = buildString {
                    for (page in expectedStats.keys.sorted()) {
                        val s = expectedStats.getValue(page)
                        val count = pageCounts[page]
                            ?: throw IOException("staged page $page has no declared count")
                        val sha = pageShas[page] ?: throw IOException("staged page $page has no sha")
                        append(page).append(':').append(count).append(':')
                            .append(s.size).append(':').append(s.mtime).append(':')
                            .append(sha).append('\n')
                    }
                }
                expectedStat = stat
                PassJournal.Work.timed("stage-finstat") {
                    writeDurably(File(staging, PageTrust.STAT_NAME), stat)
                }
                // 3. The image — last data file, so the witness can describe the whole set.
                if (f.failStagingImageOnce) {
                    f.failStagingImageOnce = false
                    throw IOException("injected image write failure")
                }
                PassJournal.Work.timed("stage-image") {
                    writeDurably(File(staging, IMAGE_NAME), imageText)
                }
                // 4. The witness: generation + full integrity of the generation still staged.
                f.onStagingForTests?.invoke(staging)
                // r60-A (G3): the STAGED bytes are verified against the manifest BEFORE the
                // switch — a page lost at this point must never reach a published generation.
                PassJournal.Work.timed("verify-stage") {
                    verifyGenerationBytes(
                        staging, imageText, null, pageShas, stagedExtra,
                        expectedStats, backupDir, indexMarker, expectedStat
                    )
                }
                if (f.failStagingWitnessOnce || attempts >= f.failWitnessFromCommit) {
                    f.failStagingWitnessOnce = false
                    // The generation is complete but unvouched: publishing it would be an
                    // unverifiable generation, so the switch is not even attempted.
                    throw IOException("injected witness write failure")
                }
                val witness = witnessFor(generation, imageText, pageShas, indexMarker)
                PassJournal.Work.timed("stage-witness") {
                    writeDurably(File(staging, WITNESS_NAME), witness)
                }
                PassJournal.Work.timed("fsync-staging") { fsyncDir(staging) }

                // r61-A (H1): the SOURCE FENCE — re-enumerate the published generations right
                // before the switch. The candidate was derived from `sourceGeneration`; if the
                // actual newest generation is no longer that source (a stat glitch during the
                // load, or an unexpected concurrent generation) the stale candidate must not
                // publish over live authority.
                val newestNow = PassJournal.Work.timed("source-fence") {
                    when (val l = generationListing()) {
                        is Listing.Ok -> l.generations.firstOrNull()
                        is Listing.Unreadable -> throw IOException(
                            "fresh generation listing failed: ${l.reason}"
                        )
                    }
                }
                if (newestNow != sourceGeneration) {
                    throw IOException("publication source fence: newest=$newestNow source=$sourceGeneration")
                }

                // 5. THE switch — one rename. From here on the old generation is history.
                val published = File(dir, generationName(generation))
                try {
                    if (f.failSwitchOnce) {
                        f.failSwitchOnce = false
                        throw IOException("injected publish failure")
                    }
                    PassJournal.Work.timed("publish") {
                        Files.move(staging.toPath(), published.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "generation $generation not published", t)
                    staging.deleteRecursively()
                    for (b in newBackups) {
                        try { b.delete() } catch (_: Throwable) {}
                    }
                    return Write.Indeterminate("generation switch failed", IndeterminateCause.SWITCH_FAILED)
                }
                switched = true
                if (f.failPostSwitchStatOnce) {
                    f.failPostSwitchStatOnce = false
                    throw PostSwitchStatFailure()
                }
                when (val m = meta(published)) {
                    is Meta.Present -> if (!m.attrs.isDirectory) {
                        return Write.Indeterminate(
                            "generation switch did not land", IndeterminateCause.SWITCH_NOT_LANDED
                        )
                    }
                    else -> return Write.Indeterminate(
                        "generation switch did not land", IndeterminateCause.SWITCH_NOT_LANDED
                    )
                }
                f.onPublishedForTests?.invoke(published)
                // r60-A (G3): the parent DIRECTORY barrier is required — the rename is only
                // authoritative once the directory entry itself is synced.
                try {
                    PassJournal.Work.timed("fsync-parent") { fsyncDir(dir) }
                } catch (t: Throwable) {
                    throw DurabilityBarrierFailure(t)
                }
                // 5b. READ-BACK: the WHOLE published generation must verify from its bytes
                //     (image, witness, page set, every page digest) before anyone may call it
                //     Saved. A post-switch surprise is Indeterminate, never Rejected.
                if (attempts >= f.failVerifyFromCommit) {
                    return Write.Indeterminate(
                        "published generation unreadable", IndeterminateCause.PUBLISHED_UNVERIFIED
                    )
                }
                try {
                    PassJournal.Work.timed("verify-published") {
                        verifyGenerationBytes(
                            published, imageText, witness, pageShas, stagedExtra,
                            expectedStats, backupDir, indexMarker, expectedStat
                        )
                    }
                } catch (t: Throwable) {
                    throw PublishVerifyFailure(t)
                }
                FileJournal.stats.commits.incrementAndGet()
                // 6. Only now: obsolete generations, abandoned staging dirs and the flat
                //    predecessor files. Debris on failure, never authority.
                PassJournal.Work.timed("collect") {
                    collect(published, generation, publishedBefore)
                }
                return Write.Saved
            } catch (t: Throwable) {
                if (switched) {
                    // The rename happened: the generation may well be the durable outcome, so a
                    // caller must reconcile instead of believing the old state is still current.
                    Log.w(TAG, "journal published but could not be verified", t)
                    val cause: IndeterminateCause
                    val reason: String
                    when (t) {
                        is DurabilityBarrierFailure -> {
                            cause = IndeterminateCause.DURABILITY_BARRIER
                            reason = "parent directory durability barrier failed: " +
                                (t.cause?.javaClass?.simpleName ?: "IOException")
                        }
                        is PostSwitchStatFailure -> {
                            cause = IndeterminateCause.POST_SWITCH_STAT
                            reason = "post-switch generation stat failed"
                        }
                        else -> {
                            cause = IndeterminateCause.PUBLISHED_UNVERIFIED
                            reason = "published generation verification failed: " +
                                (t.cause?.javaClass?.simpleName ?: t.javaClass.simpleName)
                        }
                    }
                    return Write.Indeterminate(reason, cause)
                }
                Log.w(TAG, "journal commit failed — the committed generation is untouched", t)
                try {
                    staging.deleteRecursively()
                } catch (ignored: Throwable) {
                    // Debris is invisible to the loader; only a stale directory lingers.
                }
                // New backup objects created by this rejected attempt are invisible debris too.
                for (b in newBackups) {
                    try { b.delete() } catch (_: Throwable) {}
                }
                return Write.Rejected
            }
        }

        /**
         * Verify one generation directory against the bytes it is supposed to hold: the image,
         * (when given) its witness, the EXACT page-name set and every page digest under its
         * manifest. Throws on any disagreement; used for the staged copy before the switch and
         * for the published copy before Saved.
         */
        private class DurabilityBarrierFailure(cause: Throwable) : IOException(
            "parent directory durability barrier failed", cause
        )
        private class PostSwitchStatFailure : IOException("injected post-switch stat failure")
        private class PublishVerifyFailure(cause: Throwable) : IOException(
            "published generation verification failed", cause
        )

        private data class PageStat(val size: Long, val mtime: Long)

        private fun statOf(file: File): PageStat? = try {
            val attrs = Files.readAttributes(file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java)
            if (!attrs.isRegularFile) null else PageStat(
                attrs.size(),
                attrs.lastModifiedTime().to(TimeUnit.NANOSECONDS)
            )
        } catch (_: Throwable) {
            null
        }

        private fun ensureBackup(backupDir: File, sha: String, bytes: ByteArray, created: MutableList<File>) {
            val target = File(backupDir, sha)
            if (target.isFile) return
            if (!backupDir.isDirectory && !backupDir.mkdirs() && !backupDir.isDirectory) {
                throw IOException("page backup directory unavailable")
            }
            FileOutputStream(target).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            PassJournal.Work.backupBytesWritten.addAndGet(bytes.size.toLong())
            created.add(target)
        }

        private fun verifyGenerationBytes(
            where: File,
            imageText: String,
            witnessText: String?,
            pageShas: Map<Int, String>,
            extraFiles: Map<String, String> = emptyMap(),
            expectedStats: Map<Int, PageStat> = emptyMap(),
            backupDir: File? = null,
            indexMarker: String? = null,
            expectedStat: String? = null,
        ) {
            val image = readUtf8(File(where, IMAGE_NAME))
            if (image !is Read.Ok ||
                !image.bytes.contentEquals(imageText.toByteArray(StandardCharsets.UTF_8))
            ) {
                throw IOException("staged image does not read back")
            }
            if (witnessText != null) {
                val witness = readUtf8(File(where, WITNESS_NAME))
                if (witness !is Read.Ok ||
                    !witness.bytes.contentEquals(witnessText.toByteArray(StandardCharsets.UTF_8))
                ) {
                    throw IOException("staged witness does not read back")
                }
            }
            val imageMarker = imageText.lineSequence()
                .firstOrNull { it.startsWith("finPages=@") }
                ?.removePrefix("finPages=")
            if (imageMarker != null || indexMarker != null) {
                if (imageMarker == null || indexMarker == null || imageMarker != indexMarker) {
                    throw IOException("packed marker does not match the index metadata")
                }
                val rootCount = FinTree.parseMarker(indexMarker)
                    ?: throw IOException("packed index marker malformed")
                val meta = extraFiles[PassJournal.FIN_TREE_FILE]
                    ?: throw IOException("packed generation metadata finmeta missing")
                val metaBytes = meta.toByteArray(StandardCharsets.US_ASCII)
                if (!FinTree.bytesMatch(metaBytes, rootCount.first, rootCount.second)) {
                    throw IOException("packed generation metadata finmeta mismatch")
                }
            } else if (extraFiles.containsKey(PassJournal.FIN_TREE_FILE)) {
                throw IOException("packed metadata supplied without an image marker")
            }
            for ((name, content) in extraFiles) {
                val r = readUtf8(File(where, name))
                if (r !is Read.Ok ||
                    !r.bytes.contentEquals(content.toByteArray(StandardCharsets.US_ASCII))
                ) {
                    throw IOException("staged metadata $name does not read back")
                }
            }
            if (expectedStat != null) {
                val statRead = readUtf8(File(where, PageTrust.STAT_NAME))
                if (statRead !is Read.Ok ||
                    !statRead.bytes.contentEquals(expectedStat.toByteArray(StandardCharsets.UTF_8))
                ) {
                    throw IOException("staged page authentication sidecar does not read back")
                }
            }
            when (val wm = meta(where)) {
                is Meta.Present -> if (!wm.attrs.isDirectory) {
                    throw IOException("generation is not a directory")
                }
                else -> throw IOException("generation metadata unavailable")
            }
            val names = try {
                where.listFiles()
            } catch (t: Throwable) {
                null
            } ?: throw IOException("staged generation could not be listed")
            val present = HashSet<Int>()
            for (entry in names) {
                val name = entry.name
                if (!name.startsWith("fin_")) continue
                if (!PAGE_PATTERN.matches(name)) throw IOException("non-canonical page name $name")
                val page = name.substringAfter("fin_").toIntOrNull()
                    ?: throw IOException("unparseable page name $name")
                if (name != pageName(page)) throw IOException("non-canonical page name $name")
                when (val em = meta(entry)) {
                    is Meta.Present -> if (!em.attrs.isRegularFile) {
                        throw IOException("page entry $name is not a regular file")
                    }
                    else -> throw IOException("page entry $name metadata unavailable")
                }
                present.add(page)
            }
            if (present != pageShas.keys) throw IOException("staged page set does not match the manifest")
            var failure: String? = null
            for ((page, sha) in pageShas) {
                val file = File(where, pageName(page))
                val stat = statOf(file)
                if (stat == null) {
                    // Keep checking/restoring the remaining pages: one missing entry must not
                    // abort the rollback of other damaged (hard-linked) pages.
                    if (failure == null) failure = "staged page $page metadata unavailable"
                    continue
                }
                // r62-B: size/mtime are NEVER content proof — every staged/published page byte
                // is hashed against the authenticated digest on every verification.
                val r = readUtf8(file)
                if (r !is Read.Ok || sha256Hex(r.bytes) != sha) {
                    if (backupDir != null) {
                        val backup = File(backupDir, sha)
                        if (backup.isFile) {
                            try {
                                val clean = backup.readBytes()
                                PassJournal.Work.bytesRead.addAndGet(clean.size.toLong())
                                PassJournal.Work.reads.incrementAndGet()
                                if (sha256Hex(clean) == sha) {
                                    Files.write(file.toPath(), clean)
                                    PassJournal.Work.bytesWritten.addAndGet(clean.size.toLong())
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                    if (failure == null) failure = "staged page $page does not match the manifest"
                }
            }
            failure?.let { throw IOException(it) }
        }

        /**
         * Delete every generation except the newest ACTUAL [GEN_KEEP] (the live one and its
         * nearest published parents, gap-aware), the flat predecessor files, and every
         * abandoned staging directory. Best-effort after a verified publication — but a refused
         * staging sweep is retried by the next successful commit.
         */
        private fun collect(current: File, generation: Long, publishedBefore: List<Long>) {
            val keep = HashSet<String>()
            keep.add(generationName(generation))
            for (previous in publishedBefore.take(GEN_KEEP - 1)) keep.add(generationName(previous))
            try {
                if (FileJournal.faults.failObsoleteDelete) {
                    FileJournal.faults.failObsoleteDelete = false
                    throw IOException("injected collection failure")
                }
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
                return
            }
            try {
                if (FileJournal.faults.failStagingCleanupOnce) {
                    FileJournal.faults.failStagingCleanupOnce = false
                    throw IOException("injected staging cleanup failure")
                }
                dir.listFiles { f -> STAGING_PATTERN.matches(f.name) }?.forEach { debris ->
                    if (!debris.deleteRecursively()) throw IOException("delete ${debris.name}")
                }
            } catch (t: Throwable) {
                Log.w(TAG, "abandoned journal staging directories not collected", t)
            }
            try {
                collectObsoleteBackups(keep)
            } catch (t: Throwable) {
                Log.w(TAG, "obsolete page backups not collected", t)
            }
        }

        /**
         * Delete clean-page backup objects that no retained generation references. Backups are
         * keyed by page sha, so every version ever written would otherwise remain forever. The
         * needed set is derived from the retained generations' authenticated metadata (and, when
         * a hand-authored generation has no metadata sidecar, the page bytes themselves). If the
         * needed set cannot be resolved completely, collection keeps every backup rather than
         * risking removal of a recovery source for live evidence.
         */
        private fun collectObsoleteBackups(keep: Set<String>) {
            val backupDir = File(dir, BACKUP_DIR)
            if (!backupDir.isDirectory) return
            val entries = try {
                backupDir.listFiles()
            } catch (t: Throwable) {
                null
            } ?: throw IOException("page backup directory could not be listed")
            val needed = HashSet<String>()
            for (name in keep) {
                val generationDir = File(dir, name)
                if (!generationDir.isDirectory) return
                val shas = referencedPageShas(generationDir) ?: return
                needed.addAll(shas)
            }
            for (entry in entries) {
                if (!entry.isFile) continue
                // Only canonical sha-named backup objects are managed; anything else is kept.
                if (!SHA256_NAME.matches(entry.name)) continue
                if (entry.name in needed) continue
                if (!entry.delete()) throw IOException("delete page backup ${entry.name}")
            }
        }

        /** Every page sha referenced by one retained generation; null when unresolved. */
        private fun referencedPageShas(generationDir: File): Set<String>? {
            val byPage = HashMap<Int, String>()
            val declared = HashSet<String>()

            val statFile = File(generationDir, PageTrust.STAT_NAME)
            if (statFile.isFile) {
                val text = try {
                    statFile.readText(StandardCharsets.US_ASCII)
                } catch (t: Throwable) {
                    return null
                }
                for (line in text.split('\n')) {
                    if (line.isEmpty()) continue
                    val parts = line.split(':')
                    if (parts.size != 5) continue
                    val page = parts[0].toIntOrNull() ?: continue
                    val sha = parts[4]
                    if (!SHA256_NAME.matches(sha)) continue
                    byPage[page] = sha
                    declared.add(sha)
                }
            }

            val witnessFile = File(generationDir, WITNESS_NAME)
            if (witnessFile.isFile) {
                val text = try {
                    witnessFile.readText(Charsets.UTF_8)
                } catch (t: Throwable) {
                    return null
                }
                for (line in text.split('\n')) {
                    if (!line.startsWith("page=")) continue
                    val value = line.removePrefix("page=")
                    val sep = value.indexOf(':')
                    if (sep <= 0) continue
                    val page = value.substring(0, sep).toIntOrNull() ?: continue
                    val sha = value.substring(sep + 1)
                    if (!SHA256_NAME.matches(sha)) continue
                    byPage[page] = sha
                    declared.add(sha)
                }
            }

            val imageFile = File(generationDir, IMAGE_NAME)
            if (imageFile.isFile) {
                val text = try {
                    imageFile.readText(Charsets.UTF_8)
                } catch (t: Throwable) {
                    return null
                }
                for (line in text.split('\n')) {
                    if (!line.startsWith("finPages=")) continue
                    val value = line.removePrefix("finPages=")
                    if (value.startsWith("@") || value.isEmpty()) continue
                    for (entry in value.split(';')) {
                        val parts = entry.split(':')
                        if (parts.size != 3) continue
                        val page = parts[0].toIntOrNull() ?: continue
                        val sha = parts[2]
                        if (!SHA256_NAME.matches(sha)) continue
                        byPage[page] = sha
                        declared.add(sha)
                    }
                }
            }

            val entries = try {
                generationDir.listFiles()
            } catch (t: Throwable) {
                null
            } ?: return null
            for (entry in entries) {
                val name = entry.name
                if (!name.startsWith("fin_")) continue
                if (!PAGE_PATTERN.matches(name)) return null
                val page = name.substringAfter("fin_").toIntOrNull() ?: return null
                if (name != pageName(page) || !entry.isFile) return null
                val known = byPage[page]
                if (known == null) {
                    val bytes = try {
                        Files.readAllBytes(entry.toPath())
                    } catch (t: Throwable) {
                        return null
                    }
                    val sha = sha256Hex(bytes)
                    byPage[page] = sha
                    declared.add(sha)
                } else {
                    declared.add(known)
                }
            }
            return declared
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

    /**
     * Re-sync a carried page. A hard link shares the already-synced inode, so a failure here is
     * a genuine durability loss, not a weaker platform — the commit must not claim Saved.
     */
    private fun durable(target: File) {
        if (FileJournal.faults.failCarriedPageSyncOnce) {
            FileJournal.faults.failCarriedPageSyncOnce = false
            throw IOException("injected carried-page sync failure")
        }
        FileOutputStream(target, true).use { it.fd.sync() }
    }

    private fun readUtf8(file: File): Read = try {
        when (val m = meta(file)) {
            Meta.Absent -> Read.Absent
            is Meta.Unreadable -> Read.Unreadable(m.reason)
            is Meta.Present -> if (!m.attrs.isRegularFile) {
                Read.Unreadable("not a regular file: ${file.name}")
            } else {
                val bytes = Files.readAllBytes(file.toPath())
                PassJournal.Work.bytesRead.addAndGet(bytes.size.toLong())
                PassJournal.Work.reads.incrementAndGet()
                // r61-C (H10): strict UTF-8 — malformed raw bytes never decode via replacement
                // characters into a text whose hash happens to match an old witness.
                val decoder = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                try {
                    val text = decoder.decode(java.nio.ByteBuffer.wrap(bytes)).toString()
                    Read.Ok(text, bytes)
                } catch (_: java.nio.charset.CharacterCodingException) {
                    Read.Unreadable("malformed UTF-8: ${file.name}")
                }
            }
        }
    } catch (t: Throwable) {
        Read.Unreadable(t.javaClass.simpleName)
    }

    /**
     * Directory fsync. The rename is only authoritative once the directory entry is on the
     * plate, so a failure is surfaced to the caller (a staging failure refuses the switch, a
     * parent failure after the switch classifies the outcome as Indeterminate).
     */
    private fun fsyncDir(dir: File) {
        if (FileJournal.faults.failStagingDirFsyncOnce && dir.name.endsWith(STAGING_SUFFIX)) {
            FileJournal.faults.failStagingDirFsyncOnce = false
            throw IOException("injected staging directory fsync failure")
        }
        if (FileJournal.faults.failParentDirFsyncOnce && !dir.name.endsWith(STAGING_SUFFIX)) {
            FileJournal.faults.failParentDirFsyncOnce = false
            throw IOException("injected parent directory fsync failure")
        }
        FileChannel.open(dir.toPath(), java.nio.file.StandardOpenOption.READ).use { ch -> ch.force(true) }
    }

    /**
     * Witness payload (v2): the DURABLE generation number, the image digest, `sha:length` of
     * every page this generation carries, and a checksum over the whole description, so a
     * truncated or edited witness is detectable on its own.
     */
    private fun witnessFor(
        generation: Long,
        imageText: String,
        pageShas: Map<Int, String>,
        indexMarker: String? = null
    ): String {
        val head = buildString {
            append("witness v2\n")
            append("gen=").append(generation).append('\n')
            append("rev=").append(generation).append('\n')
            append("image=").append(sha256Hex(imageText)).append('\n')
            if (indexMarker != null) {
                val marker = indexMarker.removePrefix("@")
                append("index=").append(marker).append('\n')
            } else {
                for ((page, sha) in pageShas.toSortedMap()) append("page=").append(page)
                    .append(':').append(sha).append('\n')
            }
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
