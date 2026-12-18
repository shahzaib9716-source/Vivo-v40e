package com.sentra.helper

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.Collections
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.TreeMap

/**
 * P0-04 / r58-A: the durable pass journal — ONE authoritative TRANSACTIONAL FILE store.
 *
 * History of the boundary: the v1 journal was a bag of individual preference keys; r57-A
 * isolated it into its own preference file; review 55 (E1) still found the preference itself
 * untrustworthy — a commit is compare-then-write under instance-local locks, a memory-first
 * platform exposes REJECTED writes to the next reader, and two instances could interleave.
 *
 * r58-A: the journal state lives in a REAL transactional file store ([FileJournal]) under
 * `context.filesDir/sentra_journal/` and nowhere else. Every mutation is a SESSION: an
 * OS-level exclusive lock ([FileChannel.lock]) held around the WHOLE read → validate →
 * mutate → write → fsync sequence, so every writer (START, finish, reconcile, history,
 * break, claim, acknowledgement, import) acts on the one authoritative image and two
 * processes cannot interleave. A commit is temp file + fsync + atomic rename (+ directory
 * fsync, where reachable), and only then does the caller see success — a rejected or failed
 * commit leaves the durable bytes and every subsequent decision exactly as they were; the
 * confirmed memory image of the old design is GONE (there is nothing to run ahead).
 *
 * Durability witnesses: `witness.txt` (refreshed by every commit) proves the store was
 * INITIALIZED — an image deleted while the witness survives is DAMAGED, never a fresh
 * install, and refuses every write (E6). The finalized-evidence pages (`fin_<n>`) are
 * vouched for by a per-page integrity manifest inside the image.
 *
 * Layout of the authoritative image (`image.v3`, a versioned line grammar):
 *  - `boot` / `seq` / `last` — the id source, SEPARATE from the ordering guarantee `last`;
 *    reserved together with the START, so identity never outruns a failed START;
 *  - `pending` — the START marker (id + stamp; stamp 0 = unknown), always a member of `res`;
 *  - `res` / `retired` — ACTIVE reservations vs. historical interruption evidence (E2):
 *    acknowledgement moves the id from `res` to `retired` irreversibly; a retired id is
 *    never reopened (not warm, not cold, not by an explicit [begin]);
 *  - `finPages` — the integrity manifest of the finalized-evidence pages; the fin map is
 *    never trimmed, so the very first id stays a recognized duplicate forever;
 *  - `history` — the ring log, committed with the completion;
 *  - `count` / `countEver` / `schema` / `legacy` — credit and its provenance;
 *  - `noted` / delivery group — acknowledgement and delivery watermarks.
 *
 * Upgrade (E4): when the file store is genuinely uninitialized, the PREVIOUS authoritative
 * record — the pinned predecessor's `journal_v2` blob in `sentra_journal` (or, older, in
 * `sentra_guard`), fin map included — is migrated whole; only after that does the flat-key
 * fallback apply. A required group that cannot be read refuses the adoption (E5) until the
 * fault clears.
 */
object PassJournal {

    private const val TAG = "SentraJournal"

    /**
     * r58-A (E4): the PINNED PREDECESSOR's authoritative blob key — where 789594d-era builds
     * kept the journal (`sentra_journal` prefs; older builds in `sentra_guard`). Migration
     * reads it when the file store is uninitialized; it is never the live authority anymore.
     */
    internal const val KEY_BLOB = "journal_v2"

    /** The journal's own preference file of the pinned predecessor (migration source). */
    internal const val JOURNAL_FILE = SafeStore.JOURNAL_FILE

    /** r58-A: grammar generations — the strict live record vs. the pinned predecessor's. */
    internal const val MAGIC_V3 = "3"
    internal const val MAGIC_V2 = "1"

    // Mirrors kept for pre-audit readers / the dashboard. Written in the SAME commit.
    internal const val KEY_BOOT = "pass_boot"
    internal const val KEY_SEQ = "pass_seq"
    internal const val KEY_START_ID = "pass_start_id"
    internal const val KEY_START_MS = "pass_start_ms"
    internal const val KEY_DONE_ID = "pass_done_id"
    internal const val KEY_DONE_MS = "pass_done_ms"
    internal const val KEY_DONE_SOURCE = "pass_done_source"
    internal const val KEY_DONE_KIND = "pass_done_kind"
    internal const val KEY_DONE_ACTION = "pass_done_action"
    internal const val KEY_DONE_TITLE = "pass_done_title"
    internal const val KEY_DONE_BODY = "pass_done_body"
    internal const val KEY_DONE_LINE = "pass_done_line"
    internal const val KEY_DONE_CLASS = "pass_done_class"
    internal const val KEY_DONE_CREDIT = "pass_done_credit"
    internal const val KEY_ALERT_STATE_ID = "pass_alert_state_id"
    internal const val KEY_ALERT_POSTED_ID = "pass_alert_posted_id"
    internal const val KEY_DELIVERY_ID = "pass_delivery_id"
    internal const val KEY_DELIVERY_STATE = "pass_delivery_state"
    internal const val KEY_DELIVERY_ATTEMPTS = "pass_delivery_attempts"
    internal const val KEY_LAST_HEALTH = "pass_last_health"
    internal const val KEY_LAST_LOG_MONO = "pass_last_log_mono"
    internal const val KEY_LEGACY_COUNT = "legacy_fix_count"
    internal const val KEY_COUNT_SCHEMA = "count_schema"
    internal const val KEY_CREDIT_IDS = "pass_credit_ids"
    internal const val KEY_INTERRUPT_NOTED = "pass_interrupt_noted_id"

    /*
     * r56-A (RC3): finalized-identity evidence is PERMANENT — the fin map is never trimmed,
     * so a replay of the very first id after any number of newer passes is still a recognized
     * duplicate (the old 4,096-entry eviction window re-credited evicted ids).
     *
     * r58-A (E1/E6): the evidence lives in its own fin PAGE FILES next to the authoritative
     * image (`fin_<n>`, one transaction per session, same failure modes). The image carries a
     * per-page integrity MANIFEST (`finPages=page:entries:sha256;...`), so a torn, deleted or
     * foreign page is REFUSED (fail closed) instead of silently shrinking the evidence — and
     * a commit still pays for only the page(s) whose entries changed.
     */

    /**
     * r59-B (F13): work instrumentation. Bytes, digests, parsed/sorted entries and named
     * operation latency are measured directly, so the fin-cost tests assert real WORK rather
     * than inferring it from file sizes. Test-only reset; inert counters in production.
     */
    object Work {
        val bytesRead = java.util.concurrent.atomic.AtomicLong()
        val bytesWritten = java.util.concurrent.atomic.AtomicLong()
        val backupBytesWritten = java.util.concurrent.atomic.AtomicLong()
        val digests = java.util.concurrent.atomic.AtomicLong()
        val entriesParsed = java.util.concurrent.atomic.AtomicLong()
        val entriesSorted = java.util.concurrent.atomic.AtomicLong()
        val pagesLoaded = java.util.concurrent.atomic.AtomicLong()
        /** r61-D (H13): page/metadata file reads, hard-link carries and byte-copy fallbacks. */
        val reads = java.util.concurrent.atomic.AtomicLong()
        val links = java.util.concurrent.atomic.AtomicLong()
        val copies = java.util.concurrent.atomic.AtomicLong()
        val calls = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()
        val latencyNanos = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()

        fun resetForTests() {
            bytesRead.set(0); bytesWritten.set(0); backupBytesWritten.set(0); digests.set(0)
            entriesParsed.set(0); entriesSorted.set(0); pagesLoaded.set(0)
            reads.set(0); links.set(0); copies.set(0)
            calls.clear(); latencyNanos.clear()
        }

        fun <T> timed(op: String, block: () -> T): T {
            val t0 = System.nanoTime()
            try {
                return block()
            } finally {
                calls.computeIfAbsent(op) { java.util.concurrent.atomic.AtomicLong() }.incrementAndGet()
                latencyNanos.computeIfAbsent(op) { java.util.concurrent.atomic.AtomicLong() }
                    .addAndGet(System.nanoTime() - t0)
            }
        }
    }

    /**
     * r59-B (F13): a fin page holds at most this many entries. Page identity is the id block,
     * so the shard grows with subsequent ids instead of carrying the whole history forever.
     */
    internal const val FIN_PAGE_MAX = 128

    /** r61-D (H13): packed authenticated fin metadata file inside a generation. */
    internal const val FIN_TREE_FILE = "finmeta"

    /** Legged shard count of the predecessor's preference layout (0..FIN_SHARDS-1). */
    internal const val FIN_SHARDS = 32

    /** Fin page file stem inside the journal directory (r58-A; formerly a prefs key family). */
    internal fun finPageName(page: Int): String = "fin_$page"

    /**
     * r59-B (F13): page by ID BLOCK, not modulo. Every page carries at most [FIN_PAGE_MAX]
     * contiguous ids, so its size is bounded by construction; the page count grows with the
     * id space instead of any one shard growing without bound.
     */
    internal fun finShardOf(id: Long): Int = ((id - 1L) / FIN_PAGE_MAX).toInt()

    /**
     * r60-A (G4): page keys are Ints in the file/witness grammar, so the largest id this build
     * may ever RESERVE is the last id of page [Int.MAX_VALUE] — 2^38. Allocation refuses above
     * it (never a narrowed negative page key), and the boundary id itself still round-trips.
     */
    internal const val MAX_FIN_ID: Long = (Int.MAX_VALUE.toLong() + 1L) * FIN_PAGE_MAX

    /** Page ownership of the flat predecessor layout (generation zero): id modulo 32. */
    internal fun legacyFinShardOf(id: Long): Int = (id % FIN_SHARDS).toInt()

    /** Sequence room per boot. Far above any plausible number of passes in one process. */
    private const val BOOT_SPAN = 1_000_000L

    /**
     * r61-A (H3): the largest boot whose `boot * BOOT_SPAN + seq + 1` cannot overflow Long.
     * Sequence seeds outside `0 until BOOT_SPAN` or above this bound are normalized/rejected
     * before any multiplication or addition.
     */
    private val MAX_BOOT: Long = (Long.MAX_VALUE - BOOT_SPAN) / BOOT_SPAN

    /** Consecutive-equivalent healthy passes are only re-recorded after this much elapsed time. */
    const val OK_LOG_THROTTLE_MS = 60_000L

    /**
     * r57-A (D6): the payload-digest format version (see [digestOf]).
     * r58-B (E7): bumped to `v3` — the v2 encoding was AMBIGUOUS (unseparated list joins, no
     * null marker, the log/force flags missing), so equal digests did not mean equal payloads.
     * v2 stays recognized and is recomputed for comparison, so upgraded records keep detecting
     * conflicts. Only an unversioned (pre-r57 FNV) digest is unknown-payload evidence.
     */
    private const val DIGEST_VERSION = "v3"

    /** r58-B (E7): the previous, still-comparable digest generation. */
    private const val DIGEST_VERSION_V2 = "v2"

    /** Health classes of a pass, for transition-aware throttling. */
    enum class HealthClass { HEALTHY, WARNING, UNKNOWN }

    data class StartMarker(val id: Long, val startedMs: Long)

    /**
     * r54-b: the DELIVERY state of the newest publication attempt. `posted` alone could not
     * tell "the user saw it" from "no notification manager existed" or "the call threw", and a
     * rejected posted-marker then retried the same alert forever.
     */
    enum class DeliveryState { NONE, ATTEMPTED, ACCEPTED, FAILED, UNCONFIRMED }

    data class Delivery(
        val id: Long = 0L,
        val state: DeliveryState = DeliveryState.NONE,
        val attempts: Int = 0,
        /** r61-B (H5): this delivery belongs to an unsaved (reserved) diagnostic, not a completion. */
        val unsaved: Boolean = false,
        /** r62-B (I6): the outcome was posted, but its durable persistence stayed unconfirmed. */
        val durabilityUnconfirmed: Boolean = false
    ) {
        val pending: Boolean get() = state == DeliveryState.ATTEMPTED ||
            state == DeliveryState.FAILED || state == DeliveryState.UNCONFIRMED
    }

    /** r61-B (H5): identity-less / invalid historical delivery evidence, kept separate. */
    data class DeliveryDiagnostic(
        val id: Long,
        val state: DeliveryState,
        val attempts: Int
    )

    /** Recovery gives up after this many delivery attempts for one pass. */
    const val MAX_DELIVERY_ATTEMPTS = 3

    data class Completion(
        val id: Long,
        val completedMs: Long,
        val source: String,
        val kind: String,
        val action: String,
        val title: String,
        val body: String,
        val line: String,
        val healthClass: HealthClass,
        val credited: Boolean
    )

    /* ------------------------------------------------------------------ state model */

    private sealed class Count {
        object Absent : Count()
        object Unknown : Count()
        data class Value(val n: Int) : Count()
        /** Evidence that exists but does not parse: keep the raw text instead of resetting it. */
        data class Malformed(val raw: String) : Count()
    }

    /** r59-B (F7): durable ownership lease for an in-progress START. */
    private data class OwnerLease(val token: String, val leaseUntilMs: Long)

    private data class Snap(
        val boot: Long = 0L,
        val seq: Long = 0L,
        val lastId: Long = 0L,
        val schema: Int = 0,
        /** null = provenance unreadable / never initialised. */
        val legacy: Int? = null,
        val legacyKnown: Boolean = false,
        val count: Count = Count.Absent,
        val countEver: Boolean = false,
        val pending: StartMarker? = null,
        val startMalformed: Boolean = false,
        /**
         * r56-A (RC3): ids whose START is durably confirmed and that have not completed yet.
         * A completion is only credited for an id that is a member — an id comparison against
         * the newest record is not membership evidence.
         */
        val reserved: Set<Long> = emptySet(),
        /**
         * r58-A (E2): RETIRED ids — historical interruption evidence, active-never-again.
         * Disjoint from [reserved] by construction and by grammar; an acknowledgement moves
         * the id here irreversibly and no writer (explicit [begin] included) reopens it.
         */
        val retired: Set<Long> = emptySet(),
        /** r59-B (F7): durable owner token + lease per outstanding START id. */
        val ownership: Map<Long, OwnerLease> = emptyMap(),
        val completed: Completion? = null,
        val doneMalformed: Boolean = false,
        /** r56-A (RC3) → r58-B (E12): permanent evidence, indexed by page (see [FinIndex]). */
        val fin: FinIndex = FinIndex.EMPTY,
        /**
         * r56-A (RM6): ids adopted from legacy `pass_credit_ids` — known finalized, payload
         * unknown, so any replay is a duplicate without a byte comparison.
         */
        val finLegacy: Set<Long> = emptySet(),
        val dedupKnown: Boolean = true,
        val history: List<String> = emptyList(),
        val historyKnown: Boolean = true,
        val interruptNoted: Long = 0L,
        val alertState: Long = 0L,
        val alertPosted: Long = 0L,
        val delivery: Delivery = Delivery(),
        val deliveryDiagnostic: DeliveryDiagnostic? = null,
        val lastHealth: HealthClass? = null,
        val lastLogMono: Long = 0L,
        /**
         * r56-A (RM9): persisted "the stable streak is broken" — set by an unsuccessful
         * finalization where storage permits, consumed by the next recorded line. Survives a
         * process reset, unlike the in-process [streakBroken] flag.
         */
        val streakBreak: Boolean = false,
        /** Completion stamp as the legacy readers see it; survives a store with no record. */
        val lastRunMs: Long = 0L,
        val creditId: Long = 0L
    )

    /**
     * The result of one AUTHORITATIVE read (E1): the live files, decoded and validated, under
     * the session lock. There is no cached confirmed state — a fault is retried by re-reading,
     * never papered over by memory, and an Invalid record refuses every mutation (fail closed).
     */
    private sealed class Load {
        data class Ok(
            val state: Snap,
            /** r58-B (E12): the fin PAGE sha256s this state was decoded from (diff baseline). */
            val pageShas: Map<Int, String> = emptyMap(),
            /**
             * True when the state was MIGRATED from a predecessor record (the page FILES do
             * not exist yet) — the first commit writes every populated page, once.
             */
            val migratedFromBlob: Boolean = false,
            /**
             * r59-A (F1): the generation this state was read from; null = the flat predecessor
             * layout (its pages cannot be linked forward). The next commit publishes above it.
             */
            val generation: Long? = null
        ) : Load()
        object Unreadable : Load()
        data class Invalid(val reason: String) : Load()
    }

    /* ------------------------------------------------------------------ identity */

    /**
     * r60-B (G9): the CROSS-INSTANCE ownership contract.
     *
     * A START carries an owner token and a lease in the journal image. Liveness is proved by
     * an OS file lock on `owners/<token>` that the owner takes when the token is minted and
     * holds until it dies: the kernel releases it on process death, and a probe from ANY other
     * classloader (same PID) or another JVM observes a held lock. Consequently
     *   - a live owner is live regardless of elapsed time (the lease field is informational);
     *   - a dead owner is detectable immediately, with no timeout guessing;
     *   - mutations are fenced on the durable token: a foreign context may neither begin nor
     *     finalize a pass whose durable owner is live, and takes over only once it is dead.
     * An unreadable liveness probe fails closed (treated as alive): never retire on doubt.
     */
    private const val OWNER_LEASE_MS = 120_000L
    private const val OWNER_DIR = "owners"
    private const val JVM_OWNER_REGISTRY = "com.sentra.helper.ownerLocks.v1"
    private const val JVM_PROBE_CHANNELS = "com.sentra.helper.ownerProbes.v1"
    private val ownerLock = Any()
    private var processEpoch = 0
    private val localOwnerTokens: MutableSet<String> = ConcurrentHashMap.newKeySet()
    /** r61-C (H8): one owner handle per reservation (never the Context as credential). */
    private data class ReservationOwner(
        val epoch: Int,
        val token: String,
        val id: Long,
        val dirKey: String
    )
    private val contextReservations = Collections.synchronizedMap(
        WeakHashMap<Context, MutableMap<String, ReservationOwner>>()
    )
    /** Tokens whose durable lease removal commit failed — retried safely by the same Context. */
    private val pendingReleaseTokens = Collections.synchronizedMap(
        WeakHashMap<Context, MutableMap<String, String>>()
    )
    private val flightContexts = ConcurrentHashMap<Long, Context>()

    private class HeldOwnerLock(val dir: File, val file: File, val raf: RandomAccessFile, val lock: FileLock)
    private val heldOwnerLocks = ConcurrentHashMap<String, HeldOwnerLock>()
    private sealed class OwnerResult {
        data class Acquired(val token: String) : OwnerResult()
        data class Failed(val reason: String) : OwnerResult()
    }

    /**
     * r61-A (H4): a JVM-wide registry shared across classloaders/instances. A same-process
     * isolated reader must see a held owner lock WITHOUT opening/closing another channel on
     * the token file: on Linux/Java, closing any channel for the same file can release the
     * process-scoped fcntl lock held by another instance (letting a foreign JVM finalize).
     */
    @Suppress("UNCHECKED_CAST")
    private fun sharedMap(key: String): MutableMap<String, Any> = synchronized(System.getProperties()) {
        val props = System.getProperties()
        val existing = props[key]
        if (existing is MutableMap<*, *>) {
            existing as MutableMap<String, Any>
        } else {
            ConcurrentHashMap<String, Any>().also { props[key] = it }
        }
    }

    private fun ownerKey(dir: File, token: String): String {
        val file = File(File(dir, OWNER_DIR), token)
        return try { file.canonicalPath } catch (_: Throwable) { file.absolutePath }
    }

    private fun dirKey(dir: File): String = try { dir.canonicalPath } catch (_: Throwable) { dir.absolutePath }

    private fun dirMetadata(file: File): Int {
        // 1 = directory, 0 = confirmed absent, -1 = inaccessible/contradictory.
        return try {
            val attrs = java.nio.file.Files.readAttributes(
                file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java
            )
            if (attrs.isDirectory) 1 else -1
        } catch (_: java.nio.file.NoSuchFileException) {
            0
        } catch (_: Throwable) {
            -1
        }
    }

    private fun ensureOwnerDirectory(dir: File): String? {
        val owners = File(dir, OWNER_DIR)
        when (dirMetadata(owners)) {
            1 -> return null
            0 -> {
                if (!owners.mkdirs() && dirMetadata(owners) != 1) {
                    return "owner directory not creatable"
                }
                if (dirMetadata(owners) != 1) return "owner directory unavailable"
                return null
            }
            else -> return "owner path is not a directory"
        }
    }

    private fun acquireOwnerLock(dir: File, token: String): OwnerResult {
        ensureOwnerDirectory(dir)?.let { return OwnerResult.Failed(it) }
        val owners = File(dir, OWNER_DIR)
        val file = File(owners, token)
        var raf: RandomAccessFile? = null
        try {
            raf = RandomAccessFile(file, "rw")
            val lock = raf.channel.lock()
            heldOwnerLocks[token] = HeldOwnerLock(dir, file, raf, lock)
            synchronized(sharedMap(JVM_OWNER_REGISTRY)) {
                sharedMap(JVM_OWNER_REGISTRY)[ownerKey(dir, token)] = "held"
            }
            return OwnerResult.Acquired(token)
        } catch (t: Throwable) {
            try { raf?.close() } catch (_: Throwable) {}
            try { file.delete() } catch (_: Throwable) {}
            return OwnerResult.Failed("owner lock unavailable: ${t.javaClass.simpleName}")
        }
    }

    private fun releaseOwnerLock(token: String) {
        val held = heldOwnerLocks.remove(token) ?: return
        try { held.lock.release() } catch (_: Throwable) {}
        try { held.raf.close() } catch (_: Throwable) {}
        try { held.file.delete() } catch (_: Throwable) {}
        synchronized(sharedMap(JVM_OWNER_REGISTRY)) {
            sharedMap(JVM_OWNER_REGISTRY).remove(ownerKey(held.dir, token))
        }
        localOwnerTokens.remove(token)
    }

    private fun handleKey(dir: File, id: Long): String = "${dirKey(dir)}#$id"

    /** Acquire (or reuse) THIS Context's own owner handle for one reservation [id]. */
    private fun acquireOwnerHandle(context: Context, dir: File, id: Long): OwnerResult =
        synchronized(ownerLock) {
            val key = dirKey(dir)
            val hkey = "${key}#$id"
            val existing = contextReservations[context]?.get(hkey)
            if (existing != null && existing.epoch == processEpoch && existing.dirKey == key) {
                val held = heldOwnerLocks[existing.token]
                if (held != null && ensureOwnerDirectory(dir) == null) {
                    synchronized(sharedMap(JVM_OWNER_REGISTRY)) {
                        sharedMap(JVM_OWNER_REGISTRY)[ownerKey(dir, existing.token)] = "held"
                    }
                    return OwnerResult.Acquired(existing.token)
                }
                releaseOwnerLock(existing.token)
                contextReservations[context]?.remove(hkey)
            }
            val token = "${android.os.Process.myPid()}-${UUID.randomUUID()}"
            return when (val acquired = acquireOwnerLock(dir, token)) {
                is OwnerResult.Acquired -> {
                    localOwnerTokens.add(token)
                    contextReservations.getOrPut(context) { HashMap() }[hkey] =
                        ReservationOwner(processEpoch, token, id, key)
                    pendingReleaseTokens[context]?.remove(hkey)
                    acquired
                }
                is OwnerResult.Failed -> acquired
            }
        }

    /** The per-reservation token only if THIS context holds its live lock in this exact dir. */
    private fun existingOwnerHandle(context: Context, dir: File, id: Long): String? =
        synchronized(ownerLock) {
            val key = dirKey(dir)
            val hkey = "${key}#$id"
            val existing = contextReservations[context]?.get(hkey) ?: return null
            if (existing.epoch != processEpoch || existing.dirKey != key) return null
            val held = heldOwnerLocks[existing.token] ?: return null
            if (dirKey(held.dir) != key) return null
            if (ensureOwnerDirectory(dir) != null) return null
            synchronized(sharedMap(JVM_OWNER_REGISTRY)) {
                sharedMap(JVM_OWNER_REGISTRY)[ownerKey(dir, existing.token)] = "held"
            }
            existing.token
        }

    /** Close the local handle for [id] (if any), even when its directory lookup failed. */
    private fun closeOwnerHandle(context: Context, dir: File?, id: Long): String? =
        synchronized(ownerLock) {
            val map = contextReservations[context] ?: return null
            val hkey = if (dir != null) {
                "${dirKey(dir)}#$id"
            } else {
                map.entries.firstOrNull { it.value.id == id }?.key ?: return null
            }
            val existing = map.remove(hkey) ?: return null
            releaseOwnerLock(existing.token)
            if (existing.epoch == processEpoch &&
                (dir == null || existing.dirKey == dirKey(dir))
            ) existing.token else null
        }

    private fun clearPendingRelease(context: Context, key: String) {
        synchronized(ownerLock) {
            pendingReleaseTokens[context]?.remove(key)
        }
    }

    /** r62-B (I7): authoritative evidence says [id]'s active reservation has concluded. */
    private fun reservationConcluded(st: Snap, id: Long): Boolean =
        id > 0L && id !in st.reserved && st.pending?.id != id && st.ownership[id] == null &&
            (st.completed?.id == id || st.fin.get(id) != null || id in st.finLegacy ||
                id in st.retired)

    /**
     * r62-B (I7): close local owner handles whose reservation [reservationConcluded] proves
     * concluded, even when the concluding commit's acknowledgement was indeterminate or the
     * conclusion was observed by reconcile/duplicate replay. Unrelated live handles stay open.
     */
    private fun releaseConcludedLocalHandles(context: Context, dir: File, st: Snap) {
        val key = dirKey(dir)
        synchronized(ownerLock) {
            val map = contextReservations[context] ?: return
            for ((hkey, handle) in map.toList()) {
                if (handle.epoch != processEpoch || handle.dirKey != key) continue
                if (!reservationConcluded(st, handle.id)) continue
                map.remove(hkey)
                releaseOwnerLock(handle.token)
                flightContexts.remove(handle.id)
                if (inFlightId == handle.id) inFlightId = 0L
            }
        }
    }

    /** After a durable commit, close handles whose reservation concluded in that commit. */
    private fun releaseConcludedHandles(
        context: Context,
        dir: File,
        before: Snap,
        after: Snap
    ) {
        val ids = (before.ownership.keys - after.ownership.keys) + (after.retired - before.retired)
        if (ids.isEmpty()) return
        for (id in ids) {
            flightContexts.remove(id)
            if (inFlightId == id) inFlightId = 0L
        }
        val key = dirKey(dir)
        synchronized(ownerLock) {
            val map = contextReservations[context] ?: return
            for (id in ids) {
                val hkey = "${key}#$id"
                val handle = map[hkey] ?: continue
                val oldLease = before.ownership[id]
                if (oldLease == null || oldLease.token == handle.token || id in after.retired) {
                    map.remove(hkey)
                    releaseOwnerLock(handle.token)
                }
            }
        }
    }

    /** Close cached foreign-owner probes whose token files have disappeared. */
    private fun pruneOwnerProbes() {
        val probes = sharedMap(JVM_PROBE_CHANNELS)
        synchronized(probes) {
            val iterator = probes.entries.iterator()
            while (iterator.hasNext()) {
                val entry = iterator.next()
                val raf = entry.value as? RandomAccessFile ?: continue
                val exists = try {
                    java.nio.file.Files.readAttributes(
                        File(entry.key).toPath(),
                        java.nio.file.attribute.BasicFileAttributes::class.java
                    ).isRegularFile
                } catch (_: java.nio.file.NoSuchFileException) {
                    false
                } catch (_: Throwable) {
                    true                         // unavailable metadata is not proof of death
                }
                if (!exists) {
                    iterator.remove()
                    try { raf.close() } catch (_: Throwable) {}
                }
            }
        }
    }

    private fun tokenAlive(dir: File, token: String): Boolean {
        val key = ownerKey(dir, token)
        // Same JVM (including another classloader/instance): the shared registry proves the
        // lock is held without opening/closing the token file.
        synchronized(sharedMap(JVM_OWNER_REGISTRY)) {
            if (sharedMap(JVM_OWNER_REGISTRY).containsKey(key)) return true
        }
        // Retain a probe only while its owner file exists and another process holds its lock.
        // Normal completion deletes that file, so every absent-file path must also close it.
        val probes = sharedMap(JVM_PROBE_CHANNELS)
        fun discardProbe() {
            synchronized(probes) {
                val raf = probes.remove(key) as? RandomAccessFile
                try { raf?.close() } catch (_: Throwable) {}
            }
        }
        val owners = File(dir, OWNER_DIR)
        when (dirMetadata(owners)) {
            1 -> Unit
            0 -> {
                discardProbe()
                return false                           // confirmed absent lock directory: no holder
            }
            else -> return true                         // unavailable/contradictory metadata: unknown
        }
        val file = File(owners, token)
        val attrs = try {
            java.nio.file.Files.readAttributes(
                file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java
            )
        } catch (_: java.nio.file.NoSuchFileException) {
            discardProbe()
            return false
        } catch (_: Throwable) {
            return true                         // unavailable metadata is unknown, not death
        }
        if (!attrs.isRegularFile) return true   // contradictory metadata: fail closed as alive
        val raf = synchronized(probes) {
            val existing = probes[key]
            if (existing is RandomAccessFile) existing
            else try {
                RandomAccessFile(file, "rw").also { probes[key] = it }
            } catch (_: Throwable) {
                return true
            }
        }
        return try {
            val lock = try {
                raf.channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                return true
            } catch (_: Throwable) {
                return true
            }
            if (lock == null) true
            else {
                try { lock.release() } catch (_: Throwable) {}
                // The probe acquired the lock, proving the owner dead. Close and forget this
                // channel now; retaining one per dead reservation leaks descriptors forever.
                discardProbe()
                false
            }
        } catch (_: Throwable) {
            true
        }
    }

    /** Is [id]'s durable reservation owned by a LIVE owner in [dir]? */
    private fun ownerLive(st: Snap, id: Long, dir: File): Boolean {
        val lease = st.ownership[id] ?: return false
        return tokenAlive(dir, lease.token)
    }

    /** The pass currently executing in THIS process (0 = none). Hint only; ownership is durable. */
    @Volatile
    var inFlightId: Long = 0L
        private set

    fun markInFlight(id: Long) { inFlightId = id }
    fun markInFlight(context: Context, id: Long) {
        inFlightId = id
        flightContexts[id] = context
    }
    fun clearInFlight(id: Long) {
        if (inFlightId == id) inFlightId = 0L
        flightContexts.remove(id)?.let { releaseOwnership(it, id) }
    }
    fun clearInFlight(context: Context, id: Long) {
        if (inFlightId == id) inFlightId = 0L
        flightContexts.remove(id)
        releaseOwnership(context, id)
    }

    /** Explicit owner termination: drop this owner's durable lease for [id]. */
    fun releaseOwnership(context: Context, id: Long): Boolean {
        if (inFlightId == id) inFlightId = 0L
        flightContexts.remove(id)
        val dir = FileJournal.dir(context)
        var handleToken: String? = null
        var pendingToken: String? = null
        var releaseKey: String? = dir?.let { handleKey(it, id) }
        synchronized(ownerLock) {
            val reservations = contextReservations[context]
            val pendings = pendingReleaseTokens[context]
            if (releaseKey == null) {
                releaseKey = reservations?.entries?.firstOrNull { it.value.id == id }?.key
                    ?: pendings?.keys?.firstOrNull { it.endsWith("#$id") }
            }
            handleToken = releaseKey?.let { key -> reservations?.get(key) }
                ?.takeIf { it.epoch == processEpoch &&
                    (dir == null || it.dirKey == dirKey(dir)) }
                ?.token
            pendingToken = releaseKey?.let { key -> pendings?.get(key) }
        }
        // Abandon execution BEFORE acquiring the journal session: a lock OR directory failure
        // must not leave a live owner behind. A retry uses the remembered token for cleanup.
        closeOwnerHandle(context, dir, id)
        if (handleToken != null && releaseKey != null) {
            synchronized(ownerLock) {
                pendingReleaseTokens.getOrPut(context) { HashMap() }[releaseKey!!] = handleToken!!
            }
        }
        val token = handleToken ?: pendingToken
        return when (val outer = FileJournal.withSession(context) { session ->
            val key = handleKey(session.dir, id)
            if (token == null) return@withSession true
            when (val load = loadState(context, session)) {
                is Load.Ok -> {
                    val lease = load.state.ownership[id] ?: run {
                        clearPendingRelease(context, key)
                        return@withSession true
                    }
                    if (lease.token != token) {
                        clearPendingRelease(context, key)
                        return@withSession true
                    }
                    val next = load.state.copy(ownership = load.state.ownership - id)
                    if (commit(context, session, load, next) == Tx.Saved) {
                        clearPendingRelease(context, key)
                        true
                    } else false
                }
                else -> false
            }
        }) {
            is FileJournal.SessionResult.Locked -> outer.value
            is FileJournal.SessionResult.Unavailable -> false
        }
    }

    /** Test seam: simulate a cold process (every journaled process flag dies). */
    fun resetProcessForTests() {
        inFlightId = 0L
        streakBroken = false
        recordedInProcess = false
        synchronized(ownerLock) {
            processEpoch++
            localOwnerTokens.clear()
            contextReservations.clear()
            pendingReleaseTokens.clear()
            for (token in heldOwnerLocks.keys.toList()) releaseOwnerLock(token)
        }
        flightContexts.clear()
    }

    /** Test seam kept from v1: identity lives durably now, so this is a process restart. */
    fun resetIdentityForTests() = resetProcessForTests()

    sealed class StartResult {
        data class Started(val id: Long, val startedMs: Long) : StartResult()
        data class Refused(val reason: String) : StartResult()
    }

    /**
     * Reserve identity AND ordering AND the START inside ONE session (E3): the allocation is
     * decided from the authoritative image INSIDE the exclusive lock and persisted by the
     * same atomic rename — a contending writer waits for the lock and derives from the
     * winner's committed state, so identical ids cannot be handed out, with or without warm
     * caches, latches or resets. Refuses (fail closed) when the ordering state cannot be
     * read — a reused or invented id is worse than no id.
     */
    fun startPass(context: Context, startedMs: Long): StartResult =
        Work.timed("start") { startPassImpl(context, startedMs) }

    private fun startPassImpl(context: Context, startedMs: Long): StartResult =
        when (val outer = FileJournal.withSession(context) { session ->
            when (val load = loadState(context, session)) {
                Load.Unreadable -> StartResult.Refused("journal unreadable")
                is Load.Invalid -> StartResult.Refused(load.reason)
                is Load.Ok -> {
                    if (!trustPages(load.state)) return@withSession StartResult.Refused("fin evidence invalid")
                    val id = allocate(load.state)
                        ?: return@withSession StartResult.Refused("ordering state unreadable")
                    // r61-A (H4) / r61-C (H8): acquiring a per-reservation owner handle is a
                    // typed prerequisite of START; no handle ⇒ no reserved identity.
                    val ownerToken = when (val owner = acquireOwnerHandle(context, session.dir, id)) {
                        is OwnerResult.Acquired -> owner.token
                        is OwnerResult.Failed -> return@withSession StartResult.Refused(owner.reason)
                    }
                    // r56-A (RM6): the START itself reserves ORDERING durably — boot/seq/last
                    // advance in the SAME commit as the marker, so even a store that loses the
                    // marker cannot hand the id out twice, and a second writer on the same
                    // image allocates above it (the lock, not a cache, fences them).
                    // r58-A (E2): EVERYTHING — the reservation base included — derives from the
                    // RECONCILED snapshot, never from the pre-notice state.
                    val now = nowMs()
                    val reconciled = reconcileInto(load.state, startedMs, now, session.dir)
                    val next = reconciled.copy(
                        pending = StartMarker(id, startedMs),
                        // F7: ONE owner token + lease per START, durable with the marker.
                        ownership = reconciled.ownership +
                            (id to OwnerLease(ownerToken, now + OWNER_LEASE_MS)),
                        // F8: a validated START supersedes a malformed start marker.
                        startMalformed = false,
                        boot = id / BOOT_SPAN,
                        seq = id % BOOT_SPAN,
                        lastId = maxOf(reconciled.lastId, id),
                        reserved = reconciled.reserved + id
                    )
                    when (val c = commit(context, session, load, next)) {
                        Tx.Saved -> {
                            markInFlight(context, id)
                            StartResult.Started(id, startedMs)
                        }
                        Tx.Rejected -> {
                            closeOwnerHandle(context, session.dir, id)
                            StartResult.Refused("start not durable")
                        }
                        is Tx.Indeterminate -> {
                            // r61-C (H8): reconcile the indeterminate START by proposed id
                            // BEFORE returning. If it landed, abandon/retire it (no execution
                            // follows a Refused result); either way its owner handle is closed
                            // so the reservation can never be stranded live in this process.
                            val after = loadState(context, session)
                            if (after is Load.Ok) {
                                val st2 = after.state
                                val landed = (st2.pending?.id == id || id in st2.reserved) &&
                                    (st2.ownership[id]?.token == ownerToken ||
                                        st2.ownership[id] == null)
                                if (landed) {
                                    val abandoned = abandonIds(st2, setOf(id), nowMs())
                                    if (abandoned !== st2) {
                                        commit(context, session, after, abandoned)
                                    }
                                }
                            }
                            closeOwnerHandle(context, session.dir, id)
                            StartResult.Refused("start unconfirmed")
                        }
                    }
                }
            }
        }) {
            is FileJournal.SessionResult.Locked -> outer.value
            is FileJournal.SessionResult.Unavailable -> StartResult.Refused(outer.reason)
        }

    /** v1-shaped allocation: reserves identity, ordering and the START in one commit. 0 = refused. */
    fun nextId(context: Context): Long = when (val r = startPass(context, nowMs())) {
        is StartResult.Started -> r.id
        is StartResult.Refused -> 0L
    }

    /**
     * Next id: above the last reservation, above any marker, self-repairing a corrupt seed from
     * the ordering floor. null = the ordering anchor itself is unusable.
     *
     * r57-A (D3/D9): ordering (boot/seq/last) and UNIQUE IDENTITY (the reservation + finalized
     * evidence) are separate floors; EVERY id-bearing watermark this store adopted raises the
     * floor, so a reused id can never collide with legacy posted/credit evidence.
     */
    private fun allocate(st: Snap): Long? {
        if (!st.dedupKnown) return null
        // The ordering floor: everything this store has durably claimed — reservations, markers,
        // completed records, (RM6) adopted legacy credit evidence, (E2) retired interruption
        // ids, the delivery watermarks AND (r59-A F3) the acknowledgement watermark: an id whose
        // START was acknowledged without its reservation still proves the id was issued.
        val floor = maxOf(
            st.lastId,
            st.pending?.id ?: 0L,
            st.completed?.id ?: 0L,
            st.reserved.maxOrNull() ?: 0L,
            st.retired.maxOrNull() ?: 0L,
            st.fin.lastId,
            st.finLegacy.maxOrNull() ?: 0L,
            st.alertState,
            st.alertPosted,
            st.delivery.id,
            st.deliveryDiagnostic?.id ?: 0L,
            st.interruptNoted
        )
        if (floor < 0L) return null
        // r60-A (G4): the id space is bounded by the Int page keys — refuse BEFORE reserving
        // instead of publishing a generation whose page key narrowed into a negative number.
        if (floor > MAX_FIN_ID) return null
        var seed = st.boot
        var seq = st.seq
        if (seed <= 0L || seed > MAX_BOOT || seq < 0L || seq >= BOOT_SPAN) {
            // Corrupt seed: rebuild it from the highest id this store ever proved.
            seed = floor / BOOT_SPAN + 1L
            seq = floor % BOOT_SPAN
        }
        // r61-A (H3): checked multiplication/addition — never wrap a Long boundary.
        if (seed > (Long.MAX_VALUE - seq - 1L) / BOOT_SPAN) return null
        var candidate = seed * BOOT_SPAN + seq + 1L
        if (candidate <= floor) {
            // The persisted seed/seq lag the floor (a lost identity write): climb above it.
            candidate = floor + 1L
            seed = candidate / BOOT_SPAN
            seq = candidate % BOOT_SPAN
        }
        // r59-A (F3): the floor is a maximum, the sets are membership — a stale seed plus a
        // sparse set can still land ON an occupied id, so climb until the id is provably free.
        var guard = 0
        while (candidate <= floor || candidate in st.reserved || candidate in st.retired ||
            candidate in st.fin || candidate in st.finLegacy || candidate == st.completed?.id
        ) {
            candidate++
            if (++guard > 4_096) break
        }
        if (candidate <= 0L) return null
        if (candidate > MAX_FIN_ID) return null          // checked: no page key can narrow
        return candidate
    }

    /**
     * Persist the START for an already reserved id. False = not durable.
     *
     * r58-A (E2): an acknowledged (retired) or finalized id is NEVER reopened — the decision
     * comes from the authoritative image inside the session lock, so an explicit begin from
     * any writer answers from the same irreversible retirement.
     */
    fun begin(context: Context, id: Long, startedMs: Long): Boolean =
        Work.timed("begin") {
            when (val outer = FileJournal.withSession(context) { session ->
            when (val load = loadState(context, session)) {
                is Load.Ok -> {
                    if (!trustPages(load.state)) return@withSession false
                    // r59-A (F3): RECONCILE FIRST — the requested identity is validated against
                    // the state the transaction will actually commit, never against a snapshot
                    // whose dead reservation is still listed as active.
                    val reconciled = reconcileInto(load.state, startedMs, nowMs(), session.dir)
                    val why = identityRefusal(reconciled, id)
                    if (why != null) {
                        Log.w(TAG, "begin #$id refused: $why")
                        return@withSession false
                    }
                    // r60-A (G5) / r61-C (H8): an ACTIVE reservation belongs to its own
                    // per-reservation owner handle. A foreign live owner is fenced; the SAME
                    // owner's replay is an idempotent no-op (no stamp rewrite, no bytes moved).
                    val lease = reconciled.ownership[id]
                    val leaseLive = lease != null && ownerLive(reconciled, id, session.dir)
                    val myToken = existingOwnerHandle(context, session.dir, id)
                    if (leaseLive && (myToken == null || lease!!.token != myToken)) {
                        Log.w(TAG, "begin #$id refused: a live owner holds the reservation")
                        return@withSession false
                    }
                    if (leaseLive && reconciled.pending?.id == id) {
                        return@withSession if (reconciled == load.state) true
                        else commit(context, session, load, reconciled) == Tx.Saved
                    }
                    // r61-A (H4): owner-handle acquisition is a typed prerequisite of begin.
                    val ownerToken = myToken ?: when (
                        val owner = acquireOwnerHandle(context, session.dir, id)
                    ) {
                        is OwnerResult.Acquired -> owner.token
                        is OwnerResult.Failed -> return@withSession false
                    }
                    val next = reconciled.copy(
                        boot = id / BOOT_SPAN, seq = id % BOOT_SPAN, lastId = id,
                        pending = StartMarker(id, startedMs),
                        // r60-A (G5): the SAME START construction as startPass — a durable
                        // owner lease rides the marker, and a validated START supersedes any
                        // historical malformed-start flag instead of persisting both.
                        ownership = reconciled.ownership +
                            (id to OwnerLease(ownerToken, nowMs() + OWNER_LEASE_MS)),
                        startMalformed = false,
                        reserved = reconciled.reserved + id
                    )
                    when (commit(context, session, load, next)) {
                        Tx.Saved -> true
                        Tx.Rejected -> {
                            if (myToken == null) closeOwnerHandle(context, session.dir, id)
                            false
                        }
                        is Tx.Indeterminate -> {
                            if (myToken == null) closeOwnerHandle(context, session.dir, id)
                            false
                        }
                    }
                }
                else -> false
            }
        }) {
            is FileJournal.SessionResult.Locked -> outer.value
            is FileJournal.SessionResult.Unavailable -> false
        }
        }

    /**
     * r59-A (F3): every way an explicitly requested id can collide with identity the store
     * already holds. Null = the id is free to begin (replacing the START marker of its own
     * still-active reservation is legal — that is the retrigger path — but an id that was
     * reconciled into retirement or already finalized never reopens).
     */
    private fun identityRefusal(st: Snap, id: Long): String? = when {
        id <= 0L -> "not a positive id"
        id > MAX_FIN_ID -> "above the supported id range"
        id < st.lastId -> "below the ordering floor"
        id in st.retired -> "reservation was retired"
        id in st.fin || id in st.finLegacy -> "already finalized"
        id == st.completed?.id -> "already completed"
        else -> null
    }

    /* ------------------------------------------------------------------ finalization */

    data class Finish(
        val id: Long,
        val completedMs: Long,
        val source: String,
        val report: Reporter.PassReport,
        val line: String,
        val healthClass: HealthClass,
        /** The action may earn at most one counter increment. */
        val creditEligible: Boolean,
        /** Persist the line into the visible ring log (transition/throttle decision). */
        val log: Boolean,
        /** Bypass the healthy-pass throttle (unknown/crashed outcomes are always logged). */
        val force: Boolean = false,
        /**
         * r54-b: pass-associated lines committed in the SAME transaction, oldest first
         * (pre-pass probe failure, PASS_EXCEPTION, REVIVE, ...). They used to be pushed
         * independently before/after the pass, so a later writer could bury them and a
         * rejected finalization left them behind as ghosts.
         */
        val extra: List<String> = emptyList(),
        /** r54-b: the boot surface's output line, owned by this same transaction. */
        val bootLine: String? = null
    )

    /** r61-A (H2): typed indeterminate causes preserved through finish and reconcile. */
    enum class IndeterminateCause {
        JOURNAL_UNREADABLE,
        JOURNAL_INVALID,
        DEDUP_UNREADABLE,
        HISTORY_UNREADABLE,
        NOT_ACKNOWLEDGED,
        SESSION_UNAVAILABLE,
        SWITCH_FAILED,
        SWITCH_NOT_LANDED,
        POST_SWITCH_STAT,
        DURABILITY_BARRIER,
        PUBLISHED_UNVERIFIED,
        OTHER
    }

    sealed class FinishResult {
        data class Saved(val credited: Boolean, val count: Int?, val saturated: Boolean = false) :
            FinishResult()

        /** The stored record wins; null when only adopted legacy evidence exists for the id. */
        data class Duplicate(val completion: Completion?) : FinishResult()
        class NotStarted(val reason: String) : FinishResult()
        class Rejected(val reason: String) : FinishResult()

        /** The write may or may not have landed; the confirmed state did NOT advance. */
        class Indeterminate(
            val reason: String,
            val cause: IndeterminateCause = IndeterminateCause.OTHER
        ) : FinishResult()
        data class Conflict(val completion: Completion?) : FinishResult()
    }

    /**
     * Atomically finalize one pass: outcome, completion stamp, credit and history line ride ONE
     * session (one authoritative read, one atomic rename). Nothing is credited or published
     * without it.
     *
     * r56-A (RC1): this is the SOLE writer of pass-bound history lines — the mid-pass extra
     * evidence and the boot surface's output ride every commit path they belong to, and there
     * is no fallback writer anywhere else. r56-A (RC3): a completion requires durable
     * membership in the outstanding reservation set; the digest binds EVERY persisted payload
     * field; finalized identity is permanent evidence. r58-A (E3): the duplicate/membership/
     * cap checks all run against the image INSIDE the lock and persist in the same commit, so
     * two contending writers serialize — the loser answers from the winner's durable outcome.
     */
    fun finish(context: Context, req: Finish): FinishResult {
        return Work.timed("finish") { finishImpl(context, req) }
    }

    private fun finishImpl(context: Context, req: Finish): FinishResult {
        val outer = FileJournal.withSession(context) { session ->
            val load = when (val l = loadState(context, session)) {
                is Load.Ok -> l
                Load.Unreadable -> return@withSession FinishResult.Indeterminate(
                    "journal unreadable", IndeterminateCause.JOURNAL_UNREADABLE
                )
                is Load.Invalid -> return@withSession FinishResult.Indeterminate(
                    "journal malformed: ${l.reason}", IndeterminateCause.JOURNAL_INVALID
                )
            }
            val st = load.state
            if (!trustPages(st)) return@withSession FinishResult.Rejected("fin evidence invalid")
            val pending = st.pending
            // Durable duplicate/conflict evidence first, then adopted legacy evidence.
            // r57-A (D6): the digest is VERSIONED. A mismatch between two digests of a COMPARABLE
            // version is a conflict; an OLD-format digest (a pre-r57 blob, upgraded in place) is
            // unknown-payload evidence — the replay is answered as a duplicate, never as a
            // conflict, because the stored bytes cannot be compared with the new payload hash.
            // r58-B (E7): a `v2` digest is still comparable (recomputed), so an upgraded record
            // keeps detecting conflicting payloads instead of degrading to unknown.
            val known = st.fin.get(req.id)
            if (known != null) {
                val comparable = comparableDigest(known, req)
                if (comparable != null && known != comparable) {
                    val stored = st.completed?.takeIf { it.id == req.id }
                    return@withSession FinishResult.Conflict(stored)
                }
                // Byte-preserving no-op; only a leftover START of this same pass is repaired.
                if (pending != null && pending.id == req.id) {
                    val repaired = st.copy(
                        pending = null,
                        reserved = st.reserved - req.id,
                        ownership = st.ownership - req.id
                    )
                    if (commit(context, session, load, repaired) != Tx.Saved) {
                        return@withSession FinishResult.Indeterminate(
                            "duplicate not acknowledged", IndeterminateCause.NOT_ACKNOWLEDGED
                        )
                    }
                }
                releaseConcludedLocalHandles(context, session.dir, st)
                return@withSession FinishResult.Duplicate(st.completed?.takeIf { it.id == req.id })
            }
            if (req.id in st.finLegacy) {
                // Adopted legacy credit evidence: the id IS finalized, the payload unknowable.
                releaseConcludedLocalHandles(context, session.dir, st)
                return@withSession FinishResult.Duplicate(st.completed?.takeIf { it.id == req.id })
            }
            // r58-A (E2): a RETIRED id never completes — its acknowledgement was irreversible.
            if (req.id in st.retired) {
                return@withSession FinishResult.NotStarted("reservation for #${req.id} was retired")
            }
            // r56-A (RC3): DURABLE membership in the outstanding reservation set — never an id
            // comparison against the newest record. The START's own id is implicitly reserved.
            val outstanding = req.id in st.reserved || pending?.id == req.id
            if (!outstanding) return@withSession FinishResult.NotStarted("no durable reservation for #${req.id}")
            // r60-B (G9): FENCE ON THE DURABLE OWNER — a foreign context may take over only
            // once the recorded owner is dead. Elapsed time never strips a live owner's pass.
            val lease = st.ownership[req.id]
            val myToken = existingOwnerHandle(context, session.dir, req.id)
            if (lease != null && lease.token != myToken && ownerLive(st, req.id, session.dir)) {
                Log.w(TAG, "finish #${req.id} refused: a live owner holds the reservation")
                return@withSession FinishResult.NotStarted("pass #${req.id} is owned by a live owner")
            }
            // Unreadable uniqueness evidence: the id may or may not have been finalized already.
            if (!st.dedupKnown) return@withSession FinishResult.Indeterminate(
                "dedup evidence unreadable", IndeterminateCause.DEDUP_UNREADABLE
            )
            // Unreadable HISTORY cannot hold a record. Crediting anyway produced a
            // "saved" pass with no line anywhere (and the ring was silently destroyed by the
            // next write). Fail closed: nothing is credited or published without a record.
            if (!st.historyKnown) return@withSession FinishResult.Indeterminate(
                "history unreadable", IndeterminateCause.HISTORY_UNREADABLE
            )
            val ownsStart = pending != null && pending.id == req.id

            val credit = planCredit(st, req.creditEligible)
            val isNewest = st.completed == null || req.id > st.completed.id
            val completion = Completion(
                id = req.id,
                completedMs = req.completedMs,
                source = req.source,
                kind = req.report.kind.name,
                action = req.report.action.name,
                title = req.report.title,
                body = req.report.body,
                line = req.line,
                healthClass = req.healthClass,
                credited = credit.next != null
            )
            // r58-B (E12): ONE page copied, one page re-hashed — not a copy of the whole map.
            val fin = st.fin.with(req.id, digestOf(req))
            // Both the log decision and the stamp live in the same session, under the lock:
            // two concurrent healthy passes cannot both pass the throttle. A durable streak
            // break (RM9) forces the record even inside the throttle window.
            val doLog = req.log &&
                (req.force || st.streakBreak ||
                    shouldLogState(st, req.healthClass, excludeId = req.id,
                        continuityProven = recordedInProcess))
            var next = st.copy(
                fin = fin,
                reserved = st.reserved - req.id,
                ownership = st.ownership - req.id,
                count = when (val n = credit.next) {
                    null -> st.count
                    else -> Count.Value(n)
                },
                countEver = st.countEver || credit.next != null,
                schema = 1,
                pending = if (ownsStart) null else st.pending,
                // r59-B (F8): a validated completion supersedes the malformed completion marker;
                // a validated completion that owns its START also supersedes the start group.
                doneMalformed = false,
                startMalformed = if (ownsStart || st.pending == null) false else st.startMalformed,
                lastHealth = req.healthClass,
                // r54-b: the throttle anchor only advances when a line actually persisted —
                // a suppressed pass must not postpone the next line by another minute.
                lastLogMono = if (doLog) Monotonic.now() else st.lastLogMono,
                // RM9: a recorded line is the recovery evidence — the durable break is consumed.
                streakBreak = if (doLog) false else st.streakBreak
            )
            if (isNewest) {
                next = next.copy(
                    completed = completion,
                    // The legacy stamp is the COMPLETION, never the start.
                    lastId = maxOf(next.lastId, req.id),
                    lastRunMs = req.completedMs,
                    alertState = maxOf(next.alertState, req.id)
                )
                if (credit.next != null) next = next.copy(creditId = req.id)
            }
            // Every pass-associated line rides the same commit: the caller's mid-pass evidence
            // (oldest first), then the summary, then the boot surface's own output on top.
            if (doLog || req.extra.isNotEmpty() || req.bootLine != null) {
                var h = st.history
                for (line in req.extra) h = RingLog.append(h, line)
                if (doLog) h = RingLog.append(h, req.line)
                req.bootLine?.let { h = RingLog.append(h, it) }
                next = next.copy(history = h)
            }

            when (val c = commit(context, session, load, next)) {
                Tx.Saved -> {
                    if (doLog) {
                        streakBroken = false
                        // r57-B (D11): this process owns the throttle anchor from here on.
                        recordedInProcess = true
                    }
                    FinishResult.Saved(completion.credited, credit.next, credit.saturated)
                }
                Tx.Rejected -> FinishResult.Rejected("commit rejected")
                is Tx.Indeterminate -> {
                    // r62-B (I7): the acknowledgement was uncertain; if the published image
                    // proves this reservation concluded, close its local owner handle now.
                    val after = loadState(context, session)
                    if (after is Load.Ok && trustPages(after.state)) {
                        releaseConcludedLocalHandles(context, session.dir, after.state)
                    }
                    FinishResult.Indeterminate(c.reason, c.cause)
                }
            }
        }
        return when (outer) {
            is FileJournal.SessionResult.Locked -> outer.value
            is FileJournal.SessionResult.Unavailable -> FinishResult.Indeterminate(
                outer.reason, IndeterminateCause.SESSION_UNAVAILABLE
            )
        }
    }

    private class Credit(val next: Int?, val saturated: Boolean)

    /**
     * Credit plan. A corrupt/unknown total is never reset. An ABSENT total with prior evidence
     * is incomplete — the pass saves without credit. A saturated total reports it without an
     * increment claim.
     */
    private fun planCredit(st: Snap, eligible: Boolean): Credit {
        if (!eligible) return Credit(null, false)
        return when (val count = st.count) {
            is Count.Value -> when {
                count.n == Int.MAX_VALUE -> Credit(null, true)
                count.n < 0 -> Credit(null, false)
                else -> Credit(count.n + 1, false)
            }
            Count.Absent ->
                if (st.countEver) Credit(null, false) else Credit(1, false)
            Count.Unknown -> Credit(null, false)
            is Count.Malformed -> Credit(null, false)
        }
    }

    /**
     * r57-A (D6): the digest is VERSIONED and binds EVERY transaction-bound input. A replay whose
     * bound evidence differs is a different payload — a conflict, not a duplicate. A faithful
     * replay hashes identically and stays a byte-preserving duplicate.
     *
     * r58-B (E7): the v2 payload was ambiguous — `extra` was joined with the same separator that
     * may occur INSIDE an entry, `bootLine` coerced null to `""`, and the log/force flags were
     * missing entirely, so `["one, two"]`/`["one","two"]`, `null`/`""` and `log=true`/`false`
     * all collided. The v3 payload is CANONICAL and typed: every field is type-tagged, every
     * string is length-prefixed, the list carries an explicit count and boundaries, null has its
     * own marker, and every flag that changes what the transaction writes is bound.
     *
     * Old digests: a `v2` prefix is recomputed with [digestOfV2] and compared (an upgraded
     * record keeps conflict detection); an unversioned pre-r57 FNV text stays unknown-payload
     * legacy evidence. Returns null for the latter so callers need no prefix parsing.
     */
    private fun comparableDigest(known: String, req: Finish): String? = when {
        known.startsWith("$DIGEST_VERSION:") -> digestOf(req)
        known.startsWith("$DIGEST_VERSION_V2:") -> digestOfV2(req)
        else -> null
    }

    /** r58-B (E7): the canonical v3 encoding. ASCII tags, length-prefixed strings, counted list. */
    private fun digestOf(req: Finish): String {
        val canonical = buildString {
            fun str(v: String?) {
                if (v == null) append("N;")
                else append('S').append(v.length).append(':').append(v).append(';')
            }
            fun list(v: List<String>) {
                append('L').append(v.size).append('{')
                v.forEach { str(it) }
                append('}')
            }
            fun flag(v: Boolean) { append(if (v) "T;" else "F;") }
            append('I').append(req.completedMs).append(';')
            str(req.source)
            str(req.report.kind.name)
            str(req.report.action.name)
            str(req.report.title)
            str(req.report.body)
            str(req.line)
            str(req.healthClass.name)
            // Every transaction-affecting flag: credit, the log decision and its bypass.
            flag(req.creditEligible)
            flag(req.log)
            flag(req.force)
            list(req.extra)                                    // ordered evidence, bounded
            str(req.bootLine)                                  // null ≠ ""
        }
        return DIGEST_VERSION + ":" + sha256HexOf(canonical)
    }

    /** r57-A (D6): the v2 payload, kept verbatim so upgraded records stay comparable. */
    private fun digestOfV2(req: Finish): String {
        val payload = listOf(
            req.completedMs, req.source, req.report.kind.name, req.report.action.name,
            req.report.title, req.report.body, req.line, req.healthClass.name,
            req.creditEligible,
            req.extra,
            req.bootLine ?: ""
        ).joinToString("\u0002")
        return DIGEST_VERSION_V2 + ":" + sha256HexOf(payload)
    }

    /** Test seam: the v2 digest of a payload (compatibility fixtures). */
    internal fun digestV2ForTests(req: Finish): String = digestOfV2(req)

    private fun sha256HexOf(text: String): String {
        Work.digests.incrementAndGet()
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val h = md.digest(text.toByteArray(Charsets.UTF_8))
        return h.joinToString("") { "%02x".format(it) }
    }

    /* ------------------------------------------------------------------ history */

    /** Append a non-pass line (boot, watchdog, self-hide) inside its own session. */
    fun appendHistory(context: Context, entry: String): List<String> = Work.timed("history") {
        when (val outer = FileJournal.withSession(context) { session ->
            when (val load = loadState(context, session)) {
                is Load.Ok -> {
                    if (!load.state.historyKnown) return@withSession emptyList<String>()
                    val next = load.state.copy(history = RingLog.append(load.state.history, entry))
                    if (commit(context, session, load, next) == Tx.Saved) next.history else load.state.history
                }
                else -> emptyList<String>()
            }
        }) {
            is FileJournal.SessionResult.Locked -> outer.value
            is FileJournal.SessionResult.Unavailable -> emptyList()
        }
    }

    /* ------------------------------------------------------------------ interruption */

    /**
     * Commit the interruption evidence AND its acknowledgement together, before a new START.
     * Returns true when nothing is left unreconciled.
     */
    fun reconcile(context: Context, nowMs: Long = nowMs()): Boolean = Work.timed("reconcile") {
        when (val outer = FileJournal.withSession(context) { session ->
            when (val load = loadState(context, session)) {
                is Load.Ok -> {
                    val now = nowMs
                    // r62-B (I7): close any local handle whose reservation is already concluded
                    // in the authoritative image (e.g. after an indeterminate finish).
                    releaseConcludedLocalHandles(context, session.dir, load.state)
                    if (!needsNotice(load.state, session.dir)) return@withSession true
                    val next = notice(load.state, now, session.dir)
                    // r56-A (RM5): nothing was acknowledged (unreadable history) — unreconciled.
                    if (next === load.state) return@withSession false
                    val tx = commit(context, session, load, next)
                    if (tx == Tx.Saved) {
                        releaseConcludedLocalHandles(context, session.dir, next)
                    }
                    tx == Tx.Saved
                }
                else -> false
            }
        }) {
            is FileJournal.SessionResult.Locked -> outer.value
            is FileJournal.SessionResult.Unavailable -> false
        }
    }

    /**
     * r60-B (G9): EVERY abandoned reservation — not only the newest pending marker — is
     * interruption evidence. A reservation is abandoned when its owner is dead (or has no
     * recorded owner) and it is not yet acknowledged, whatever its position relative to the
     * newest completion.
     */
    private fun abandonedIds(st: Snap, dir: File): List<Long> {
        val candidates = LinkedHashSet<Long>()
        candidates.addAll(st.reserved)
        st.pending?.id?.let { candidates.add(it) }
        // A newer interruption can be noted while an older check is still active.
        // Only an individual retirement proves that a check was already recorded.
        return candidates.filter { it !in st.retired && !ownerLive(st, it, dir) }.sorted()
    }

    private fun needsNotice(st: Snap, dir: File): Boolean = abandonedIds(st, dir).isNotEmpty()

    /**
     * r56-A (RM5): the interruption line AND its acknowledgement are ONE session — and an
     * unreadable history cannot carry the evidence line, so nothing is acknowledged at all
     * (the old code advanced `noted` with no evidence and returned "reconciled").
     *
     * r58-A (E2): the acknowledgement RETIRES the dead pass ATOMICALLY AND IRREVERSIBLY — the
     * id moves from the ACTIVE reservation set into the RETIRED evidence set in the same
     * commit, and its START marker is cleared, so the marker can no longer vouch for a late
     * completion: not warm, not cold, not after the replacement START (whose reconciled
     * snapshot derives replacement state from THIS image), and not by an explicit [begin].
     * The retirement watermark (`noted`) and the `retired` list are historical evidence only.
     */
    private fun notice(st: Snap, nowMs: Long, dir: File): Snap {
        val ids = abandonedIds(st, dir)
        if (ids.isEmpty()) return st
        return abandonIds(st, ids, nowMs)
    }

    /** Retire [ids] in ONE irreversible move (history evidence + active → retired + ownership). */
    private fun abandonIds(st: Snap, ids: Collection<Long>, nowMs: Long): Snap {
        if (ids.isEmpty()) return st
        if (!st.historyKnown) return st                       // no evidence ⇒ no acknowledgement
        val retiredIds = ids.toSet()
        var history = st.history
        var noted = st.interruptNoted
        for (id in retiredIds) {
            val stamp = if (st.pending?.id == id) stampOrUnknown(st.pending.startedMs) else "time unknown"
            history = RingLog.append(history, RingLog.line(
                nowMs, "startup",
                "INTERRUPTED — check started $stamp left no saved result"
            ))
            noted = maxOf(noted, id)
        }
        return st.copy(
            history = history,
            interruptNoted = noted,
            // E2: the retirement is one move: out of active membership, into the evidence set.
            reserved = st.reserved - retiredIds,
            retired = st.retired + retiredIds,
            ownership = st.ownership - retiredIds,
            pending = if (st.pending != null && st.pending.id in retiredIds) null else st.pending,
            startMalformed = if (st.pending != null && st.pending.id in retiredIds) false else st.startMalformed,
            // r54-b: an interruption ends the stable streak — the next healthy pass is
            // recorded even if it lands inside the throttle window.
            lastHealth = null,
            streakBreak = true
        )
    }

    /** Notice + new START are ONE transaction, so a trigger cannot swallow a dead pass. */
    private fun reconcileInto(st: Snap, startedMs: Long, nowMs: Long, dir: File): Snap =
        if (needsNotice(st, dir)) notice(st, nowMs, dir) else st

    /** "time unknown" rather than an epoch date when the start stamp is missing. */
    fun stampOrUnknown(ms: Long): String = if (ms > 0L) RingLog.stamp(ms) else "time unknown"

    /* ------------------------------------------------------------------ reads */

    sealed class Read<out T> {
        data class Present<T>(val value: T) : Read<T>()
        object Absent : Read<Nothing>()
        object Invalid : Read<Nothing>()
        object Unreadable : Read<Nothing>()
    }

    /**
     * r56-A (RC1): DELETED. A pass-bound line was writable only inside the pass's own
     * transaction ([finish]); the independent appender ignored the id, so a rejected pass
     * commit could still persist its boot line (a record-less line) and a lost read-back
     * could persist it twice. Non-pass lines go through [appendHistory]/[appendUnbound].
     */

    /** Unbound append for the one case with no durable pass at all (check not started). */
    fun appendUnbound(context: Context, line: String) {
        Work.timed("append-unbound") { appendHistory(context, line) }
    }

    fun readCompletion(context: Context): Read<Completion> = Work.timed("read-completion") {
        val st = snapshotOf(context) ?: return@timed Read.Unreadable
        when {
            st.completed != null -> Read.Present(st.completed)
            st.doneMalformed -> Read.Invalid
            else -> Read.Absent
        }
    }

    /**
     * r59-B (F10): reconcile an INDETERMINATE finalization against the stored record BY ID and
     * COMPARABLE PAYLOAD. The stored completion is the only evidence returned; the incoming
     * report is never promoted merely because its id was found. If the completion slot has
     * moved on but the permanent fin evidence still proves [id], [EvidenceOnly] is explicit
     * "recorded, payload unavailable"; an unreadable store is [Unavailable].
     */
    sealed class StoredReconcile {
        /** Same id and every comparable report field agrees with the stored completion. */
        data class Match(val completion: Completion) : StoredReconcile()
        /** Same id, stored payload differs: callers must render the STORED evidence. */
        data class Stored(val completion: Completion) : StoredReconcile()
        /** The id is finalized, but its completion text is no longer the display slot. */
        data class EvidenceOnly(val id: Long) : StoredReconcile()
        data class Absent(val id: Long) : StoredReconcile()
        /** r61-A (H2): bytes are readable, but the durability barrier was never confirmed. */
        data class Unconfirmed(
            val completion: Completion?,
            val cause: IndeterminateCause,
            val reason: String
        ) : StoredReconcile()
        object Unavailable : StoredReconcile()
    }

    fun reconcileRecorded(
        context: Context,
        id: Long,
        incoming: Reporter.PassReport,
        cause: IndeterminateCause = IndeterminateCause.OTHER
    ): StoredReconcile = Work.timed("reconcile-recorded") {
        reconcileRecordedImpl(context, id, incoming, cause)
    }

    private fun reconcileRecordedImpl(
        context: Context,
        id: Long,
        incoming: Reporter.PassReport,
        cause: IndeterminateCause
    ): StoredReconcile {
        // A historic id may require lazy page I/O. Keep it inside the same
        // session so missing or unreadable evidence maps to Unavailable.
        val outer = FileJournal.withSession<StoredReconcile>(context) { session ->
            val load = loadState(context, session)
            if (load !is Load.Ok) return@withSession StoredReconcile.Unavailable
            // r61-D (H12): an incomplete identity evidence set is NOT proof of absence — the
            // matching id could be hidden in unreadable dedup/history evidence, so reconcile
            // answers explicit Unavailable and preserves the unresolved pass.
            if (!load.state.dedupKnown || !load.state.historyKnown) {
                return@withSession StoredReconcile.Unavailable
            }
            if (!trustPages(load.state)) return@withSession StoredReconcile.Unavailable
            val st = load.state
            val stored = st.completed
            if (durabilityUnconfirmed(cause) &&
                (stored?.id == id || finalizedEvidence(st, id))
            ) {
                return@withSession StoredReconcile.Unconfirmed(
                    stored?.takeIf { it.id == id }, cause,
                    "durability barrier not confirmed (${cause.name})"
                )
            }
            if (stored != null && stored.id == id) {
                val same = stored.kind == incoming.kind.name &&
                    stored.action == incoming.action.name &&
                    stored.title == incoming.title &&
                    stored.body == incoming.body
                if (same) StoredReconcile.Match(stored) else StoredReconcile.Stored(stored)
            } else if (finalizedEvidence(st, id)) {
                StoredReconcile.EvidenceOnly(id)
            } else {
                StoredReconcile.Absent(id)
            }
        }
        return when (outer) {
            is FileJournal.SessionResult.Locked -> outer.value
            is FileJournal.SessionResult.Unavailable -> StoredReconcile.Unavailable
        }
    }

    private fun durabilityUnconfirmed(cause: IndeterminateCause): Boolean = when (cause) {
        IndeterminateCause.SWITCH_FAILED,
        IndeterminateCause.SWITCH_NOT_LANDED,
        IndeterminateCause.POST_SWITCH_STAT,
        IndeterminateCause.DURABILITY_BARRIER -> true
        else -> false
    }

    fun readStart(context: Context): Read<StartMarker> = Work.timed("read-start") {
        val st = snapshotOf(context) ?: return@timed Read.Unreadable
        when {
            st.pending != null -> Read.Present(st.pending)
            st.startMalformed -> Read.Invalid
            else -> Read.Absent
        }
    }

    /** Load (never mutate) the authoritative state; null = unreadable/invalid. */
    private fun snapshotOf(context: Context): Snap? = observe(context).snap

    /**
     * r61-C (H10): the trusted page-validation boundary — every manifest page is materialized
     * and re-verified (bytes, count, sha, ownership, uniqueness, digests) before a state may
     * authorize recovery/publication or a commit. Lazy dashboard reads stay bounded.
     */
    private fun trustedSnapshotOf(context: Context): Snap? =
        when (val outer = FileJournal.withSession(context) { session ->
            val load = loadState(context, session)
            if (load is Load.Ok && trustPages(load.state)) load.state else null
        }) {
            is FileJournal.SessionResult.Locked -> outer.value
            is FileJournal.SessionResult.Unavailable -> null
        }

    private fun trustPages(state: Snap): Boolean = try {
        // r61-D (H13): bounded trust check (declarations + page-stat identity against the
        // authenticated finstat sidecar); missing sidecar falls back to the full scan.
        state.fin.verifyAll(full = false)
    } catch (_: Throwable) {
        false
    }

    /**
     * r56-B (RM8): the journal state and the process-global in-flight id are captured as ONE
     * coherent observation under the session lock — the dashboard model can no longer pair a
     * snapshot with an in-flight id sampled at some later instant. r58-A: the read is from
     * the live authoritative image; there is no memory state to be stale.
     */
    private class Observed(
        val snap: Snap?,
        val inFlightId: Long,
        val markRecorded: Boolean = false,
        val dir: File? = null
    )

    private fun observe(context: Context, mark: Long = 0L): Observed =
        when (val outer = FileJournal.withSession(context) { session ->
            when (val load = loadState(context, session)) {
                is Load.Ok -> Observed(
                    load.state, inFlightId, mark > 0L && finalizedEvidence(load.state, mark),
                    session.dir
                )
                else -> Observed(null, inFlightId, dir = session.dir)
            }
        }) {
            is FileJournal.SessionResult.Locked -> outer.value
            is FileJournal.SessionResult.Unavailable -> Observed(null, inFlightId)
        }

    data class State(
        val completed: Completion?,
        val completionState: EventLog.FieldState,
        val start: StartMarker?,
        val startState: EventLog.FieldState,
        val interrupted: Boolean,
        val inFlight: Boolean,
        val legacyCount: Int?,
        val legacyInvalid: Boolean,
        /** Confirmed total; null = absent/unknown. */
        val fixCount: Int?
    )

    /**
     * r54-b: ONE immutable dashboard snapshot. r56-A (RC4): the completion, the count, the
     * history and the stamp ALL come from the ONE confirmed journal snapshot — the mirrored
     * preference keys are write-through copies owned by [mirror] and are NOT authoritative
     * (a rejected memory-first commit leaves its staged values readable there). Fields are
     * rendered with their own [EventLog.FieldState]; nothing is re-probed afterwards.
     */
    data class Dashboard(
        val completed: Completion?,
        val completionState: EventLog.FieldState,
        val start: StartMarker?,
        val startState: EventLog.FieldState,
        val interrupted: Boolean,
        val inFlight: Boolean,
        val delivery: Delivery,
        val legacyCount: Int?,
        val legacyInvalid: Boolean,
        val history: List<String>,
        val historyState: EventLog.FieldState,
        val fixCount: Int?,
        val countState: EventLog.FieldState,
        val lastRunMs: Long?,
        val lastState: EventLog.FieldState,
        /** A known live zero on a runtime-proven fresh store (RM7) — a real zero, not absence. */
        val freshZero: Boolean = false,
        /**
         * r58-B (E9): the pass-scoped durability fact, sampled INSIDE the same observation and
         * under the SAME monitor its writers take ([Remediation.lock]). [unsavedPassId] is the
         * pass the mark belongs to (−1 = it had no durable identity), [unsaved] whether the
         * uncertainty still stands for the shown completion. A render can therefore never pair
         * one pass's completion with another pass's mark, or lose a fresh mark to a newer
         * completion that landed mid-build.
         */
        val unsavedPassId: Long = 0L,
        val unsaved: Boolean = false,
        /**
         * r59-B (F9): the notification target's OWN pass has matching durable evidence in THIS
         * observation (its completion or permanent fin digest). Never inferred from the absence
         * of a warning or from a newer completion occupying the single display slot.
         */
        val deliveryRecorded: Boolean = false,
        /**
         * r60-B (G10): the delivery target's OWN durable evidence, classified against the
         * COMPLETE snapshot (indexed pages AND adopted legacy fin evidence). The formatter
         * must never derive "recorded"/"never recorded" from ordering or from a stale mark.
         */
        val deliveryEvidence: DeliveryEvidence = DeliveryEvidence.CONFIRMED_ABSENT,
        /** r61-B (H5): identity-less / invalid historical delivery evidence, separate from state. */
        val deliveryDiagnostic: DeliveryDiagnostic? = null,
        /** r62-B (I6): the shown pass is readable but its durable persistence is unconfirmed. */
        val durabilityUnconfirmed: Boolean = false
    ) {
        val freshInstall: Boolean
            get() = historyState == EventLog.FieldState.ABSENT &&
                lastState == EventLog.FieldState.ABSENT &&
                (countState == EventLog.FieldState.ABSENT || freshZero)
    }

    /** r60-B (G10): what the durable evidence says about ONE pass id's result. */
    enum class DeliveryEvidence {
        /** Its completion payload is stored (the record can be shown). */
        CONFIRMED_COMPLETION,
        /** Finalized (indexed or legacy digest) with no payload — recorded, text unavailable. */
        FINALIZED_WITHOUT_PAYLOAD,
        /** Read cleanly: no durable completion of any kind for that id. */
        CONFIRMED_ABSENT,
        /** The evidence itself could not be read — no verdict is possible. */
        UNREADABLE
    }

    /** Does [id] have ANY durable finalized evidence in this snapshot? */
    private fun finalizedEvidence(st: Snap, id: Long): Boolean =
        st.completed?.id == id || st.fin.get(id) != null || id in st.finLegacy

    /** Explicit, read-only integrity check. Ordinary dashboard reads stay lazy. */
    internal fun verifyAllPages(context: Context): Boolean =
        Work.timed("verify-all-pages") {
            when (val outer = FileJournal.withSession(context) { session ->
                val load = loadState(context, session)
                if (load !is Load.Ok) return@withSession false
                val ok = load.state.fin.verifyAll(full = true)
                if (!ok) return@withSession false
                // The tree load only checks the page count eagerly; the explicit full scan
                // also proves the exact on-disk page set equals the tree's page keys.
                if (load.state.fin.isTree) {
                    val names = when (val n = session.pageNames(load.generation)) {
                        is FileJournal.Session.PageNames.Ok -> n.pages
                        is FileJournal.Session.PageNames.Unreadable -> return@withSession false
                    }
                    names == load.state.fin.pageNumbers()
                } else true
            }) {
                is FileJournal.SessionResult.Locked -> outer.value
                is FileJournal.SessionResult.Unavailable -> false
            }
        }

    fun dashboard(context: Context): Dashboard = Work.timed("dashboard") {
        dashboardImpl(context)
    }

    private fun dashboardImpl(context: Context): Dashboard = synchronized(Remediation.lock) {
        // r58-B (E9): the observation and the pass-scoped uncertainty reconcile are ONE
        // protocol, shared with every writer of the mark — the mark is sampled here, not by a
        // second read the caller performs afterwards under a different monitor.
        val mark = Remediation.statusPassId
        val observed = observe(context, mark)
        val st = observed.snap
        val inFlight = observed.inFlightId
        val doneState = when {
            st == null -> EventLog.FieldState.UNREADABLE
            // r59-B (F8): a validated record SUPERSEDES a historical malformed marker; the
            // marker is cleared on write, and even a stale one can never invalidate evidence.
            st.completed != null -> EventLog.FieldState.PRESENT
            st.doneMalformed -> EventLog.FieldState.INVALID
            else -> EventLog.FieldState.ABSENT
        }
        val startState = when {
            st == null -> EventLog.FieldState.UNREADABLE
            st.pending != null -> EventLog.FieldState.PRESENT
            st.startMalformed -> EventLog.FieldState.INVALID
            else -> EventLog.FieldState.ABSENT
        }
        val marker = st?.pending
        val now = nowMs()
        val markerLeaseLive = st != null && marker != null && observed.dir != null &&
            ownerLive(st, marker.id, observed.dir!!)
        val interrupted = st != null && marker != null &&
            marker.id >= (st.completed?.id ?: 0L) && !markerLeaseLive
        // Journal-owned history: known ⇒ present; known-empty ⇒ readable-absent; unknown
        // provenance ⇒ the history cannot be trusted for display at all.
        val historyState = when {
            st == null -> EventLog.FieldState.UNREADABLE
            !st.historyKnown -> EventLog.FieldState.UNREADABLE
            st.history.isEmpty() -> EventLog.FieldState.ABSENT
            else -> EventLog.FieldState.PRESENT
        }
        val countState = when {
            st == null -> EventLog.FieldState.UNREADABLE
            st.count is Count.Value -> EventLog.FieldState.PRESENT
            st.count is Count.Malformed -> EventLog.FieldState.INVALID
            st.count == Count.Unknown -> EventLog.FieldState.UNREADABLE
            else -> EventLog.FieldState.ABSENT
        }
        val lastState = when {
            st == null -> EventLog.FieldState.UNREADABLE
            st.lastRunMs > 0L -> EventLog.FieldState.PRESENT
            else -> EventLog.FieldState.ABSENT
        }
        // A genuinely fresh store (runtime-proven zero provenance, no credit evidence) has a
        // KNOWN live zero and a known "never ran" stamp; evidence without a total stays
        // unavailable, and a present-but-empty history never masquerades as a fresh install.
        val freshProvenance = st?.legacy == 0 && st.legacyKnown && !st.countEver
        val freshZero = freshProvenance && countState == EventLog.FieldState.PRESENT &&
            st.count == Count.Value(0) && st.history.isEmpty()
        val freshEverywhere = freshProvenance && historyState == EventLog.FieldState.ABSENT
        val fixCount = when (val cnt = st?.count) {
            null -> null
            is Count.Value -> cnt.n
            is Count.Malformed -> null
            Count.Unknown -> null
            Count.Absent -> if (freshEverywhere) 0 else null
        }
        val lastRun = st?.lastRunMs?.takeIf { it > 0L }
            ?: if (freshEverywhere) 0L else null
        // r60-B (G10): the unsaved MARK is resolved against the same complete evidence set —
        // a pass another context finalized (payload OR permanent digest) is recorded, so its
        // stale mark clears instead of rendering "recorded AND unsaved" at once.
        // r62-B (I6): a durability-unconfirmed mark survives a readable completion — the
        // readable bytes do not prove the barrier. The durable delivery flag also preserves
        // that distinction across a process reset.
        var unsaved = false
        var unsavedId = 0L
        var durabilityUnconfirmed = false
        if (st != null && st.dedupKnown && st.historyKnown) {
            val res = Remediation.unsavedStateFor(if (observed.markRecorded) mark else st.completed?.id)
            unsaved = res.unsaved
            unsavedId = res.id
            durabilityUnconfirmed = res.durabilityUnconfirmed
            val coldUnconfirmed = st.delivery.durabilityUnconfirmed
            if (coldUnconfirmed && (!unsaved || unsavedId == st.delivery.id)) {
                unsaved = true
                unsavedId = st.delivery.id
                durabilityUnconfirmed = true
            }
        }
        val deliveryId = st?.delivery?.id ?: 0L
        val deliveryRecorded = st != null && deliveryId > 0L && (
            st.completed?.id == deliveryId ||
                st.fin.get(deliveryId) != null ||
                deliveryId in st.finLegacy
            )
        val deliveryEvidence = when {
            st == null -> DeliveryEvidence.UNREADABLE
            deliveryId <= 0L -> if (st.delivery.pending) {
                DeliveryEvidence.UNREADABLE          // a claim whose targetcannot be read
            } else {
                DeliveryEvidence.CONFIRMED_ABSENT    // no delivery target at all
            }
            st.delivery.pending && (!st.dedupKnown || !st.historyKnown) ->
                DeliveryEvidence.UNREADABLE          // incomplete evidence proves neither side
            st.completed?.id == deliveryId -> DeliveryEvidence.CONFIRMED_COMPLETION
            st.fin.get(deliveryId) != null || deliveryId in st.finLegacy ->
                DeliveryEvidence.FINALIZED_WITHOUT_PAYLOAD
            else -> DeliveryEvidence.CONFIRMED_ABSENT
        }
        return Dashboard(
            completed = st?.completed,
            completionState = doneState,
            start = marker,
            startState = startState,
            interrupted = interrupted,
            inFlight = inFlight > 0L || markerLeaseLive,
            delivery = st?.delivery ?: Delivery(),
            legacyCount = st?.legacy?.takeIf { it > 0 },
            legacyInvalid = st?.legacyKnown == false,
            history = st?.history ?: emptyList(),
            historyState = historyState,
            fixCount = fixCount,
            countState = countState,
            lastRunMs = lastRun,
            lastState = lastState,
            freshZero = freshZero,
            unsavedPassId = unsavedId,
            unsaved = unsaved,
            deliveryRecorded = deliveryRecorded,
            deliveryEvidence = deliveryEvidence,
            deliveryDiagnostic = st?.deliveryDiagnostic,
            durabilityUnconfirmed = durabilityUnconfirmed
        )
    }

    /** ONE dashboard read of the journal; never re-probes. */
    fun state(context: Context): State = Work.timed("state") {
        val d = dashboard(context)
        State(
            completed = d.completed,
            completionState = d.completionState,
            start = d.start,
            startState = d.startState,
            interrupted = d.interrupted,
            inFlight = d.inFlight,
            legacyCount = d.legacyCount,
            legacyInvalid = d.legacyInvalid,
            fixCount = d.fixCount
        )
    }

    /* ------------------------------------------------------------------ throttling */

    /**
     * r54-b: an unsaved/rejected/interrupted pass breaks the "stable" streak, so the NEXT
     * healthy pass is recorded even if it lands inside the throttle window. r56-A (RM9): the
     * break is also persisted in the journal state where storage permits, so a process reset
     * cannot re-suppress recovery inside the window; conservative post-restart behaviour is
     * additionally derived from any outstanding reservation (see [shouldLogState]).
     *
     * r57-B (D11): the durable break itself can be unwritable — a rejected journal commit
     * takes the START AND the break down together, leaving NO durable marker. What survives
     * is process-relative: whether THIS process has recorded a line of its own. Until it has,
     * a fresh process's first healthy decision inside the window is recorded ("conservative
     * first record") — what happened between the durable anchor and now is unprovable, so
     * recovery may not be silently throttled away. The flag lives only in this process; once
     * a line is recorded, the anchor is ours and the steady-state throttle applies again.
     */
    @Volatile
    private var streakBroken = false

    /** r57-B (D11): has THIS process recorded a journal line? (See [shouldLogState].) */
    @Volatile
    private var recordedInProcess = false

    /** Break the streak in-process, and durably where storage permits ([context] given). */
    fun breakStableStreak(context: Context? = null) {
        streakBroken = true
        val ctx = context ?: return
        try {
            FileJournal.withSession(ctx) { session ->
                val load = loadState(ctx, session)
                if (load is Load.Ok && !load.state.streakBreak) {
                    // r58-A (E5): an auxiliary writer commits NOTHING over a failed/unreadable
                    // authoritative state — the refused load above leaves storage untouched.
                    commit(context, session, load, load.state.copy(streakBreak = true))
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "streak-break state not persisted — staying conservative in-process", t)
        }
    }

    fun shouldLog(context: Context, cls: HealthClass): Boolean =
        shouldLogState(snapshotOf(context), cls, continuityProven = recordedInProcess)

    /**
     * Throttle decision over a KNOWN state so two concurrent callers cannot both log. A
     * dangling reservation (an unfinished pass that is not [excludeId]) is conservative
     * evidence of instability after a restart: the next line is always recorded.
     *
     * r57-B (D11): [continuityProven] — the caller's process has recorded a line itself. A
     * fresh process cannot prove that no unrecorded failures happened between the durable
     * anchor and now (a failed START leaves no marker), so its first healthy decision is
     * always recorded.
     */
    private fun shouldLogState(st: Snap?, cls: HealthClass, excludeId: Long = 0L,
                               continuityProven: Boolean = true): Boolean {
        if (cls != HealthClass.HEALTHY) return true
        if (streakBroken) return true
        if (st == null) return true
        if (st.streakBreak) return true
        // RM9: an unfinished reservation the caller does not own ⇒ recovery must not be silent.
        val dangling = st.pending?.takeIf { it.id != excludeId && it.id > (st.completed?.id ?: 0L) }
        if (dangling != null) return true
        // r57-B (D11): conservative first record after a process restart.
        if (!continuityProven) return true
        if (st.lastHealth != HealthClass.HEALTHY) return true
        val lastMono = st.lastLogMono
        // 0 = no previous recorded invocation at all: log rather than treat it as "just now".
        if (lastMono <= 0L) return true
        val now = Monotonic.now()
        return now < lastMono || now - lastMono >= OK_LOG_THROTTLE_MS
    }

    /* ------------------------------------------------------------------ alert delivery */

    fun alertStateId(context: Context): Long = Work.timed("alert-state") {
        snapshotOf(context)?.alertState ?: 0L
    }

    fun alertPostedId(context: Context): Long = Work.timed("alert-posted") {
        snapshotOf(context)?.alertPosted ?: 0L
    }

    fun delivery(context: Context): Delivery = Work.timed("delivery") {
        snapshotOf(context)?.delivery ?: Delivery()
    }

    fun deliveryDiagnostic(context: Context): DeliveryDiagnostic? = Work.timed("delivery-diagnostic") {
        snapshotOf(context)?.deliveryDiagnostic
    }

    sealed class DeliveryClaim {
        /** The publication may go ahead; the attempt is durably recorded. */
        object Publish : DeliveryClaim()

        /** An older (or already delivered) pass: publish nothing, keep the newer state. */
        data class Skip(val reason: String) : DeliveryClaim()

        /** Ordering evidence unreadable: publish, but as an unconfirmed delivery. */
        data class Unreadable(val reason: String) : DeliveryClaim()

        /** The attempt claim itself could not be persisted. */
        data class Indeterminate(val reason: String) : DeliveryClaim()
    }

    /** r62-B (I5): the exact recorded ordering the identity-less diagnostic claimed over. */
    internal data class DiagnosticStamp(
        val alertState: Long,
        val alertPosted: Long,
        val deliveryId: Long,
        val deliveryState: DeliveryState,
        val deliveryAttempts: Int,
        val deliveryUnsaved: Boolean,
        val deliveryUnconfirmed: Boolean,
        val diagnostic: DeliveryDiagnostic?,
        val completedId: Long
    )

    internal sealed class DeliveryTicket {
        /** attempt = exact durable attempt this publication owns (0 for a diagnostic). */
        data class Publish(val attempt: Int, val diagnostic: DiagnosticStamp? = null) : DeliveryTicket()
        data class Skip(val reason: String) : DeliveryTicket()
        data class Unreadable(val reason: String) : DeliveryTicket()
        data class Indeterminate(val reason: String) : DeliveryTicket()
    }

    private fun diagnosticStamp(st: Snap): DiagnosticStamp = DiagnosticStamp(
        alertState = st.alertState,
        alertPosted = st.alertPosted,
        deliveryId = st.delivery.id,
        deliveryState = st.delivery.state,
        deliveryAttempts = st.delivery.attempts,
        deliveryUnsaved = st.delivery.unsaved,
        deliveryUnconfirmed = st.delivery.durabilityUnconfirmed,
        diagnostic = st.deliveryDiagnostic,
        completedId = st.completed?.id ?: 0L
    )

    /**
     * r54-b: claim the publication slot INSIDE the journal session, so an older pass
     * (recovery, duplicate, unsaved replay) can never relabel the state a newer pass already
     * published. The claim is committed (attempted) before the notification call, which is
     * why a crashed or failed delivery stays recoverable instead of looking "posted".
     *
     * r57-A (D8): two fences kept. (1) A pass with NO durable identity (id 0 — the refused
     * START diagnostic) is published OUTSIDE pass delivery state: no claim commit, no attempt
     * counter, so the diagnostic can never replace a real pass's delivery record nor reset its
     * attempts. (2) The retry cap is enforced INSIDE the atomic claim — a record that already
     * sits at [MAX_DELIVERY_ATTEMPTS] is skipped here, so no publish loop can defeat the cap
     * by rewriting the attempt counter from outside. r58-A (E3): contending claimants
     * serialize on the session lock and each durable attempt increments the same authoritative
     * image — exactly [MAX_DELIVERY_ATTEMPTS] claims authorize against the cap, from any mix
     * of writers, without test-side serialization.
     */
    fun beginDelivery(context: Context, id: Long): DeliveryClaim = when (
        val t = beginDeliveryTicket(context, id)
    ) {
        is DeliveryTicket.Publish -> DeliveryClaim.Publish
        is DeliveryTicket.Skip -> DeliveryClaim.Skip(t.reason)
        is DeliveryTicket.Unreadable -> DeliveryClaim.Unreadable(t.reason)
        is DeliveryTicket.Indeterminate -> DeliveryClaim.Indeterminate(t.reason)
    }

    /**
     * r62-B (I4/I5/I6): the production claim carries the exact attempt it owns (and the
     * ordering snapshot for an identity-less diagnostic), so authorization and acknowledgement
     * can never match a later claim on the same pass id.
     */
    internal fun beginDeliveryTicket(
        context: Context,
        id: Long,
        declaredUnsaved: Boolean = false,
        declaredUnconfirmed: Boolean = false
    ): DeliveryTicket = Work.timed("claim") {
        beginDeliveryTicketImpl(context, id, declaredUnsaved, declaredUnconfirmed)
    }

    private fun beginDeliveryTicketImpl(
        context: Context,
        id: Long,
        declaredUnsaved: Boolean,
        declaredUnconfirmed: Boolean
    ): DeliveryTicket =
        when (val outer = FileJournal.withSession(context) { session ->
            // One retry for a single lost read: a transient fault must not lose the guard.
            val load = when (val l = loadState(context, session, retryUnreadableOnce = true)) {
                is Load.Ok -> l
                else -> return@withSession DeliveryTicket.Unreadable("ordering state unreadable")
            }
            val st = load.state
            if (!trustPages(st)) {
                return@withSession DeliveryTicket.Unreadable("fin evidence invalid")
            }
            if (id <= 0L) {
                // r62-B (I5): identity-less diagnostics still carry the ordering they claimed
                // over; the handoff revalidates that exact stamp, so a paused diagnostic can
                // never overwrite a newer recorded outcome.
                return@withSession DeliveryTicket.Publish(0, diagnosticStamp(st))
            }
            // r59-A (F6): authorization needs COMPLETE evidence. An unreadable finalized-id
            // set (dedup=0) or an id this store never issued cannot authorize a claim: the
            // alert would either duplicate a published pass or invent an identity.
            if (!st.dedupKnown) return@withSession DeliveryTicket.Unreadable("dedup evidence unreadable")
            // r60-A (G7): a claim is a RECOVERY boundary too — an incomplete ring cannot
            // authorize a publication, because the completion it would alert is not evidence.
            if (!st.historyKnown) {
                return@withSession DeliveryTicket.Unreadable("history evidence incomplete")
            }
            if (!deliveryIdentityKnown(st, id)) {
                return@withSession DeliveryTicket.Unreadable("pass #$id not known to this store")
            }
            val ev = deliveryEval(st, id, declaredUnsaved, declaredUnconfirmed)
            if (ev.blocked != null) return@withSession DeliveryTicket.Skip(ev.blocked)
            if (ev.capReached) return@withSession DeliveryTicket.Skip("delivery attempt cap reached")
            val next = st.copy(
                alertState = maxOf(st.alertState, id),
                delivery = Delivery(
                    id, DeliveryState.ATTEMPTED, ev.nextAttempt,
                    ev.nextUnsaved, ev.nextUnconfirmed
                ),
                // A real new claim supersedes an old invalid legacy diagnostic.
                deliveryDiagnostic = null
            )
            if (validateCandidate(next, next.fin) != null) {
                return@withSession DeliveryTicket.Unreadable("delivery evidence invalid")
            }
            when (val c = commit(context, session, load, next)) {
                Tx.Saved -> DeliveryTicket.Publish(ev.nextAttempt)
                Tx.Rejected -> DeliveryTicket.Indeterminate("attempt not durable")
                is Tx.Indeterminate -> DeliveryTicket.Indeterminate("attempt unconfirmed")
            }
        }) {
            is FileJournal.SessionResult.Locked -> outer.value
            is FileJournal.SessionResult.Unavailable -> DeliveryTicket.Indeterminate(outer.reason)
        }

    /** r59-A (F6) → r61-B (H5): role of an issued identity in this journal image. */
    private enum class DeliveryRole { COMPLETED, ACTIVE, RETIRED }

    /**
     * r62-B (I4): the ONE delivery transition predicate. Claim eligibility, pending selection,
     * handoff authorization and acknowledgement all read this evaluation from the same image.
     */
    private data class DeliveryEval(
        val role: DeliveryRole?,
        val currentAttempt: Int,
        val currentState: DeliveryState,
        val currentUnsaved: Boolean,
        val currentUnconfirmed: Boolean,
        val outstanding: Boolean,
        val nextAttempt: Int,
        val nextUnsaved: Boolean,
        val nextUnconfirmed: Boolean,
        val capReached: Boolean,
        val blocked: String?
    )

    private fun deliveryEval(
        st: Snap,
        id: Long,
        declaredUnsaved: Boolean = false,
        declaredUnconfirmed: Boolean = false
    ): DeliveryEval {
        val role = deliveryRole(st, id)
        val d = st.delivery
        val same = d.id == id && d.state != DeliveryState.NONE
        val curAttempt = if (same) d.attempts else 0
        val curState = if (same) d.state else DeliveryState.NONE
        val curUnsaved = same && d.unsaved
        val curUnconfirmed = same && d.durabilityUnconfirmed
        val outstanding = same && d.state == DeliveryState.ATTEMPTED &&
            d.attempts in 1..MAX_DELIVERY_ATTEMPTS
        val nextAttempt = if (same) d.attempts + 1 else 1
        val nextUnsaved = role != DeliveryRole.COMPLETED || curUnsaved || declaredUnsaved
        val nextUnconfirmed = curUnconfirmed || declaredUnconfirmed
        val newest = maxOf(d.id, st.alertState)
        val capReached = same && d.attempts >= MAX_DELIVERY_ATTEMPTS
        val blocked = when {
            role == null -> "pass #$id not known to this store"
            id <= st.alertPosted -> "already delivered"
            newest > id -> "superseded by #$newest"
            same && curState == DeliveryState.ACCEPTED -> "already delivered"
            else -> null
        }
        return DeliveryEval(
            role, curAttempt, curState, curUnsaved, curUnconfirmed, outstanding,
            nextAttempt, nextUnsaved, nextUnconfirmed, capReached, blocked
        )
    }

    /** The current ours-to-consume attempt, or null when the attempt is already consumed/stale. */
    private fun currentAttemptEval(st: Snap, id: Long, attempt: Int): DeliveryEval? {
        if (id <= 0L) return null
        val ev = deliveryEval(st, id)
        if (ev.blocked != null) return null
        if (st.alertState != id) return null
        if (ev.currentState != DeliveryState.ATTEMPTED || !ev.outstanding) return null
        if (attempt > 0 && ev.currentAttempt != attempt) return null
        if (ev.role != DeliveryRole.COMPLETED && !ev.currentUnsaved) return null
        if (ev.currentUnconfirmed && !ev.currentUnsaved) return null
        return ev
    }

    private fun deliveryRole(st: Snap, id: Long): DeliveryRole? {
        if (id <= 0L || id > st.lastId || id > MAX_FIN_ID) return null
        return when {
            st.completed?.id == id || id in st.fin || id in st.finLegacy -> DeliveryRole.COMPLETED
            id in st.reserved || st.pending?.id == id -> DeliveryRole.ACTIVE
            id in st.retired -> DeliveryRole.RETIRED
            else -> null
        }
    }

    /** r59-A (F6): an id may be claimed for delivery only if this store issued it. */
    private fun deliveryIdentityKnown(st: Snap, id: Long): Boolean =
        deliveryRole(st, id) != null

    /**
     * Record the outcome of the platform call that [beginDelivery] authorized.
     *
     * r56-B (RM10): a STALE completion (its pass was superseded at the claim while the platform
     * call was in flight — the paused-recovery case) may acknowledge its own posting, but never
     * relabel the delivery record a NEWER pass already owns.
     *
     * r57-A (D8): an identity-less diagnostic (id 0) records NOTHING — it never owned a claim,
     * and writing it would replace the live pass delivery record.
     */
    fun completeDelivery(context: Context, id: Long, state: DeliveryState) {
        completeDelivery(context, id, state, 0)
    }

    internal fun completeDelivery(context: Context, id: Long, state: DeliveryState, attempt: Int) {
        Work.timed("ack") { completeDeliveryImpl(context, id, state, attempt) }
    }

    private fun completeDeliveryImpl(context: Context, id: Long, state: DeliveryState, attempt: Int) {
        if (id <= 0L) return
        FileJournal.withSession(context) { session ->
            val load = loadState(context, session)
            if (load !is Load.Ok) return@withSession
            val st = load.state
            if (!trustPages(st)) return@withSession
            // r60-A (G7): an acknowledgement is evidence about a REAL, issued identity. It is
            // never recorded over incomplete dedup/history evidence nor for an identity this
            // store never handed out — that is how a false FAILED warning used to be
            // manufactured. A FAILED outcome of an issued-but-unsaved pass still records its
            // attempt (the start survived even when the completion did not).
            if (!st.dedupKnown || !st.historyKnown) return@withSession
            // r62-B (I4): only the OUTSTANDING ATTEMPTED attempt (and the exact attempt token
            // the claim authorized) may be consumed. A consumed FAILED/ACCEPTED/UNCONFIRMED
            // attempt is immutable — an unsolicited ACK cannot relabel or re-open it.
            val ev = currentAttemptEval(st, id, attempt) ?: return@withSession
            if (state == DeliveryState.NONE) return@withSession
            val role = ev.role ?: return@withSession
            val unsaved = ev.currentUnsaved || role != DeliveryRole.COMPLETED ||
                ev.currentUnconfirmed
            val next = st.copy(
                delivery = Delivery(
                    id, state, ev.currentAttempt, unsaved, ev.currentUnconfirmed
                ),
                alertPosted = if (state == DeliveryState.ACCEPTED) maxOf(st.alertPosted, id)
                else st.alertPosted
            )
            if (next != st && validateCandidate(next, next.fin) == null) commit(context, session, load, next)
        }
    }

    /** Kept for callers/tests that only have a positive result. */
    fun markPosted(context: Context, id: Long) = completeDelivery(context, id, DeliveryState.ACCEPTED)

    /**
     * Recovery: an intended alert that was never (confirmably) posted. Bounded — a store whose
     * delivered-marker write keeps failing no longer retries the same alert forever.
     */
    fun pendingAlert(context: Context): Completion? = Work.timed("pending-alert") {
        val st = trustedSnapshotOf(context) ?: return@timed null
        // r60-A (G7): recovery is a claim boundary — complete history and dedup evidence are
        // REQUIRED. Separator-only or unknown history authorizes NO platform call at all.
        if (!st.historyKnown || !st.dedupKnown) return@timed null
        // r61-B (H5): ambiguous/invalid historical delivery evidence is a DIAGNOSTIC, not a
        // recoverable delivery record; it authorizes no automatic publication.
        if (st.deliveryDiagnostic != null) return@timed null
        val c = st.completed ?: return@timed null
        if (c.id <= st.alertPosted) return@timed null
        if (st.alertState <= 0L || deliveryRole(st, st.alertState) == null) return@timed null
        if (st.delivery.state != DeliveryState.NONE && st.delivery.id <= 0L) return@timed null
        // r62-B (I4): recovery selection uses the SAME transition predicate as the claim. If a
        // claim would be skipped as superseded/capped/non-recoverable, recovery offers nothing.
        val ev = deliveryEval(st, c.id)
        if (ev.blocked != null || ev.capReached) return@timed null
        if (st.delivery.state != DeliveryState.NONE && st.delivery.id == c.id &&
            !st.delivery.pending
        ) return@timed null
        return@timed c
    }

    /**
     * r61-B (H6): read-only ordering revalidation for a handoff already authorized by a
     * durable claim. True only while that exact claim is still the current, unposted,
     * non-superseded attempt — the publication fence calls this immediately before handing
     * the notification to the platform.
     */
    internal fun deliveryStillAuthorized(context: Context, id: Long): Boolean =
        Work.timed("delivery-auth") { deliveryStillAuthorizedImpl(context, id, 0, null) }

    internal fun deliveryStillAuthorized(
        context: Context,
        id: Long,
        attempt: Int,
        diagnostic: DiagnosticStamp?
    ): Boolean = Work.timed("delivery-auth") {
        deliveryStillAuthorizedImpl(context, id, attempt, diagnostic)
    }

    private fun deliveryStillAuthorizedImpl(
        context: Context,
        id: Long,
        attempt: Int,
        diagnostic: DiagnosticStamp?
    ): Boolean {
        if (id <= 0L) {
            // r62-B (I5): an identity-less diagnostic is authorized only while the ordering it
            // claimed over is unchanged — a newer recorded outcome wins.
            if (diagnostic == null) return true
            val st = trustedSnapshotOf(context) ?: return false
            return diagnosticStamp(st) == diagnostic
        }
        val st = trustedSnapshotOf(context) ?: return false
        if (!st.historyKnown || !st.dedupKnown) return false
        if (st.deliveryDiagnostic != null) return false
        val ev = currentAttemptEval(st, id, attempt) ?: return false
        if (ev.blocked != null) return false
        if (ev.role != DeliveryRole.COMPLETED && !ev.currentUnsaved) return false
        if (ev.currentUnconfirmed && !ev.currentUnsaved) return false
        return true
    }

    /* ------------------------------------------------------------------ storage */

    private sealed class Tx {
        object Saved : Tx()
        object Rejected : Tx()
        class Indeterminate(val reason: String, val cause: IndeterminateCause) : Tx()
    }

    /**
     * ONE transaction against the FILE store (E1): the encoded image, the changed fin pages
     * and the witness land together in one atomic-rename sequence, under the session lock the
     * caller already holds. The authoritative bytes only move via [FileJournal.Session.commit];
     * a rejection leaves the live directory byte-for-byte as it was — there is no memory image
     * that could run ahead, and a later unrelated write can never resurrect a rejected one.
     *
     * The legacy-visible copies for the EventLog readers ([mirrorLegacyCopies]) are written
     * only AFTER a durable journal commit — they may lag, but can never run ahead of the
     * confirmed journal.
     */
    private fun commit(context: Context, session: FileJournal.Session, load: Load.Ok, next: Snap): Tx {
        // r61-C (H10): a known-invalid page can never be carried into a new (Saved) generation.
        val sameFin = next.fin === load.state.fin
        if (!trustPages(load.state)) {
            Log.w(TAG, "commit refused: existing fin page evidence invalid")
            return Tx.Rejected
        }
        if (!sameFin && !trustPages(next)) {
            Log.w(TAG, "commit refused: candidate fin page evidence invalid")
            return Tx.Rejected
        }
        // r59-A (F5): the SAME central validator the loader runs gates the commit — an
        // invalid candidate never reaches the filesystem (no image, no page, no witness).
        val invalid = validateCandidate(next, next.fin)
        if (invalid != null) {
            Log.w(TAG, "candidate state refused before commit: $invalid")
            return Tx.Rejected
        }
        // r58-B (E12): which fin PAGES this transaction must (re)write — a sha256 comparison
        // against the shas the state was read from, O(number of pages). A migrated predecessor
        // record (or the flat pre-r59 layout) writes every populated page once: there is no
        // generation to link the unchanged ones from. A packed tree only rewrites its changed
        // page (the metadata tree is rewritten as one bounded extra file).
        val forceAll = load.migratedFromBlob || load.generation == null
        val pageWrites = pageChanges(load.pageShas, next.fin, forceAll)
        val encoded = encode(next, next.fin.manifest())
        val shas = next.fin.shaByPage()
        val indexMarker = if (next.fin.isTree) next.fin.manifest() else null
        val extraFiles = LinkedHashMap<String, String>()
        if (next.fin.isTree) {
            // r62-B: every packed transaction must publish matching finmeta — including
            // metadata-only commits of a loaded unchanged tree (the session carries the
            // source generation's authenticated bytes) and unrelated history/claim/ack writes.
            val rootCount = next.fin.treeRootCount()
            val marker = next.fin.manifest()
            if (rootCount == null ||
                marker != FinTree.marker(rootCount.first, rootCount.second) ||
                FinTree.parseMarker(marker) == null
            ) {
                Log.w(TAG, "candidate refused: packed fin tree marker inconsistent")
                return Tx.Rejected
            }
            val bytes = next.fin.pendingTreeBytes
            if (bytes != null) {
                if (!FinTree.bytesMatch(bytes, rootCount.first, rootCount.second)) {
                    Log.w(TAG, "candidate refused: packed finmeta bytes inconsistent")
                    return Tx.Rejected
                }
                extraFiles[FIN_TREE_FILE] = String(bytes, Charsets.US_ASCII)
            } else if (load.generation == null) {
                Log.w(TAG, "candidate refused: packed finmeta has no source generation")
                return Tx.Rejected
            }
        }
        // r59-A (F1/F2): ONE generation is staged and published by ONE atomic rename.
        return when (val w = session.commit(encoded, pageWrites, shas, load.generation,
            indexMarker, extraFiles, next.fin.pageCounts())) {
            is FileJournal.Write.Saved -> {
                mirrorLegacyCopies(context, next)
                releaseConcludedHandles(context, session.dir, load.state, next)
                releaseConcludedLocalHandles(context, session.dir, next)
                Tx.Saved
            }
            is FileJournal.Write.Rejected -> {
                Log.w(TAG, "journal commit rejected — live bytes unchanged")
                Tx.Rejected
            }
            is FileJournal.Write.Indeterminate -> {
                Log.w(TAG, "journal commit uncertain: ${w.reason}")
                Tx.Indeterminate(w.reason, when (w.cause) {
                    FileJournal.IndeterminateCause.SWITCH_FAILED -> IndeterminateCause.SWITCH_FAILED
                    FileJournal.IndeterminateCause.SWITCH_NOT_LANDED -> IndeterminateCause.SWITCH_NOT_LANDED
                    FileJournal.IndeterminateCause.POST_SWITCH_STAT -> IndeterminateCause.POST_SWITCH_STAT
                    FileJournal.IndeterminateCause.DURABILITY_BARRIER -> IndeterminateCause.DURABILITY_BARRIER
                    FileJournal.IndeterminateCause.PUBLISHED_UNVERIFIED -> IndeterminateCause.PUBLISHED_UNVERIFIED
                    FileJournal.IndeterminateCause.OTHER -> IndeterminateCause.OTHER
                })
            }
        }
    }

    /** Page payload: one `id:digest` entry per line, ids ascending (canonical). */
    internal fun finPagePayload(entries: List<Pair<Long, String>>): String =
        entries.joinToString("\n") { "${it.first}:${it.second}" }

    /**
     * r58-B (E12): diff the SHAs, not the payloads. Rewrite a page only when its sha256 moved;
     * after a migration write every populated page once. A page that dropped out of the index
     * is simply absent from the new generation — nothing to delete.
     */
    private fun pageChanges(
        currentShas: Map<Int, String>,
        next: FinIndex,
        forceAll: Boolean
    ): Map<Int, String> {
        val writes = LinkedHashMap<Int, String>()
        if (next.isTree) {
            val candidates = if (forceAll) next.pageNumbers() else next.dirtyPages()
            for (page in candidates.sorted()) {
                val nextSha = next.pageSha(page)
                val prevSha = currentShas[page]
                if (nextSha != null && (forceAll || nextSha != prevSha)) {
                    writes[page] = next.pagePayload(page)!!
                }
            }
            return writes
        }
        for (page in next.pageNumbers().toSortedSet()) {
            val nextSha = next.pageSha(page)
            val prevSha = currentShas[page]
            if (nextSha != null && (forceAll || nextSha != prevSha)) {
                writes[page] = next.pagePayload(page)!!
            }
        }
        return writes
    }

    internal fun parseFinPage(payload: String): Map<Long, String> {
        val out = LinkedHashMap<Long, String>()
        if (payload.isNotEmpty()) {
            for (line in payload.split('\n')) {
                if (line.isEmpty()) throw IllegalArgumentException("malformed fin page entry")
                val i = line.indexOf(':')
                val idText = if (i > 0) line.substring(0, i) else null
                val id = canonicalUnsignedLong(idText)?.takeIf { it > 0L }
                val digest = if (i > 0) line.substring(i + 1) else null
                if (id == null || digest.isNullOrEmpty() || !digestValid(digest)) {
                    throw IllegalArgumentException("malformed fin page entry")
                }
                Work.entriesParsed.incrementAndGet()
                // r59-A (F5): duplicate ids are a contradiction, not a last-write-wins update.
                if (out.put(id, digest) != null) {
                    throw IllegalArgumentException("duplicate fin page entry #$id")
                }
            }
        }
        return out
    }

    /**
     * r57-A (D1): the keys the pre-journal readers (EventLog.list/fixCount/lastRun) consume,
     * copied into the SHARED store only by a transaction that already proved durable. They are
     * write-through caches, never authority — a failed copy costs nothing but freshness.
     */
    @SuppressLint("ApplySharedPref", "UseKtx")   // synchronous copy + plain edit: mirrors SafeStore's style
    private fun mirrorLegacyCopies(context: Context, s: Snap) {
        val prefs = SafeStore.prefs(context) ?: return
        try {
            val e = prefs.edit()
            if (s.lastRunMs > 0L) e.putLong(EventLog.KEY_LAST, s.lastRunMs) else e.remove(EventLog.KEY_LAST)
            if (s.creditId > 0L) e.putLong(EventLog.KEY_CREDIT_ID, s.creditId) else e.remove(EventLog.KEY_CREDIT_ID)
            when (val n = s.count) {
                is Count.Value -> e.putString(EventLog.KEY_FIX_COUNT, n.n.toString())
                is Count.Malformed -> e.putString(EventLog.KEY_FIX_COUNT, n.raw)
                else -> e.remove(EventLog.KEY_FIX_COUNT)
            }
            // When the history evidence is INCOMPLETE the previous ring bytes are the only
            // copy — never delete them and never overwrite them with a partial state.
            if (s.historyKnown) e.putString(EventLog.KEY, RingLog.encode(s.history))
            e.commit()
        } catch (t: Throwable) {
            Log.w(TAG, "legacy mirror copies not written (non-authoritative)", t)
        }
    }

    /**
     * ONE authoritative read of the FILE store, under the caller's session lock (E1/E3).
     * Nothing is cached: every writer re-reads the live image, so a contending writer always
     * derives from the winner's committed state and an Unreadable/Invalid image refuses the
     * mutation (fail closed) instead of falling through.
     *
     * [retryUnreadableOnce] keeps the single-lost-read grace the delivery guard has always
     * had; everything else refuses on the first fault.
     */
    private fun loadState(
        context: Context,
        session: FileJournal.Session,
        retryUnreadableOnce: Boolean = false
    ): Load {
        pruneOwnerProbes()
        val first = loadImage(context, session)
        return if (first is Load.Unreadable && retryUnreadableOnce) {
            loadImage(context, session)
        } else first
    }

    private fun loadImage(context: Context, session: FileJournal.Session): Load {
        // r61-A (H4): liveness probes are scoped to the ACTUAL session directory passed to
        // them; there is no process-global directory hint to go stale across instances.
        // r60-A (G1): the listing is TYPED evidence. An UNREADABLE listing is never "no
        // published generation" — it refuses the load (so no writer can migrate over the
        // journal); only a SUCCESSFUL empty listing reaches the generation-zero flat layout.
        val generations = when (val listing = session.generationListing()) {
            is FileJournal.Session.Listing.Unreadable -> return Load.Unreadable
            is FileJournal.Session.Listing.Ok -> listing.generations
        }
        if (generations.isNotEmpty()) {
            // r59-A (F1): only PUBLISHED generations compete; staging debris from an interrupted
            // commit is invisible. The newest one is authoritative — if it does not verify, the
            // committed data is damaged and the store refuses (fail closed) rather than silently
            // rolling back to a generation that knows less.
            return decodeGeneration(session, generations.first())
        }
        // Pre-r59 flat layout (generation 0, written by the pinned 414152b release): the image
        // directly in the journal directory, OWUHED by its v1 witness and modulo-32 pages.
        return when (val image = session.readLegacyImage()) {
            is FileJournal.Read.Ok -> decodePredecessorFlat(session, image.text, image.bytes)
            is FileJournal.Read.Unreadable -> Load.Unreadable
            FileJournal.Read.Absent -> when (val witness = session.readLegacyWitness()) {
                // E6: a WITNESS without the image means the store WAS initialized and the
                // image was deleted (with any mirrors around) — damaged, never fresh-install:
                // no write may proceed and no finalized id may be re-allocated.
                is FileJournal.Read.Ok -> Load.Invalid("journal image deleted (store was initialized)")
                is FileJournal.Read.Unreadable -> Load.Unreadable
                // r61-A (H1): orphaned flat fin pages (no image, no witness) are initialized
                // evidence with missing authority — never a fresh install that may be migrated
                // over and then have its only evidence deleted by collection.
                FileJournal.Read.Absent -> when (val pages = session.pageNames(null)) {
                    is FileJournal.Session.PageNames.Unreadable -> Load.Unreadable
                    is FileJournal.Session.PageNames.Ok -> if (pages.pages.isNotEmpty()) {
                        Load.Invalid("orphaned flat fin page artifacts")
                    } else {
                        // Genuinely uninitialized: upgrade from the pinned predecessor, then fall
                        // back to the flat keys — a refused adoption is RETRIED on next use (E5).
                        migrate(context)
                    }
                }
            }
        }
    }

    /**
     * r60-A (G2): the generation-zero predecessor decoder.
     *
     * The immediately preceding release (414152b) wrote the SAME flat layout but kept fin
     * entries on 32 MODULO shards and vouched for the image with a `witness v1` (image digest
     * only). The block decoder refuses those pages, so a completed journal from the last
     * build could not be opened at all. This decoder verifies the v1 witness and the image
     * digest under the predecessor's original rules, accepts modulo-32 page ownership
     * EXCLUSIVELY (no mixed/block ownership; block pages arrived with the v2 generation
     * layout), and REPARTITIONS the entries into the block layout in memory — the next commit
     * publishes it as one generation.
     */
    private fun decodePredecessorFlat(
        session: FileJournal.Session,
        imageText: String,
        imageBytes: ByteArray
    ): Load {
        val witnessText = when (val w = session.readLegacyWitness()) {
            is FileJournal.Read.Ok -> w.text
            is FileJournal.Read.Unreadable -> return Load.Unreadable
            FileJournal.Read.Absent -> return Load.Invalid("predecessor witness missing")
        }
        val witnessSha = parsePredecessorWitness(witnessText)
            ?: return Load.Invalid("predecessor witness malformed")
        if (FileJournal.sha256Hex(imageBytes) != witnessSha) {
            return Load.Invalid("predecessor image does not match its witness")
        }
        return decodeWithPages(session, null, imageText, witness = null, predecessorOwnership = true)
    }

    /** The predecessor's witness: `witness v1` / `rev=<n>` / `sha256(image)` — nothing else. */
    private fun parsePredecessorWitness(text: String): String? {
        val lines = text.split('\n')
        if (lines.size != 3 || lines[0] != "witness v1") return null
        if (!lines[1].startsWith("rev=")) return null
        val rev = lines[1].removePrefix("rev=")
        if (!CANONICAL_UINT.matches(rev) || rev.toLongOrNull() == null) return null
        if (!lines[2].startsWith("sha=")) return null
        val sha = lines[2].removePrefix("sha=")
        return sha.takeIf { SHA256_HEX.matches(it) }
    }

    /**
     * r59-A (F1/F2): decode ONE published generation and VERIFY it whole.
     *
     * The witness is the root of trust: it names the generation, the image digest and
     * `sha256:length` of every page, and carries a checksum over its own description. Any
     * disagreement — generation vs directory, image vs witness, image manifest vs witness,
     * page bytes vs witness, a foreign or missing page, a truncated witness — refuses the
     * load. A generation that exists is a committed generation; it is never patched up.
     */
    private fun decodeGeneration(session: FileJournal.Session, generation: Long): Load {
        val witnessRead = when (val w = session.readWitness(generation)) {
            is FileJournal.Read.Ok -> w
            is FileJournal.Read.Unreadable -> return Load.Unreadable
            FileJournal.Read.Absent -> return Load.Invalid("witness missing for generation $generation")
        }
        val witness = parseWitness(witnessRead.text, witnessRead.bytes)
            ?: return Load.Invalid("witness malformed for generation $generation")
        if (witness.generation != generation) {
            return Load.Invalid("witness generation ${witness.generation} does not match $generation")
        }
        val imageRead = when (val r = session.readImage(generation)) {
            is FileJournal.Read.Ok -> r
            is FileJournal.Read.Unreadable -> return Load.Unreadable
            FileJournal.Read.Absent -> return Load.Invalid("journal image deleted (generation $generation)")
        }
        if (FileJournal.sha256Hex(imageRead.bytes) != witness.imageSha) {
            return Load.Invalid("journal image does not match its witness")
        }
        return decodeWithPages(session, generation, imageRead.text, witness)
    }

    /** One verified generation witness. */
    private class Witness(
        val generation: Long,
        val imageSha: String,
        /** page → sha256 (content hashes; the manifest inside the image carries the entries). */
        val pageShas: Map<Int, String>,
        /** r61-D (H13): bounded packed-tree root/count for a large page set; null = inline. */
        val indexRoot: String? = null,
        val indexCount: Int = 0
    )

    private fun parseWitness(text: String, raw: ByteArray = text.toByteArray(Charsets.UTF_8)): Witness? {
        if (!text.startsWith("witness v2\n")) return null
        val lines = text.split('\n')
        // r61-C (H10): the v2 witness grammar is CANONICAL — no empty lines, exactly the
        // ordered field set (gen, rev, image, ascending page lines), one final end= line, and
        // the checksum covers the exact prefix bytes.
        if (lines.size < 5 || lines.any { it.isEmpty() }) return null
        if (lines.count { it.startsWith("end=") } != 1) return null
        val endLine = lines.last()
        if (!endLine.startsWith("end=")) return null
        val endValue = endLine.removePrefix("end=")
        if (!SHA256_HEX.matches(endValue)) return null
        val endBytes = endLine.toByteArray(Charsets.UTF_8)
        if (raw.size <= endBytes.size) return null
        val bodyBytes = raw.copyOfRange(0, raw.size - endBytes.size)
        if (!raw.copyOfRange(raw.size - endBytes.size, raw.size).contentEquals(endBytes)) return null
        if (FileJournal.sha256Hex(bodyBytes) != endValue) return null
        if (!lines[1].startsWith("gen=") || !lines[2].startsWith("rev=") ||
            !lines[3].startsWith("image=")
        ) return null
        val genRaw = lines[1].removePrefix("gen=")
        val generation = canonicalUnsignedLong(genRaw)?.takeIf { it > 0L } ?: return null
        val revRaw = lines[2].removePrefix("rev=")
        val revision = canonicalUnsignedLong(revRaw) ?: return null
        if (revision != generation) return null
        val imageSha = lines[3].removePrefix("image=")
        if (!SHA256_HEX.matches(imageSha)) return null
        var indexRoot: String? = null
        var indexCount = 0
        val pageShas = LinkedHashMap<Int, String>()
        val bodyLines = lines.subList(4, lines.size - 1)
        if (bodyLines.size == 1 && bodyLines[0].startsWith("index=")) {
            val rest = bodyLines[0].removePrefix("index=")
            val j = rest.indexOf(':')
            if (j <= 0 || rest.indexOf(':', j + 1) >= 0) return null
            val root = rest.substring(0, j)
            if (!SHA256_HEX.matches(root)) return null
            val cnt = canonicalUnsignedInt(rest.substring(j + 1))?.takeIf { it > 0 } ?: return null
            indexRoot = root
            indexCount = cnt
        } else {
            for (line in bodyLines) {
                if (!line.startsWith("page=")) return null
                val rest = line.removePrefix("page=")
                val j = rest.indexOf(':')
                if (j <= 0 || rest.indexOf(':', j + 1) >= 0) return null
                val pageRaw = rest.substring(0, j)
                val page = canonicalUnsignedInt(pageRaw)?.takeIf { it >= 0 } ?: return null
                val sha = rest.substring(j + 1)
                if (!SHA256_HEX.matches(sha)) return null
                val prev = pageShas.keys.lastOrNull()
                if (prev != null && page <= prev) return null
                pageShas[page] = sha
            }
        }
        return Witness(generation, imageSha, pageShas, indexRoot, indexCount)
    }

    /**
     * Decode the strict v3 record and fold in the fin evidence its manifest vouches for. The
     * manifest, the witness (when there is one) and the durable page files must agree EXACTLY
     * (set of pages, entry counts, hashes) — any mismatch is a torn or damaged state and
     * REFUSES the load, never silently shrinks the finalized-evidence set (E6).
     */
    private fun decodeWithPages(
        session: FileJournal.Session,
        generation: Long?,
        imageText: String,
        witness: Witness? = null,
        predecessorOwnership: Boolean = false
    ): Load {
        val parsed = decode(imageText, strict = true)
        val rec = when (parsed) {
            is Parsed.Ok -> parsed.result
            is Parsed.Bad -> return Load.Invalid(parsed.reason)
        }
        val manifests = rec.finPages                      // "page:entries:sha256" triples or @root:count
        val manifestByPage = LinkedHashMap<Int, Pair<Int, String>>()
        val treeMarker = if (manifests.size == 1) FinTree.parseMarker(manifests[0]) else null
        if (manifests.size == 1 && manifests[0].startsWith("@") && treeMarker == null) {
            return Load.Invalid("fin tree marker")
        }
        if (treeMarker != null && predecessorOwnership) return Load.Invalid("predecessor fin tree marker")
        var totalEntries = 0L
        var previousPage: Int? = null
        if (treeMarker == null) {
            for (m in manifests) {
                val parts = m.split(':')
                // r60-B (G8): EXACT arity — page:entries:sha256 and nothing else.
                if (parts.size != 3) return Load.Invalid("fin manifest arity")
                val page = canonicalUnsignedInt(parts.getOrNull(0))
                // r61-C: legacy modulo-32 shards predate the block-page cap and may carry more
                // than FIN_PAGE_MAX entries; only the new block pages are bounded by it.
                val countLimit = if (predecessorOwnership) Int.MAX_VALUE else FIN_PAGE_MAX
                val count = canonicalUnsignedInt(parts.getOrNull(1))
                    ?.takeIf { it in 0..countLimit }
                val sha = parts.getOrNull(2)
                if (page == null || count == null ||
                    sha.isNullOrEmpty() || !SHA256_HEX.matches(sha)
                ) {
                    return Load.Invalid("fin manifest")
                }
                if (previousPage != null && page <= previousPage) {
                    return Load.Invalid("fin manifest order")
                }
                previousPage = page
                if (manifestByPage.containsKey(page)) return Load.Invalid("fin manifest duplicate")
                manifestByPage[page] = count to sha
                totalEntries += count.toLong()
                if (totalEntries > Int.MAX_VALUE.toLong()) return Load.Invalid("fin manifest total")
            }
            // r59-A (F2): the witness and the image manifest must vouch for the SAME pages — a
            // completed image beside a witness that names another generation (or other bytes) is
            // contradictory evidence, not a preference.
            if (witness != null) {
                if (witness.indexRoot != null) {
                    return Load.Invalid("witness index beside inline manifest")
                }
                val manifestShas = manifestByPage.mapValues { it.value.second }
                if (witness.pageShas != manifestShas) {
                    return Load.Invalid("image manifest does not match the witness")
                }
            }
        } else if (witness != null) {
            if (witness.indexRoot != treeMarker.first || witness.indexCount != treeMarker.second) {
                return Load.Invalid("image fin tree does not match the witness")
            }
        }
        val genDir = generation?.let { session.generationDir(it) }
        val trust = genDir?.let { PageTrust.of(it) }
        val predecessorEntries = LinkedHashMap<Long, String>()
        val pageShas = HashMap<Int, String>()
        if (!predecessorOwnership) {
            // r60-B (G13): the manifest is the index. Its pages are NOT read here — each page
            // materializes on demand through [loadVerifiedFinPage], which re-runs every
            // per-page check the eager scan used to run (sha, declared count, size, ownership,
            // uniqueness, digest grammar). The whole-generation relations stay eager: the
            // witness vouches for exactly this page set (above) and the on-disk page names must
            // equal the manifest (below). A corrupt page refuses the first op that names it.
            if (treeMarker == null) pageShas.putAll(manifestByPage.mapValues { it.value.second })
        } else {
            // r61-C (H7): the known v1 predecessor format (414152b) owns pages EXCLUSIVELY by
            // modulo-32. No separate historical v1 block-ownership format exists — block pages
            // arrived with the generation/v2-witness layout, so mixed ownership is refused.
            val parsedPages = LinkedHashMap<Int, Map<Long, String>>()
            for ((page, expected) in manifestByPage) {
                when (val r = session.readLegacyPage(page)) {
                    is FileJournal.Read.Ok -> {
                        val entries = try {
                            parseFinPage(r.text)
                        } catch (_: IllegalArgumentException) {
                            return Load.Invalid("fin page $page malformed")
                        }
                        val sha = FileJournal.sha256Hex(r.bytes)
                        if (entries.size != expected.first || sha != expected.second) {
                            return Load.Invalid("fin page $page manifest mismatch")
                        }
                        Work.pagesLoaded.incrementAndGet()
                        parsedPages[page] = entries
                    }
                    is FileJournal.Read.Unreadable -> return Load.Unreadable
                    FileJournal.Read.Absent -> return Load.Invalid("fin page $page missing")
                }
            }
            // Duplicate/invalid entries are checked across ALL pages before ownership so a
            // duplicate stays a duplicate even when one copy also sits in a wrong page.
            for ((_, entries) in parsedPages) {
                for ((id, digest) in entries) {
                    if (id <= 0L || id > MAX_FIN_ID) return Load.Invalid("fin identity #$id")
                    if (!digestValid(digest)) return Load.Invalid("fin digest for #$id")
                    if (predecessorEntries.containsKey(id)) {
                        return Load.Invalid("duplicate fin entry for #$id across legacy pages")
                    }
                    predecessorEntries[id] = digest
                }
            }
            for ((page, entries) in parsedPages) {
                for (id in entries.keys) {
                    if (legacyFinShardOf(id) != page) {
                        return Load.Invalid("fin entry #$id in wrong page")
                    }
                }
            }
        }
        // Foreign debris or a torn commit: a page file the image does not vouch for is fatal.
        // r60-A (G1): the page enumeration is TYPED as well — an unreadable listing is an
        // unresolved authority, never an empty page set that matches nothing/everything.
        val names = when (val l = session.pageNames(generation)) {
            is FileJournal.Session.PageNames.Unreadable -> return Load.Unreadable
            is FileJournal.Session.PageNames.Ok -> l.pages
        }
        if (treeMarker == null) {
            if (names != manifestByPage.keys) {
                return Load.Invalid("fin page set does not match manifest")
            }
        } else {
            if (names.size != treeMarker.second) {
                return Load.Invalid("fin page set does not match manifest size")
            }
        }
        // r60-B (G13): the bounded index is built from the VERIFIED manifest; each page is
        // loaded and re-verified only when an operation actually names it.
        val fin = if (predecessorOwnership) {
            FinIndex.of(predecessorEntries.map { (id, digest) -> id to digest })
        } else if (treeMarker != null) {
            val dir = genDir ?: return Load.Invalid("fin tree without a generation")
            val tree = try {
                FinTree.load(File(dir, FIN_TREE_FILE), treeMarker.first, treeMarker.second)
            } catch (_: FinPageCorrupt) {
                return Load.Invalid("fin tree file missing or corrupt")
            }
            FinIndex.fromTree(tree, { page, count, sha ->
                loadVerifiedFinPage(session, generation!!, page, count to sha)
            }, trust = trust)
        } else {
            FinIndex.fromManifest(manifestByPage, { page ->
                loadVerifiedFinPage(session, generation!!, page, manifestByPage.getValue(page))
            }, trust = trust)
        }
        val state = rec.state.copy(fin = fin)
        // r59-A (F5): ONE validator, run here before Load.Ok and again before every commit.
        validateCandidate(state, fin)?.let { return Load.Invalid(it) }
        return Load.Ok(
            state,
            if (predecessorOwnership) emptyMap() else pageShas,
            generation = generation
        )
    }

    /**
     * r60-B (G13): the ONE place a finalized-evidence page is read. Every per-page invariant
     * the old eager scan enforced is re-checked here before a single entry is indexed, so a
     * corrupt, truncated, re-sealed or mis-owned page refuses the operation that names it
     * (thrown as [FinPageCorrupt], surfaced fail-closed by the session boundary).
     */
    private fun loadVerifiedFinPage(
        session: FileJournal.Session,
        generation: Long,
        page: Int,
        expected: Pair<Int, String>
    ): Pair<List<Pair<Long, String>>, String> {
        val r = session.readPage(generation, page)
        val payload = when (r) {
            is FileJournal.Read.Ok -> r.text
            is FileJournal.Read.Unreadable -> throw FinPageCorrupt("fin page $page unreadable")
            FileJournal.Read.Absent -> throw FinPageCorrupt("fin page $page missing")
        }
        val entries = try {
            parseFinPage(payload)                        // rejects malformed + duplicate ids
        } catch (e: IllegalArgumentException) {
            throw FinPageCorrupt("fin page $page malformed: ${e.message}")
        }
        val sha = FileJournal.sha256Hex(r.bytes)
        if (entries.size > FIN_PAGE_MAX) throw FinPageCorrupt("fin page $page too large")
        if (entries.size != expected.first || sha != expected.second) {
            throw FinPageCorrupt("fin page $page manifest mismatch")
        }
        Work.pagesLoaded.incrementAndGet()
        val list = entries.entries.map { it.key to it.value }
        for ((id, digest) in list) {
            if (id <= 0L || id > MAX_FIN_ID) throw FinPageCorrupt("fin identity #$id")
            if (finShardOf(id) != page) throw FinPageCorrupt("fin entry #$id in wrong page")
            if (!digestValid(digest)) throw FinPageCorrupt("fin digest for #$id")
        }
        val sorted = list.zipWithNext().all { (a, b) -> a.first < b.first }
        val ordered = if (sorted) list else {
            Work.entriesSorted.addAndGet(list.size.toLong())
            list.sortedBy { it.first }
        }
        return ordered to payload
    }

    /**
     * r59-A (F5/F6): THE central candidate validator — run on every load before [Load.Ok]
     * and again before every commit, so a state is never adopted or written unless the whole
     * record and its indexed evidence agree.
     *
     * Grammar is enforced by [decode]; this covers the RELATIONS between the groups:
     *  - identity: active reservations, retirement, finalized ids and markers are disjoint;
     *    a marker is reserved and above its acknowledgement; the ordering floor covers every
     *    id the record mentions (acknowledgement included);
     *  - finalized evidence: canonical digests, unique ids, page ownership (the page index is
     *    the shard of the id);
     *  - completion: a record exists only over finalized evidence and carries usable alert
     *    text;
     *  - delivery: the transition table (state ⇔ identity ⇔ attempts ⇔ posted watermark).
     */
    private fun validateCandidate(st: Snap, fin: FinIndex): String? {
        validateCandidateCore(st, fin)?.let { return it }
        // r61-A (H3): ONE strict candidate gate also requires the strict encode/decode round-trip
        // to reproduce the exact image bytes — a candidate the next cold decode would refuse
        // can never become authority (readers or writers).
        val encoded = encode(st, fin.manifest())
        val parsed = decode(encoded, strict = true)
        if (parsed !is Parsed.Ok) {
            return "strict round-trip: ${(parsed as Parsed.Bad).reason}"
        }
        val manifest = parsed.result.finPages.joinToString(";")
        if (manifest != fin.manifest()) return "strict round-trip manifest"
        val reencoded = encode(parsed.result.state, manifest)
        if (reencoded != encoded) return "strict round-trip mismatch"
        return null
    }

    private fun validateCandidateCore(st: Snap, fin: FinIndex): String? {
        if (st.schema != 1) return "schema version"
        if (st.boot < 0L || st.boot > MAX_BOOT) return "boot range"
        if (st.seq < 0L || st.seq >= BOOT_SPAN) return "sequence range"
        if (st.creditId < 0L) return "credit id range"
        if (st.lastLogMono < 0L) return "monotonic range"
        if (st.lastRunMs < 0L) return "last run range"
        if (st.lastId < 0L || st.interruptNoted < 0L || st.alertState < 0L || st.alertPosted < 0L) {
            return "watermark range"
        }
        if (st.alertState > MAX_FIN_ID || st.alertPosted > MAX_FIN_ID || st.creditId > MAX_FIN_ID ||
            st.interruptNoted > MAX_FIN_ID
        ) return "watermark above the supported id range"
        // Eager pages (migrated predecessor evidence) are validated HERE before any index use;
        // lazy pages verify on materialization through loadVerifiedFinPage.
        for ((page, id, digest) in fin.eagerEntriesWithPage()) {
            if (id <= 0L || id > MAX_FIN_ID) return "fin identity #$id"
            if (finShardOf(id) != page) return "fin entry #$id in wrong page"
            if (!digestValid(digest)) return "fin digest for #$id"
        }
        // r60-A (G4): ids this record claims must stay inside the representable page space.
        if (st.lastId > MAX_FIN_ID || st.reserved.any { it > MAX_FIN_ID } ||
            st.retired.any { it > MAX_FIN_ID } || st.finLegacy.any { it > MAX_FIN_ID }
        ) {
            return "identity above the supported id range"
        }
        // r60-A (G5): a malformed MARKER flag and a VALID record of the same group are a
        // contradiction the strict decoder itself rejects — never adopt or commit both.
        if (st.startMalformed && st.pending != null) return "startMalformed with a pending marker"
        if (st.doneMalformed && st.completed != null) return "doneMalformed with a completion"
        if (st.reserved.any { it <= 0L } || st.retired.any { it <= 0L } || st.finLegacy.any { it <= 0L }) {
            return "identity range"
        }
        if (st.reserved.intersect(st.retired).isNotEmpty()) return "reservation is simultaneously retired"
        // r60-B (G13): per-page grammar (id range, digest grammar, uniqueness, page ownership,
        // declared count and sha256) is enforced by [loadVerifiedFinPage] whenever a page
        // materializes, so the SAME relations hold without parsing history no identity set
        // names. The cross-set relations below are bounded membership queries: page ownership
        // makes an id's page unique, so `in fin` reads at most ONE page per queried id.
        if (st.reserved.any { it in fin }) return "finalized id is still reserved"
        if (st.retired.any { it in fin }) return "finalized id is retired"
        // r60-B (G8): the ADOPTED legacy set is identity evidence of the same kind — it may
        // not overlap the indexed evidence, an active reservation or a retirement either.
        if (st.finLegacy.any { it in fin }) return "legacy fin overlaps indexed fin"
        if (st.finLegacy.intersect(st.reserved).isNotEmpty()) return "legacy fin id is reserved"
        if (st.finLegacy.intersect(st.retired).isNotEmpty()) return "legacy fin id is retired"
        // r60-B (G8): ownership is validated TOGETHER with the identity sets — a lease exists
        // only for its own ACTIVE reservation (never for a finalized, retired or foreign id).
        if (st.ownership.keys.any { it !in st.reserved }) return "ownership without a reservation"
        if (st.retired.any { it > st.interruptNoted }) return "retired above the watermark"
        val pending = st.pending
        if (pending != null) {
            if (pending.id <= 0L || pending.id > MAX_FIN_ID || pending.startedMs < 0L) return "pending marker"
            if (pending.id <= st.interruptNoted) return "pending marker already retired"
            if (pending.id !in st.reserved) return "pending marker unreserved"
        }
        val completed = st.completed
        if (completed != null) {
            if (completed.id <= 0L || completed.id > MAX_FIN_ID) return "completion identity"
            if (completed.completedMs <= 0L) return "completion identity"
            if (completed.id in st.retired) return "completed id is retired"
            if (completed.id in st.reserved) return "completed id is still reserved"
            if (pending != null && pending.id == completed.id) return "pending marker is completed"
            if (completed.id !in fin && completed.id !in st.finLegacy) {
                return "completion without finalized evidence"
            }
            if (completed.action != Reporter.Action.CANCEL_AND_QUIET.name &&
                (completed.title.isBlank() || completed.body.isBlank())
            ) return "completion alert text"
            if (st.alertState < completed.id) return "alert state below the completion"
        }
        // r61-C (H10): creditId is a FINALIZED, CREDITED identity — never an unrelated id.
        if (st.creditId > 0L) {
            if (st.creditId !in fin && st.creditId !in st.finLegacy) {
                return "credit id without finalized evidence"
            }
            if (st.creditId in st.reserved || st.creditId in st.retired) {
                return "credit id is not a finalized identity"
            }
            if (completed != null) {
                if (st.creditId > completed.id) return "credit id above the completion"
                if (completed.credited && st.creditId != completed.id) {
                    return "credited completion has another credit id"
                }
                if (!completed.credited && st.creditId == completed.id) {
                    return "uncredited completion retains its own credit id"
                }
            }
        }
        val floor = maxOf(
            st.pending?.id ?: 0L, st.completed?.id ?: 0L,
            st.reserved.maxOrNull() ?: 0L, st.retired.maxOrNull() ?: 0L,
            st.finLegacy.maxOrNull() ?: 0L, fin.lastId, st.alertState, st.alertPosted,
            st.delivery.id, st.deliveryDiagnostic?.id ?: 0L, st.interruptNoted, st.creditId
        )
        if (st.lastId < floor) return "ordering below the id evidence"
        // r61-B (H5): alert intent names a real issued identity (never an unissued watermark).
        if (st.alertState > 0L && deliveryRole(st, st.alertState) == null) {
            return "alert intent unissued"
        }
        return validateDeliveryTable(st)
    }

    /** r59-A (F6) → r60-A (G7) → r61-B (H5): the full delivery transition table. */
    private fun validateDeliveryTable(st: Snap): String? {
        val d = st.delivery
        if (d.id < 0L || d.attempts < 0) return "delivery range"
        if (d.id > st.lastId) return "delivery above the ordering floor"
        if (d.durabilityUnconfirmed && !d.unsaved) return "delivery unconfirmed without uncertainty"
        if (d.durabilityUnconfirmed && d.state == DeliveryState.NONE) {
            return "delivery unconfirmed without state"
        }
        val diag = st.deliveryDiagnostic
        if (diag != null) {
            if (diag.id < 0L || diag.id > st.lastId || diag.id > MAX_FIN_ID) return "delivery diagnostic range"
            if (diag.attempts !in 0..MAX_DELIVERY_ATTEMPTS) return "delivery diagnostic attempts"
            if (diag.state == DeliveryState.NONE) return "delivery diagnostic state"
            if (d.id != 0L || d.state != DeliveryState.NONE || d.attempts != 0 || d.unsaved) {
                return "delivery diagnostic beside delivery state"
            }
        }
        // r60-A (G7): the posted watermark is PROOF of a platform post, so it must name an
        // issued identity (never an identity that was never allocated).
        if (st.alertPosted > 0L && deliveryRole(st, st.alertPosted) == null) {
            return "posted watermark without a completion"
        }
        when (d.state) {
            DeliveryState.NONE -> {
                if (d.id != 0L) return "delivery NONE with an identity"
                if (d.attempts != 0) return "delivery NONE with attempts"
                if (d.unsaved) return "delivery NONE as an unsaved diagnostic"
            }
            DeliveryState.ACCEPTED -> {
                if (d.id <= 0L) return "accepted delivery without identity"
                val role = deliveryRole(st, d.id) ?: return "accepted delivery unissued"
                if (role != DeliveryRole.COMPLETED && !d.unsaved) {
                    return "accepted delivery without a completion"
                }
                if (d.attempts !in 1..MAX_DELIVERY_ATTEMPTS) return "accepted delivery without attempts"
                if (st.alertPosted < d.id) return "accepted delivery not posted"
                if (st.alertState < d.id) return "accepted delivery above the alert state"
            }
            DeliveryState.ATTEMPTED, DeliveryState.FAILED, DeliveryState.UNCONFIRMED -> {
                if (d.attempts !in 1..MAX_DELIVERY_ATTEMPTS) return "delivery attempts out of range"
                if (d.id <= 0L) return "delivery attempt without identity"
                val role = deliveryRole(st, d.id) ?: return "delivery attempt unissued"
                if (role != DeliveryRole.COMPLETED && !d.unsaved) {
                    return "delivery attempt not marked as an unsaved diagnostic"
                }
                if (st.alertState < d.id) return "delivery above the alert state"
                // An UNFINISHED attempt cannot sit on top of proof it was already posted.
                if (st.alertPosted >= d.id) return "pending attempt already posted"
            }
        }
        if (st.alertPosted > st.alertState) return "posted above the alert state"
        return null
    }

    /** r60-A (G7): the identity has durable COMPLETION evidence in this store. */
    private fun deliveryCompletionKnown(st: Snap, id: Long): Boolean =
        deliveryRole(st, id) == DeliveryRole.COMPLETED

    /**
     * r59-A (F5/F6) → r60-A (G7): normalisation for MIGRATION ONLY, and it INVENTS NOTHING.
     *
     * A predecessor record predates the strict relations, so its delivery tuple is reduced to
     * what its own evidence proves: no attempt counter and no posted proof means NO delivery
     * (the old code promoted ACCEPTED with zero attempts into a fabricated attempt); a
     * never-issued identity is dropped rather than adopted; the flat identity-less attempt
     * COUNTER stays a counter and never authorizes a recovery publication; a pending attempt
     * beside its own posted watermark keeps the attempt and drops the contradictory watermark;
     * an accepted claim without posted proof is an UNCONFIRMED attempt, never a posted one.
     * Watermarks only ever rise to cover ids the record itself mentions, and the ordering floor
     * still covers every mentioned id so nothing is re-issued.
     */
    private fun normaliseMigrated(s: Snap): Snap {
        val originalRawId = s.delivery.id
        val originalPosted = s.alertPosted
        var d = s.delivery
        var diagnostic: DeliveryDiagnostic? = null
        var alertPosted = s.alertPosted
        // Posted proof must name an issued identity; a valid watermark is never reduced.
        if (alertPosted > 0L && deliveryRole(s, alertPosted) == null) alertPosted = 0L
        val role = if (d.id > 0L) deliveryRole(s, d.id) else null
        when {
            d.state == DeliveryState.NONE -> {
                if (d.id <= 0L && d.attempts <= 0) {
                    d = Delivery()
                } else if (d.id <= 0L) {
                    // A bare identity-less attempt counter is a DIAGNOSTIC (no fabricated state).
                    diagnostic = DeliveryDiagnostic(0L, DeliveryState.FAILED,
                        d.attempts.coerceIn(0, MAX_DELIVERY_ATTEMPTS))
                    d = Delivery()
                } else if (d.attempts <= 0) {
                    // NONE with a mentioned identity and no attempts is NOT a failure.
                    d = Delivery()
                } else if (role == null) {
                    diagnostic = DeliveryDiagnostic(d.id, DeliveryState.FAILED,
                        d.attempts.coerceIn(1, MAX_DELIVERY_ATTEMPTS))
                    d = Delivery()
                } else {
                    d = Delivery(d.id, DeliveryState.FAILED,
                        d.attempts.coerceIn(1, MAX_DELIVERY_ATTEMPTS),
                        role != DeliveryRole.COMPLETED)
                }
            }
            d.id <= 0L -> {
                // E4 identity-less historical attempt counter → separate diagnostic.
                diagnostic = DeliveryDiagnostic(0L, d.state,
                    d.attempts.coerceIn(0, MAX_DELIVERY_ATTEMPTS))
                d = Delivery()
            }
            role == null -> {
                // An identity this store never issued cannot be a delivery record.
                diagnostic = DeliveryDiagnostic(d.id, d.state,
                    d.attempts.coerceIn(0, MAX_DELIVERY_ATTEMPTS))
                d = Delivery()
            }
            d.state == DeliveryState.ACCEPTED && d.attempts < 1 -> {
                // No attempt evidence: an accepted ack cannot be proven; keep only real proof.
                d = Delivery()
            }
            else -> {
                val attempts = d.attempts.coerceIn(1, MAX_DELIVERY_ATTEMPTS)
                var state = d.state
                if (state == DeliveryState.ACCEPTED && alertPosted < d.id) {
                    // Accepted without posted proof is an UNCONFIRMED attempt.
                    state = DeliveryState.UNCONFIRMED
                }
                if (state != DeliveryState.ACCEPTED && alertPosted >= d.id) {
                    // The posted watermark wins over a contradictory pending/failed state.
                    state = DeliveryState.ACCEPTED
                }
                d = Delivery(d.id, state, attempts, role != DeliveryRole.COMPLETED)
            }
        }
        if (d.state == DeliveryState.ACCEPTED) alertPosted = maxOf(alertPosted, d.id)
        val completedId = s.completed?.id ?: 0L
        var alertState = when {
            s.alertState > 0L && deliveryRole(s, s.alertState) != null -> s.alertState
            completedId > 0L -> completedId
            else -> 0L
        }
        if (completedId > 0L) alertState = maxOf(alertState, completedId)
        if (alertPosted > 0L) alertState = maxOf(alertState, alertPosted)
        if (d.state != DeliveryState.NONE) alertState = maxOf(alertState, d.id)
        // r61-A (H3): validate/normalize the ordering seed BEFORE it can be multiplied:
        // a corrupt/overflowing boot or out-of-range seq is reset, while a readable boot
        // still contributes its boot*BOOT_SPAN ordering floor (never re-issuing old ids).
        val seedBoot = if (s.boot > 0L && s.boot <= MAX_BOOT) s.boot else 0L
        val seedSeq = if (seedBoot > 0L && s.seq in 0L until BOOT_SPAN) s.seq else 0L
        val seedFloor = if (seedBoot > 0L) seedBoot * BOOT_SPAN + seedSeq else 0L
        // r59-A (F3/F5): finalised evidence is part of the ordering floor too — a sharded or
        // adopted fin id above `last` must fence the next allocation, never be re-issued.
        val lastId = maxOf(
            s.lastId, alertState, alertPosted, d.id, s.interruptNoted, originalPosted,
            s.completed?.id ?: 0L, s.creditId, originalRawId,
            diagnostic?.id ?: 0L,
            s.pending?.id ?: 0L, s.reserved.maxOrNull() ?: 0L, s.retired.maxOrNull() ?: 0L,
            s.finLegacy.maxOrNull() ?: 0L, s.fin.lastId, seedFloor
        )
        return s.copy(
            boot = seedBoot, seq = seedSeq,
            delivery = d, deliveryDiagnostic = diagnostic,
            alertState = alertState, alertPosted = alertPosted, lastId = lastId
        )
    }

    private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

    /** r61-C (H10): canonical unsigned / signed decimal grammar (no '+', no leading zeros). */
    private val CANONICAL_UINT = Regex("^(0|[1-9][0-9]*)$")
    private val CANONICAL_SINT = Regex("^-?(0|[1-9][0-9]*)$")
    /** r61-C (H10): one owner token per reservation: `<pid>-<suffix>` (UUID or test token). */
    private val OWNER_TOKEN = Regex("^(0|[1-9][0-9]*)-[A-Za-z0-9]([A-Za-z0-9-]*[A-Za-z0-9])?$")

    private fun canonicalUnsignedLong(raw: String?): Long? {
        if (raw == null || !CANONICAL_UINT.matches(raw)) return null
        return raw.toLongOrNull()
    }

    private fun canonicalUnsignedInt(raw: String?): Int? =
        canonicalUnsignedLong(raw)?.takeIf { it <= Int.MAX_VALUE.toLong() }?.toInt()

    private fun canonicalSignedLong(raw: String?): Long? {
        if (raw == null || !CANONICAL_SINT.matches(raw)) return null
        return raw.toLongOrNull()
    }

    private fun canonicalNumber(raw: String?, strict: Boolean): Long? =
        if (strict) canonicalUnsignedLong(raw) else canonicalSignedLong(raw)

    /** An escaped field must already be in the encoder's exact canonical form. */
    private fun canonicalEscaped(raw: String): Boolean =
        validEscape(raw) && esc(unesc(raw)) == raw

    /** r59-A (F5): canonical digests — current, comparable-v2, or pre-r57 FNV evidence. */
    private val DIGEST_CANONICAL = Regex("^(v3|v2):[0-9a-f]{64}$")
    // r60-B (G8): the pre-r57 FNV digest is EXACTLY 16 hex chars — a longer bare-hex string
    // is not a "shorter sha256", it is an unknown encoding and therefore invalid evidence.
    private val DIGEST_LEGACY = Regex("^[0-9a-f]{16}$")

    internal fun digestValid(digest: String): Boolean =
        DIGEST_CANONICAL.matches(digest) || DIGEST_LEGACY.matches(digest)

    /**
     * E4: the file store is genuinely uninitialized (no image, no witness). Adopt the previous
     * authoritative record FIRST — the pinned predecessor's `journal_v2` blob, fin map included
     * (its `sentra_journal` prefs store; older builds kept the same blob in `sentra_guard`) —
     * preserving the complete fin map, reservations, count provenance, credit and delivery
     * state, and reading historical value types (attempts as Int). Only after both blob
     * generations are absent does the FLAT-KEY fallback apply.
     */
    private fun migrate(context: Context): Load =
        adoptPredecessorBlob(context, JOURNAL_FILE)          // 789594d-era authority
            ?: adoptPredecessorBlob(context, SafeStore.FILE) // pre-r57 authority (task E4 spec)
            ?: importLegacy(context)

    /**
     * Adopt one predecessor blob store. null = this store carries no journal blob (try the
     * next source); a refusal is [Load.Unreadable] — required evidence that cannot be read
     * blocks the adoption and is RETRIED on the next use (E5); a malformed blob is likewise
     * refused, never partially salvaged and never silently discarded.
     */
    private fun adoptPredecessorBlob(context: Context, file: String): Load? {
        val snap = when (val s = SafeStore.readPrefSnapshot(context, file)) {
            is SafeStore.ReadResult.Present -> s.value
            SafeStore.ReadResult.Absent -> return null
            else -> return Load.Invalid("predecessor journal unreadable")
        }
        return when (val raw = snap.string(KEY_BLOB)) {
            is SafeStore.ReadResult.Present -> adoptBlobRecord(snap, raw.value)
            is SafeStore.ReadResult.Malformed -> Load.Invalid("predecessor journal unreadable")
            SafeStore.ReadResult.Unreadable -> Load.Invalid("predecessor journal unreadable")
            SafeStore.ReadResult.Absent -> null
        }
    }

    private fun adoptBlobRecord(snap: SafeStore.PrefSnapshot, blob: String): Load {
        val parsed = decode(blob, strict = false)
        val predecessor = when (parsed) {
            is Parsed.Ok -> parsed.result
            is Parsed.Bad -> return Load.Invalid("predecessor journal malformed: ${parsed.reason}")
        }
        var state = predecessor.state
        // E2: an ACKNOWLEDGED pending marker in a predecessor record is retired historical
        // evidence — it is dropped from the ACTIVE slots and folded into the retired set (and
        // never re-derived as a reservation by decode), so the migrated image is grammar-valid.
        val acked = state.pending?.takeIf { it.id <= state.interruptNoted }
        if (acked != null) {
            state = state.copy(
                pending = null,
                retired = state.retired + acked.id,
                reserved = state.reserved - acked.id
            )
        }
        // E4: the COMPLETE fin map — the blob's inline entries plus the predecessor's fixed
        // shard keys (unhonoured duplicates or contradictions refuse the adoption, E5).
        for (shard in 0 until FIN_SHARDS) {
            when (val r = snap.string(finPageName(shard))) {
                is SafeStore.ReadResult.Present -> {
                    var fin = state.fin
                    for (part in r.value.split(',')) {
                        if (part.isEmpty()) continue
                        val i = part.indexOf(':')
                        val id = if (i > 0) part.substring(0, i).toLongOrNull() else null
                        val digest = if (i > 0) part.substring(i + 1) else null
                        if (id == null || id <= 0L || id > MAX_FIN_ID || digest.isNullOrEmpty()) {
                            return Load.Invalid("predecessor fin evidence malformed")
                        }
                        val prev = fin.get(id)
                        if (prev != null && prev != digest) {
                            return Load.Invalid("predecessor fin evidence contradicts itself")
                        }
                        fin = fin.with(id, digest)
                    }
                    state = state.copy(fin = fin)
                }
                SafeStore.ReadResult.Absent -> Unit
                else -> return Load.Invalid("predecessor fin evidence unreadable")
            }
        }
        val normalised = normaliseMigrated(state)
        // r61-A (H3): the SAME strict validator + round-trip gates adoption before any reader
        // or auxiliary writer (breakStableStreak included) can observe or commit it.
        validateCandidate(normalised, normalised.fin)?.let {
            return Load.Invalid("predecessor journal invalid: $it")
        }
        return Load.Ok(normalised, pageShas = emptyMap(), migratedFromBlob = true)
    }

    /**
     * E4/E5: a legacy numeric value of ANY historical type (Int from old builds, Long, or
     * text) reads tolerantly; null = the key is present but unreadable as a valid non-negative
     * number, which refuses the adoption instead of defaulting to zero.
     */
    private fun readLegacyInt(snap: SafeStore.PrefSnapshot, key: String): Int? =
        when (val r = snap.int(key)) {
            is SafeStore.ReadResult.Present -> r.value.takeIf { it >= 0 }
            SafeStore.ReadResult.Absent -> 0
            is SafeStore.ReadResult.Malformed -> null
            SafeStore.ReadResult.Unreadable -> null
        }

    /**
     * Flat-key fallback (pre-v2 store): adopt the old total once, atomically, with provenance.
     *
     * r56-A (RM5): malformed legacy history is adopted as INCOMPLETE — the raw key is left
     * exactly as it was (never overwritten, never deleted), and nothing downstream may credit
     * against history that cannot be interpreted. r56-A (RM6/RM7): reservations, ordering
     * floors, acknowledgements and credit evidence are imported and validated; a genuinely
     * fresh store starts from a known live ZERO; legacy credited ids get a valid representation
     * ([Snap.finLegacy]) that survives their own cold reload.
     *
     * r57-A (D4): a legacy history that cannot even be READ is no longer adopted (with
     * historyKnown=0 then permanently authoritative). Migration is REFUSED before anything is
     * cached or committed — originals stay untouched, every journal path (START, delivery
     * claim, streak break) fails closed, and the next use retries the migration once the read
     * fault clears.
     *
     * r57-A (D3): every legacy ordering/completion/ack/credit input is validated and folded
     * into the right set or floor — the singular credit id becomes finalized-credit evidence
     * (no reuse, no double credit), and the boot/sequence, completion and posted/delivery
     * watermarks raise the ordering floor so no new id is ever allocated under legacy evidence
     * (and no delivery is skipped "as already posted" because a new pass reused an old id). A
     * credited completion recorded without a total is PRIOR EVIDENCE: the store stays
     * incomplete, never a fresh zero.
     *
     * r58-A (E5): adoption is REFUSED whenever REQUIRED identity/credit/completion/delivery
     * evidence is unreadable — no defaulting-to-zero, no dedup-poisoning partial import, and
     * no auxiliary writer (break, history, claim) may commit over a failed import; the fault
     * is retried (cold included) until the evidence reads again. Historical value TYPES are
     * read tolerantly (attempts may be an Int from an older build).
     */
    private fun importLegacy(context: Context): Load {
        fun refused(what: String): Load = Load.Invalid("legacy $what unreadable")
        val snap = when (val s = SafeStore.readPrefSnapshot(context, SafeStore.FILE)) {
            is SafeStore.ReadResult.Present -> s.value
            else -> return refused("store")
        }
        val countRaw = snap.string(EventLog.KEY_FIX_COUNT)
        if (countRaw == SafeStore.ReadResult.Unreadable) return refused("fix count")
        // r57-A (D4): unreadable REQUIRED evidence refuses the migration outright — nothing is
        // adopted, cached or committed, and the originals are left byte-for-byte untouched.
        val historyRaw = snap.string(EventLog.KEY)
        if (historyRaw == SafeStore.ReadResult.Unreadable) return refused("history")
        val legacyRaw = snap.string(KEY_LEGACY_COUNT)
        val creditedIds = snap.string(KEY_CREDIT_IDS)
        // The pre-v2 history is the only copy of previous passes: adopt it verbatim rather than
        // starting empty (an empty ring reads as "no passes ever ran").
        var historyKnown = true
        val history = when (historyRaw) {
            is SafeStore.ReadResult.Present -> {
                val decoded = RingLog.decode(historyRaw.value)
                if (decoded.isEmpty() && historyRaw.value.isNotEmpty()) {
                    // Separators/garbage without one decodable entry: incomplete, NOT empty.
                    historyKnown = false
                    emptyList()
                } else decoded
            }
            // Readable-absent: a store that never had a ring starts with a known-empty one.
            SafeStore.ReadResult.Absent -> emptyList()
            else -> run {
                historyKnown = false
                emptyList()
            }
        }
        val lastRunRead = snap.long(EventLog.KEY_LAST)
        if (lastRunRead is SafeStore.ReadResult.Malformed || lastRunRead == SafeStore.ReadResult.Unreadable) {
            return refused("last run")
        }
        val lastRun = (lastRunRead as? SafeStore.ReadResult.Present)?.value ?: 0L
        // r57-A (D3): the singular credit id IS finalized-credit evidence — a replay of that id
        // must be a duplicate, and the id raises the floor so it cannot be handed out again.
        // r58-A (E5): credit evidence that cannot be read REFUSES the adoption — it used to be
        // laundered into dedupKnown=0 and the same id was re-allocated and re-credited.
        val finLegacy = LinkedHashSet<Long>()
        val creditIdRead = snap.long(EventLog.KEY_CREDIT_ID)
        if (creditIdRead is SafeStore.ReadResult.Malformed ||
            creditIdRead == SafeStore.ReadResult.Unreadable
        ) {
            return refused("credit id")
        }
        val creditId = (creditIdRead as? SafeStore.ReadResult.Present)?.value?.takeIf { it > 0L } ?: 0L
        if (creditId > 0L) finLegacy.add(creditId)
        when (creditedIds) {
            is SafeStore.ReadResult.Present -> {
                for (part in creditedIds.value.split(',')) {
                    val trimmed = part.trim()
                    if (trimmed.isEmpty()) continue
                    val id = trimmed.toLongOrNull()
                    if (id == null || id <= 0L) return refused("credit id list")
                    finLegacy.add(id)
                }
            }
            // r58-A (E5): an unreadable credit-id list refuses the adoption instead of failing
            // dedup open through a later break/history write.
            is SafeStore.ReadResult.Malformed -> return refused("credit id list")
            SafeStore.ReadResult.Unreadable -> return refused("credit id list")
            SafeStore.ReadResult.Absent -> Unit
        }
        // r59-A (F4): the completion id is finalized membership — known BEFORE any reservation
        // is derived, so an overlapping legacy START+DONE can neither stay reserved nor be
        // credited a second time by a replay.
        val doneIdRead = snap.long(KEY_DONE_ID)
        if (doneIdRead is SafeStore.ReadResult.Malformed || doneIdRead == SafeStore.ReadResult.Unreadable) {
            return refused("completion record")
        }
        val doneId = (doneIdRead as? SafeStore.ReadResult.Present)?.value?.takeIf { it > 0L }
        if (doneId != null) finLegacy.add(doneId)
        // r58-A (E5): identity evidence (START marker, acknowledgement watermark) that is
        // PRESENT but unreadable refuses the adoption — defaulting it to zero reopened
        // retired ids. Absent keys stay legal (an older shape of the store).
        val startIdRead = snap.long(KEY_START_ID)
        // r60-A (G6): read the member ONCE and trust its TYPE. Unreadable is unresolved
        // evidence — it refuses the adoption; there is NO second contains() probe whose own
        // failure would launder the fault into "no such key" and re-issue the identity.
        if (startIdRead == SafeStore.ReadResult.Unreadable) {
            return refused("start marker")
        }
        val notedRead = snap.long(KEY_INTERRUPT_NOTED)
        if (notedRead is SafeStore.ReadResult.Malformed || notedRead == SafeStore.ReadResult.Unreadable) {
            return refused("acknowledgement")
        }
        val interruptNoted = (notedRead as? SafeStore.ReadResult.Present)?.value?.takeIf { it > 0L } ?: 0L
        // r57-A (D3): reservations, ordering floors, acknowledgements, credit and delivery
        // evidence are imported and validated — with a valid representation for the legacy ids.
        val startMsRead = snap.long(KEY_START_MS)
        // r59-A (F4): the stamp is TYPED, not defaulted — an unreadable stamp refuses the
        // adoption instead of silently becoming "time unknown"; a READABLE zero keeps the
        // historical unknown-stamp presentation.
        val startMs: Long = when (startMsRead) {
            is SafeStore.ReadResult.Present -> startMsRead.value
            SafeStore.ReadResult.Absent -> 0L
            SafeStore.ReadResult.Unreadable -> return refused("start stamp")
            is SafeStore.ReadResult.Malformed -> return refused("start stamp")
        }
        var startMalformed = false
        var importedPending: StartMarker? = null
        when (val startId = startIdRead) {
            is SafeStore.ReadResult.Present ->
                if (startId.value > 0L) importedPending = StartMarker(startId.value, startMs)
                else startMalformed = true
            is SafeStore.ReadResult.Malformed -> startMalformed = true
            else -> Unit                     // absent or (refused-earlier) unreadable
        }
        // Ordering seed: adopt the legacy boot/seq mirrors when readable and sane; a corrupt
        // or missing seed is rebuilt from the ordering floor (see [allocate]).
        // r60-A (G6): each member is read ONCE into a typed result. An UNREADABLE member
        // refuses the adoption (it used to default to 0 and hand out 1000001). A readable but
        // out-of-range seed is NORMALIZED to "no usable seed" before any commit — the ordering
        // floor below still fences every imported id — instead of being committed as-is by an
        // auxiliary writer and only then failing the strict cold decode.
        val bootRead = snap.long(KEY_BOOT)
        val seqRead = snap.long(KEY_SEQ)
        if (bootRead !is SafeStore.ReadResult.Present && bootRead !is SafeStore.ReadResult.Absent) {
            return refused("boot")
        }
        if (seqRead !is SafeStore.ReadResult.Present && seqRead !is SafeStore.ReadResult.Absent) {
            return refused("sequence")
        }
        val bootValue = (bootRead as? SafeStore.ReadResult.Present)?.value ?: 0L
        val seqValue = (seqRead as? SafeStore.ReadResult.Present)?.value ?: 0L
        // r61-A (H3): a readable boot inside the checked range keeps its ordering floor even
        // when the sequence member is out of range; an invalid sequence becomes 0, not a
        // reason to discard the boot floor and re-issue ids from zero.
        val bootUsable = bootValue > 0L && bootValue <= MAX_BOOT
        val seqUsable = seqValue in 0L until BOOT_SPAN
        val legacyBoot = if (bootUsable) bootValue else 0L
        val legacySeq = if (bootUsable && seqUsable) seqValue else 0L
        // Delivery watermarks: posted / alert-intent / delivery triple, validated as a WHOLE
        // group (E5): any member that is present-but-unreadable refuses the adoption instead
        // of defaulting to zero (which re-dispatched alerts and reused ids).
        fun watermark(key: String): Long? =
            when (val r = snap.long(key)) {
                is SafeStore.ReadResult.Present -> r.value.takeIf { it >= 0L }
                is SafeStore.ReadResult.Malformed -> null
                SafeStore.ReadResult.Unreadable -> null
                SafeStore.ReadResult.Absent -> 0L
            }
        val alertState = watermark(KEY_ALERT_STATE_ID) ?: return refused("alert watermark")
        val alertPosted = watermark(KEY_ALERT_POSTED_ID) ?: return refused("posted watermark")
        val deliveryId = watermark(KEY_DELIVERY_ID) ?: return refused("delivery watermark")
        // Historical attempts were written as Int by older builds — read the type tolerantly.
        val deliveryAttempts: Int = readLegacyInt(snap, KEY_DELIVERY_ATTEMPTS)
            ?: return refused("delivery attempts")
        val deliveryState = when (val ds = snap.string(KEY_DELIVERY_STATE)) {
            is SafeStore.ReadResult.Present -> when {
                ds.value.isEmpty() -> DeliveryState.NONE
                else -> runCatching { DeliveryState.valueOf(ds.value) }
                    .getOrNull() ?: return refused("delivery state")
            }
            SafeStore.ReadResult.Unreadable -> return refused("delivery state")
            is SafeStore.ReadResult.Malformed -> return refused("delivery state")
            SafeStore.ReadResult.Absent -> DeliveryState.NONE
        }
        val count = when (countRaw) {
            is SafeStore.ReadResult.Present ->
                countRaw.value.toIntOrNull()?.takeIf { it >= 0 }?.let { Count.Value(it) }
                    ?: Count.Malformed(countRaw.value)
            SafeStore.ReadResult.Absent -> Count.Absent
            else -> Count.Unknown
        }
        val explicitLegacy = when (legacyRaw) {
            // r60-A (G6): the provenance counter is read ONCE. Unreadable stays UNKNOWN and
            // refuses the adoption (it used to become "unknown" yet still be committed over).
            // A readable NEGATIVE/garbled total is not a count: it becomes EXPLICITLY UNKNOWN
            // provenance (never a committed -1) while the readable live total still survives.
            is SafeStore.ReadResult.Present -> legacyRaw.value.toIntOrNull()?.takeIf { it >= 0 }
            SafeStore.ReadResult.Absent -> null
            else -> return refused("legacy count")
        }
        val countKnown = (count as? Count.Value)?.n
        val priorEvidence = count != Count.Absent || legacyRaw is SafeStore.ReadResult.Present ||
            finLegacy.isNotEmpty() || creditId > 0L || lastRun > 0L ||
            // r57-A (D3): a recorded completion — credited or not — is prior evidence: the
            // store must not pass for a fresh install and render "0 fixes" over a real pass.
            (doneId != null && doneId > 0L)
        // Fresh store: provenance is zero (runtime-proven), NOT "unknown"/legacy. Evidence that
        // exists but cannot be interpreted stays unknown and blocks any reset. RM7: a genuinely
        // fresh store starts from a known LIVE zero — atomically with the adopting commit — so
        // the dashboard never renders "unavailable (record incomplete)" for a store it knows
        // is fresh.
        var liveCount = count
        val freshStore = !priorEvidence
        if (freshStore) liveCount = Count.Value(0)
        val legacy = when {
            explicitLegacy != null -> explicitLegacy
            // r60-A (G6): a provenance counter that is PRESENT but not a non-negative count is
            // explicitly UNKNOWN — the readable live total is never borrowed as provenance.
            legacyRaw is SafeStore.ReadResult.Present -> null
            countKnown != null -> countKnown
            priorEvidence -> null
            else -> 0
        }
        val legacyKnown = legacy != null && count != Count.Unknown
        // r57-A (D3): the ordering floor folds EVERY imported id evidence — a legacy completion
        // whose record itself cannot be decoded still proves its id was handed out, and the
        // posted/alert/delivery watermarks must not be handed out again as a new pass id.
        val importedFloor = maxOf(
            importedPending?.id ?: 0L,
            doneId?.takeIf { it > 0L } ?: 0L,
            finLegacy.maxOrNull() ?: 0L,
            alertState, alertPosted, deliveryId, interruptNoted,
            if (legacyBoot > 0L) legacyBoot * BOOT_SPAN + legacySeq else 0L
        )
        // r59-A (F4): FINALIZED membership first, then retirement, then the residual
        // reservation — an id that already has a completion (or legacy credit) is never
        // re-reserved, and an overlapping marker stops being an active reservation instead of
        // contradicting the finalized evidence.
        val pendingFinalized = importedPending != null && importedPending.id in finLegacy
        val pendingRetired = importedPending != null && !pendingFinalized &&
            importedPending.id <= interruptNoted
        val activePending = importedPending?.takeIf { !pendingFinalized && !pendingRetired }
        val importedRetired: Set<Long> = if (pendingRetired) setOf(importedPending!!.id) else emptySet()
        var state = Snap(
            boot = legacyBoot,
            seq = legacySeq,
            lastId = importedFloor,
            count = liveCount,
            countEver = priorEvidence,
            legacy = legacy,
            legacyKnown = legacyKnown,
            schema = 1,
            // E2/F4: an ACKNOWLEDGED marker is retired historical evidence and a FINALIZED
            // id is finalized evidence — neither survives into the ACTIVE pending slot.
            pending = activePending,
            reserved = activePending?.let { setOf(it.id) } ?: emptySet(),
            retired = importedRetired,
            startMalformed = startMalformed,
            finLegacy = finLegacy,
            dedupKnown = true,                 // E5: unreadable evidence refused above, never degraded
            history = history,
            historyKnown = historyKnown,
            interruptNoted = interruptNoted,
            lastRunMs = lastRun,
            creditId = creditId,
            alertState = alertState,
            alertPosted = alertPosted,
            delivery = Delivery(deliveryId, deliveryState, deliveryAttempts)
        )
        if (doneId != null) {
            // r59-A (F4): the completion group is read as TYPED evidence. A transient storage
            // fault (Unreadable) REFUSES the adoption — nothing is written, the fault is
            // retried — instead of committing `doneMalformed` and losing the evidence for
            // good. Absent or contradictory (Malformed) evidence keeps the historical
            // `doneMalformed` presentation; a readable zero stamp does too.
            when (val msRead = snap.long(KEY_DONE_MS)) {
                is SafeStore.ReadResult.Present -> {
                    if (msRead.value <= 0L) {
                        state = state.copy(doneMalformed = true)
                    } else {
                        // r57-A (D3): a recorded completion IS a run — the stamp proves it.
                        state = state.copy(lastRunMs = maxOf(state.lastRunMs, msRead.value))
                        when (val group = readLegacyCompletion(snap)) {
                            is LegacyGroupRead.Present -> state = state.copy(
                                completed = Completion(
                                    id = doneId, completedMs = msRead.value,
                                    source = group.group.source, kind = group.group.kind,
                                    action = group.group.action, title = group.group.title,
                                    body = group.group.body, line = group.group.line,
                                    healthClass = group.group.healthClass,
                                    credited = group.group.credited
                                )
                            )
                            is LegacyGroupRead.Unreadable -> return Load.Unreadable
                            LegacyGroupRead.Absent, LegacyGroupRead.Malformed ->
                                state = state.copy(doneMalformed = true)
                        }
                    }
                }
                SafeStore.ReadResult.Absent -> state = state.copy(doneMalformed = true)
                is SafeStore.ReadResult.Malformed -> return refused("completion stamp")
                SafeStore.ReadResult.Unreadable -> return refused("completion stamp")
            }
        }
        // r59-A (F5): the migrated candidate obeys the SAME validator as every other state.
        val normalised = normaliseMigrated(state)
        return if (validateCandidate(normalised, normalised.fin) == null) {
            Load.Ok(normalised, migratedFromBlob = true)
        } else Load.Invalid("legacy evidence contradictory")
    }

    /** r59-A (F4): explicit provenance for a historical completion that recorded none. */
    internal const val SOURCE_UNKNOWN = "unknown"

    /** r59-A (F4): typed outcome of reading one historical completion group. */
    private class LegacyGroup(
        val source: String,
        val kind: String,
        val action: String,
        val title: String,
        val body: String,
        val line: String,
        val healthClass: HealthClass,
        val credited: Boolean
    )

    private sealed class LegacyGroupRead {
        class Present(val group: LegacyGroup) : LegacyGroupRead()
        object Absent : LegacyGroupRead()
        object Malformed : LegacyGroupRead()
        object Unreadable : LegacyGroupRead()
    }

    /**
     * r58-B (E8) / r59-A (F4): one legacy completion group, read into TYPED evidence.
     *
     * Every member is read before any judgement, so a transient storage fault on ANY member is
     * [LegacyGroupRead.Unreadable] (the adoption is refused, not written) and never laundered
     * into a default: the old reader substituted "" for a missing key and asked
     * [SafeStore.getBoolean] for the credit flag, which answers false for absent, malformed
     * AND unreadable alike. Missing text keys are ABSENT (historical); a missing provenance key
     * is the explicit "unknown", never "".
     */
    private fun readLegacyCompletion(snap: SafeStore.PrefSnapshot): LegacyGroupRead {
        fun text(key: String): SafeStore.ReadResult<String> = snap.string(key)
        val source = text(KEY_DONE_SOURCE)
        val kind = text(KEY_DONE_KIND)
        val action = text(KEY_DONE_ACTION)
        val title = text(KEY_DONE_TITLE)
        val body = text(KEY_DONE_BODY)
        val line = text(KEY_DONE_LINE)
        val cls = text(KEY_DONE_CLASS)
        val credit = snap.boolean(KEY_DONE_CREDIT)
        val members = listOf(source, kind, action, title, body, line, cls, credit)
        if (members.any { it == SafeStore.ReadResult.Unreadable }) return LegacyGroupRead.Unreadable
        if (members.any { it == SafeStore.ReadResult.Absent }) {
            // The provenance key may legitimately predate the field: unknown, explicitly.
            val onlySourceMissing = source == SafeStore.ReadResult.Absent &&
                listOf(kind, action, title, body, line, cls, credit)
                    .none { it == SafeStore.ReadResult.Absent }
            if (!onlySourceMissing) {
                // credit is optional in the oldest shape: absent = not credited
                val optionalCredit = credit == SafeStore.ReadResult.Absent && listOf(
                    kind, action, title, body, line, cls
                ).none { it == SafeStore.ReadResult.Absent }
                if (!optionalCredit) return LegacyGroupRead.Malformed
            }
        }
        fun present(r: SafeStore.ReadResult<String>): String? =
            (r as? SafeStore.ReadResult.Present)?.value
        val k = runCatching { Reporter.Kind.valueOf(present(kind) ?: return LegacyGroupRead.Malformed) }
            .getOrNull() ?: return LegacyGroupRead.Malformed
        val a = runCatching { Reporter.Action.valueOf(present(action) ?: return LegacyGroupRead.Malformed) }
            .getOrNull() ?: return LegacyGroupRead.Malformed
        val h = runCatching { HealthClass.valueOf(present(cls) ?: return LegacyGroupRead.Malformed) }
            .getOrNull() ?: return LegacyGroupRead.Malformed
        val t = present(title) ?: return LegacyGroupRead.Malformed
        val b = present(body) ?: return LegacyGroupRead.Malformed
        val src = present(source) ?: SOURCE_UNKNOWN
        val l = present(line) ?: return LegacyGroupRead.Malformed
        // r57-A (D5) rule, applied at adoption: an announcing action with blank text is an
        // empty alert; only the quiet cancellation may be textless.
        if (a != Reporter.Action.CANCEL_AND_QUIET && (t.isBlank() || b.isBlank())) {
            return LegacyGroupRead.Malformed
        }
        // r59-A (F4): a malformed credit flag is not silently "not credited" — it makes the
        // group malformed; only a present boolean or an absent optional key is usable.
        if (credit is SafeStore.ReadResult.Malformed) return LegacyGroupRead.Malformed
        val credited = (credit as? SafeStore.ReadResult.Present)?.value ?: false
        return LegacyGroupRead.Present(
            LegacyGroup(src, k.name, a.name, t, b, l, h, credited)
        )
    }

    /* ------------------------------------------------------------------ codec */
    /**
     * Encode the strict v3 record. Every REQUIRED group line is ALWAYS present (possibly
     * empty), so a deleted line is detectable by absence (E6 presence semantics); optional
     * flag lines stay absent when false. The fin evidence itself lives in the page FILES —
     * the image carries its integrity manifest ([finPagesManifest]).
     */
    private fun encode(s: Snap, finPagesManifest: String = ""): String = buildString {
        append(MAGIC_V3).append('\n')
        append("boot=").append(s.boot).append('\n')
        append("seq=").append(s.seq).append('\n')
        append("last=").append(s.lastId).append('\n')
        append("schema=").append(s.schema).append('\n')
        append("legacy=").append(s.legacy?.toString() ?: "").append('\n')
        append("legacyKnown=").append(if (s.legacyKnown) 1 else 0).append('\n')
        append("count=").append(
            when (val c = s.count) {
                is Count.Value -> c.n.toString()
                is Count.Malformed -> "!" + esc(c.raw)
                Count.Absent -> ""
                Count.Unknown -> "?"
            }
        ).append('\n')
        append("countEver=").append(if (s.countEver) 1 else 0).append('\n')
        append("dedup=").append(if (s.dedupKnown) 1 else 0).append('\n')
        append("finPages=").append(finPagesManifest).append('\n')
        // RM6: adopted legacy credit ids stay listed alongside digested ones (round-trips).
        if (s.finLegacy.isNotEmpty()) {
            append("finL=").append(s.finLegacy.sorted().joinToString(",")).append('\n')
        }
        append("res=").append(s.reserved.sorted().joinToString(",")).append('\n')
        // E2: historical interruption evidence, active-never-again — kept SEPARATE from res.
        append("retired=").append(s.retired.sorted().joinToString(",")).append('\n')
        if (s.ownership.isNotEmpty()) {
            append("owners=").append(s.ownership.entries.sortedBy { it.key }.joinToString(",") {
                "${it.key}:${it.value.token}:${it.value.leaseUntilMs}"
            }).append('\n')
        }
        append("pending=").append(s.pending?.let { "${it.id}:${it.startedMs}" } ?: "").append('\n')
        if (s.startMalformed) append("startMalformed=1\n")
        s.completed?.let {
            append("doneId=").append(it.id).append('\n')
            append("doneMs=").append(it.completedMs).append('\n')
            append("doneSource=").append(esc(it.source)).append('\n')
            append("doneKind=").append(esc(it.kind)).append('\n')
            append("doneAction=").append(esc(it.action)).append('\n')
            append("doneTitle=").append(esc(it.title)).append('\n')
            append("doneBody=").append(esc(it.body)).append('\n')
            append("doneLine=").append(esc(it.line)).append('\n')
            append("doneClass=").append(it.healthClass.name).append('\n')
            append("doneCredit=").append(if (it.credited) 1 else 0).append('\n')
        }
        if (s.doneMalformed) append("doneMalformed=1\n")
        append("history=").append(s.history.joinToString("\u0003") { esc(it) }).append('\n')
        if (!s.historyKnown) append("historyKnown=0\n")
        append("noted=").append(s.interruptNoted).append('\n')
        // r59-A (F6): the alert-state watermark is ALWAYS recorded — beginDelivery advances it
        // for a pass that has no completion yet, and the delivery relation is checked on load.
        append("alertState=").append(s.alertState).append('\n')
        append("alertPosted=").append(s.alertPosted).append('\n')
        append("delivery=").append(s.delivery.id).append(':')
            .append(s.delivery.state.name).append(':').append(s.delivery.attempts).append('\n')
        if (s.delivery.unsaved) append("deliveryUnsaved=1\n")
        if (s.delivery.durabilityUnconfirmed) append("deliveryUnconfirmed=1\n")
        s.deliveryDiagnostic?.let {
            append("deliveryDiag=").append(it.id).append(':')
                .append(it.state.name).append(':').append(it.attempts).append('\n')
        }
        append("health=").append(s.lastHealth?.name ?: "").append('\n')
        append("lastRunMs=").append(s.lastRunMs).append('\n')
        append("creditId=").append(s.creditId).append('\n')
        append("logMono=").append(s.lastLogMono).append('\n')
        if (s.streakBreak) append("streakBreak=1\n")
    }

    private sealed class Parsed {
        class Ok(val result: Decoded) : Parsed()
        data class Bad(val reason: String) : Parsed()
    }

    /** A decoded record BEFORE the fin evidence is folded in from its pages. */
    private class Decoded(val state: Snap, val finPages: List<String>)

    private val ESCAPES = listOf("%25", "%0A", "%0D", "%01", "%03", "%3D")

    private fun validEscape(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            if (s[i] == '%') {
                if (i + 2 >= s.length || s.substring(i, i + 3) !in ESCAPES) return false
                i += 3
            } else i++
        }
        return true
    }

    /**
     * r57-A (D5) / r58-A (E6): STRICT decode of the versioned record, in two generations.
     *
     * strict = false (GEN 2): the PINNED PREDECESSOR's rules, byte-for-byte — this is what
     * makes E4's migration faithful to records the predecessor actually wrote (inline `fin=`,
     * degraded dedup flags, optional lines).
     *
     * strict = true (GEN 3, the live grammar): explicit REQUIRED groups with presence, exact
     * ranges, enum validation, escape validation on every escaped field, the START /
     * reservation / retirement relationships, delivery-tuple consistency, action-specific
     * alert text, and a rejection of unknown keys. Any violation is a refusal — the caller
     * rejects without rewriting or crediting, so a deleted or malformed field can never
     * re-credit a pass (missing fin), reset the total (missing count), resurrect credit from
     * separator-only history, re-dispatch an alert (missing alertPosted/delivery), or dispatch
     * an empty alert (a completion record without its title/body).
     */
    private fun decode(raw: String, strict: Boolean): Parsed {
        fun bad(reason: String): Parsed = Parsed.Bad(reason)
        val lines = raw.split('\n')
        if (lines.firstOrNull() != (if (strict) MAGIC_V3 else MAGIC_V2)) return bad("schema")
        val f = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val i = line.indexOf('=')
            if (i <= 0) return bad("line")
            val key = line.substring(0, i)
            if (f.containsKey(key)) return bad("duplicate key $key")
            f[key] = line.substring(i + 1)
        }
        if (strict) {
            val required = listOf(
                "boot", "seq", "last", "schema", "legacy", "legacyKnown", "count", "countEver",
                "dedup", "finPages", "res", "retired", "pending", "history", "noted",
                "alertState", "alertPosted", "delivery", "health", "lastRunMs", "creditId",
                "logMono"
            )
            required.firstOrNull { !f.containsKey(it) }?.let { return bad("missing required $it") }
            f.keys.firstOrNull { it !in required && it !in OPTIONAL_KEYS }?.let {
                return bad("unknown key $it")
            }
        }
        // ---- ordering + provenance (all mandatory in a real encoded record)
        val boot = canonicalNumber(f["boot"], strict) ?: return bad("boot")
        val seq = canonicalNumber(f["seq"], strict) ?: return bad("seq")
        val last = canonicalNumber(f["last"], strict) ?: return bad("ordering")
        val schema = canonicalNumber(f["schema"], strict)
            ?.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt()
            ?: return bad("schema")
        if (strict) {
            if (boot < 0L || boot > MAX_BOOT) return bad("boot range")
            if (seq < 0L || seq >= BOOT_SPAN) return bad("seq range")
            if (last < 0L) return bad("ordering range")
            if (schema != 1) return bad("schema version")
        }
        val legacy = when (val v = f["legacy"]) {
            null -> return bad("legacy")
            "" -> null
            else -> canonicalNumber(v, strict)?.takeIf { it >= 0 && it <= Int.MAX_VALUE }?.toInt()
                ?: return bad("legacy")
        }
        val legacyKnown = when (f["legacyKnown"]) {
            "1" -> true
            "0" -> false
            else -> return bad("legacyKnown")
        }
        val dedupFlag = when (f["dedup"]) {
            "1" -> true
            "0" -> false
            else -> return bad("dedup")
        }

        // ---- credit
        var dedupKnown = dedupFlag
        val count = when (val c = f["count"] ?: return bad("count")) {
            "" -> Count.Absent
            "?" -> Count.Unknown
            else -> when {
                c.startsWith("!") -> {
                    if (!canonicalEscaped(c.substring(1))) return bad("count escaping")
                    Count.Malformed(unesc(c.substring(1)))
                }
                else -> canonicalNumber(c, strict)
                    ?.takeIf { it >= 0 && it <= Int.MAX_VALUE }?.toInt()
                    ?.let { Count.Value(it) } ?: return bad("count")
            }
        }
        val countEver = when (f["countEver"]) {
            "1" -> true
            "0" -> false
            else -> return bad("countEver")
        }

        // ---- finalized identity
        // GEN 2: an inline `fin=` line carried the evidence (pre-shard record); its entries
        // are honored and migrated into pages by the next committed transaction (E4).
        val fin = LinkedHashMap<Long, String>()
        val finLegacy = LinkedHashSet<Long>()
        var blobCarriedFin = false
        if (!strict) {
            blobCarriedFin = f.containsKey("fin")
            if (blobCarriedFin) {
                for (part in f["fin"]!!.split(',')) {
                    if (part.isEmpty()) continue
                    val i = part.indexOf(':')
                    val id = if (i > 0) canonicalNumber(part.substring(0, i), strict) else null
                    val digest = if (i > 0) part.substring(i + 1) else null
                    when {
                        id == null || id <= 0L || digest == null -> dedupKnown = false
                        id > MAX_FIN_ID -> return bad("fin identity range")
                        // r57-A (D6): a legacy EMPTY digest is known-finalized evidence with an
                        // unknowable payload — it never blocks allocation and never conflicts.
                        digest.isEmpty() -> finLegacy.add(id)
                        else -> {
                            val previous = fin.put(id, digest)
                            if (previous != null && previous != digest) {
                                return bad("contradictory duplicate fin entry")
                            }
                        }
                    }
                }
                // A predecessor whose finalized set is already unreadable (dedupKnown=false)
                // keeps loading as explicit unreadable evidence; an unparseable digest in that
                // untrusted set is dropped rather than making every reader fail. A readable set
                // with an invalid digest stays as-is for the strict validator to refuse.
                if (!dedupKnown) {
                    fin.entries.removeAll { !digestValid(it.value) }
                }
            }
        }
        for (part in (f["finL"] ?: "").split(',')) {
            if (part.isEmpty()) continue
            val id = canonicalNumber(part, strict)
            if (id == null || id <= 0L) {
                if (strict) return bad("finL entry") else dedupKnown = false
            } else if (id > MAX_FIN_ID) {
                return bad("finL identity range")
            } else if (strict && !finLegacy.add(id)) {
                return bad("duplicate finL entry")       // r60-B (G8): no collapsed duplicates
            } else finLegacy.add(id)
        }
        // Outstanding reservations (RC3) and (E2) retired interruption evidence — two sets,
        // disjoint by grammar.
        val reserved = LinkedHashSet<Long>()
        for (part in (f["res"] ?: "").split(',')) {
            if (part.isEmpty()) continue
            val id = canonicalNumber(part, strict)
            if (id == null || id <= 0L) {
                if (strict) return bad("res entry") else dedupKnown = false
            } else if (id > MAX_FIN_ID) {
                return bad("res identity range")
            } else if (strict && !reserved.add(id)) {
                return bad("duplicate res entry")        // r60-B (G8)
            } else reserved.add(id)
        }
        val retired = LinkedHashSet<Long>()
        for (part in (f["retired"] ?: "").split(',')) {
            if (part.isEmpty()) continue
            val id = canonicalNumber(part, strict)
            if (id == null || id <= 0L) {
                if (strict) return bad("retired entry") else dedupKnown = false
            } else if (id > MAX_FIN_ID) {
                return bad("retired identity range")
            } else if (strict && !retired.add(id)) {
                return bad("duplicate retired entry")    // r60-B (G8)
            } else retired.add(id)
        }
        if (strict && reserved.intersect(retired).isNotEmpty()) {
            return bad("reservation is simultaneously retired")
        }
        val ownership = LinkedHashMap<Long, OwnerLease>()
        for (part in (f["owners"] ?: "").split(',')) {
            if (part.isEmpty()) continue
            val bits = part.split(':')
            if (bits.size != 3) return bad("owners entry")
            val oid = canonicalNumber(bits[0], strict)
            val until = canonicalNumber(bits[2], strict)
            if (oid == null || oid <= 0L || oid > MAX_FIN_ID ||
                !OWNER_TOKEN.matches(bits[1]) || until == null || until < 0L
            ) {
                return bad("owners entry")
            }
            // r60-B (G8): one owner record per id — a repeated id is not an update.
            if (ownership.put(oid, OwnerLease(bits[1], until)) != null) {
                return bad("duplicate owners entry")
            }
        }
        val interruptNoted = canonicalNumber(f["noted"], strict) ?: return bad("noted")
        if (strict && interruptNoted < 0L) return bad("noted range")
        val pending = when (val p = f["pending"]) {
            null, "" -> null
            else -> {
                val i = p.indexOf(':')
                val id = if (i > 0) canonicalNumber(p.substring(0, i), strict) else null
                // r59-A (F5): the stamp is NOT repaired — a missing/non-numeric stamp is
                // unreadable evidence, not "zero".
                val ms = if (i > 0) canonicalNumber(p.substring(i + 1), strict) else null
                if (strict) {
                    if (id == null || id <= 0L || id > MAX_FIN_ID) return bad("pending marker")
                    if (ms == null || ms < 0L) return bad("pending stamp")
                } else if (id != null && id > MAX_FIN_ID) {
                    return bad("pending marker")
                }
                id?.takeIf { it > 0L }?.let { StartMarker(it, ms ?: 0L) }
            }
        }
        if (strict) {
            // r59-A (F5): membership is CHECKED, not manufactured. The marker is itself
            // reservation evidence only in the predecessor generation, where it is folded in.
            if (pending != null && pending.id > interruptNoted && pending.id !in reserved) {
                return bad("pending marker unreserved")
            }
            if (pending != null && pending.id <= interruptNoted) return bad("pending marker already retired")
            if (retired.any { it > interruptNoted }) return bad("retired above the watermark")
            if (last < maxOf(
                    reserved.maxOrNull() ?: 0L, retired.maxOrNull() ?: 0L,
                    pending?.id ?: 0L, finLegacy.maxOrNull() ?: 0L, interruptNoted,
                    fin.maxOfOrNull { it.key } ?: 0L
                )
            ) return bad("ordering below the id evidence")
        } else {
            // GEN 2: the predecessor may carry the marker without the reservation list.
            pending?.takeIf { it.id > interruptNoted }?.let { reserved.add(it.id) }
        }
        val startMalformed = when (f["startMalformed"]) {
            null -> false
            "1" -> true
            "0" -> false
            else -> return bad("startMalformed")
        } || (!strict && f["pending"] != null && f["pending"]!!.isNotEmpty() && pending == null)
        if (strict && startMalformed && pending != null) return bad("startMalformed with pending")
        // r59-B (F13): page identity is the id BLOCK (0,1,2,...). Page size is checked
        // against the parsed entries in loadState and validateCandidate, not by a fixed
        // shard range.

        // ---- completion group (consistent: the record stands or falls as a whole)
        val doneId = f["doneId"]?.let { canonicalNumber(it, strict) }
        if (strict && f["doneId"] != null && (doneId == null || doneId <= 0L)) {
            return bad("done identity")
        }
        var doneMalformed = when (f["doneMalformed"]) {
            null -> false
            "1" -> true
            "0" -> false
            else -> return bad("doneMalformed")
        }
        if (doneId != null && doneId > MAX_FIN_ID) return bad("done identity range")
        val completed = if (doneId != null && doneId > 0L) {
            val ms = canonicalNumber(f["doneMs"], strict)
            if (ms == null || ms <= 0L) {
                if (strict) return bad("doneMs")
                doneMalformed = true
                null
            } else {
                // r57-A (D5): the alert text is part of the record — a completion whose
                // title/body fields were lost must not be dispatched as an empty alert.
                val doneGroupKeys = listOf("doneSource", "doneKind", "doneAction", "doneTitle",
                    "doneBody", "doneLine", "doneClass", "doneCredit", "alertState")
                if (doneGroupKeys.any { f[it] == null }) return bad("done group")
                val healthClass = runCatching { HealthClass.valueOf(f["doneClass"]!!) }
                    .getOrNull() ?: return bad("doneClass")
                val kind = runCatching { Reporter.Kind.valueOf(f["doneKind"]!!) }
                    .getOrNull() ?: return bad("doneKind")
                val action = runCatching { Reporter.Action.valueOf(f["doneAction"]!!) }
                    .getOrNull() ?: return bad("doneAction")
                val credited = when (f["doneCredit"]) {
                    "1" -> true
                    "0" -> false
                    else -> return bad("done group")
                }
                // r61-C (H10): every escaped field is decoded from its canonical escaped form —
                // an invalid percent-escape (or raw character the encoder escapes) is refused
                // for title/body/source/line on every action, quiet cancellation included.
                for (key in listOf("doneSource", "doneTitle", "doneBody", "doneLine")) {
                    if (!canonicalEscaped(f[key]!!)) return bad("$key escaping")
                }
                val title = unesc(f["doneTitle"]!!)
                val body = unesc(f["doneBody"]!!)
                if (strict && action != Reporter.Action.CANCEL_AND_QUIET) {
                    // r58-A (E6): action-specific alert text — a pass that announces anything
                    // carries non-empty title and body; the quiet cancellation dispatches
                    // nothing, so its text is unconstrained.
                    if (title.isBlank()) return bad("done title")
                    if (body.isBlank()) return bad("done body")
                }
                Completion(
                    id = doneId, completedMs = ms,
                    source = unesc(f["doneSource"]!!),
                    kind = kind.name,
                    action = action.name,
                    title = title,
                    body = body,
                    line = unesc(f["doneLine"]!!),
                    healthClass = healthClass,
                    credited = credited
                )
            }
        } else {
            if (listOf("doneMs", "doneSource", "doneKind", "doneAction", "doneTitle", "doneBody",
                    "doneLine", "doneClass", "doneCredit").any { f.containsKey(it) }) {
                return bad("done group")          // group members without a record
            }
            null
        }
        if (strict && completed != null && (completed.id in retired)) {
            return bad("completed id is retired")
        }
        if (strict && doneMalformed && completed != null) return bad("doneMalformed with completion")

        // ---- history (mandatory, validly encoded; known-broken never credits)
        val historyField = f["history"] ?: return bad("history")
        val historyKnown = when (f["historyKnown"]) {
            null, "1" -> true
            "0" -> false
            else -> return bad("historyKnown")
        }
        for (entry in historyField.split('\u0003')) {
            if (entry.isEmpty()) continue
            if (!canonicalEscaped(entry)) return bad("history encoding")
        }
        val history = historyField.split('\u0003').filter { it.isNotEmpty() }.map(::unesc)
        // Separator-only garbage decodes to nothing: the ring is INCOMPLETE, not empty.
        val historyIncomplete = historyKnown && history.isEmpty() && historyField.isNotEmpty()

        // ---- delivery group (mandatory; a lost watermark must not re-dispatch)
        val deliveryField = f["delivery"] ?: return bad("delivery")
        val di = deliveryField.indexOf(':')
        if (di <= 0) return bad("delivery")
        val deliveryId = canonicalNumber(deliveryField.substring(0, di), strict)
            ?: return bad("delivery")
        if (deliveryId < 0L || deliveryId > MAX_FIN_ID) return bad("delivery")
        val deliveryRest = deliveryField.substring(di + 1)
        val dj = deliveryRest.indexOf(':')
        if (dj < 0) return bad("delivery")
        val deliveryState = runCatching { DeliveryState.valueOf(deliveryRest.substring(0, dj)) }
            .getOrNull() ?: return bad("delivery state")
        val deliveryAttempts = canonicalNumber(deliveryRest.substring(dj + 1), strict)
            ?.takeIf { it >= 0 && it <= Int.MAX_VALUE }?.toInt()
            ?: return bad("delivery attempts")
        val deliveryUnsaved = when (f["deliveryUnsaved"]) {
            null, "0" -> false
            "1" -> true
            else -> return bad("deliveryUnsaved")
        }
        val deliveryUnconfirmed = when (f["deliveryUnconfirmed"]) {
            null, "0" -> false
            "1" -> true
            else -> return bad("deliveryUnconfirmed")
        }
        if (strict && deliveryUnconfirmed && !deliveryUnsaved) {
            return bad("delivery unconfirmed without uncertainty")
        }
        if (strict && deliveryState == DeliveryState.NONE) {
            // E6/F6: no attempt counter and no identity without a state.
            if (deliveryAttempts != 0) return bad("delivery tuple")
            if (deliveryId != 0L) return bad("delivery identity without a state")
            if (deliveryUnsaved) return bad("delivery tuple")
        }
        if (strict && deliveryState != DeliveryState.NONE && deliveryId <= 0L) {
            // r61-B (H5): identity-less historical diagnostics live in deliveryDiag, not here.
            return bad("delivery without identity")
        }
        if (strict && deliveryState != DeliveryState.NONE && deliveryAttempts < 1) {
            return bad("delivery tuple")
        }
        if (strict && deliveryUnconfirmed && deliveryState == DeliveryState.NONE) {
            return bad("delivery unconfirmed without state")
        }
        if (strict && deliveryState == DeliveryState.ACCEPTED && deliveryId <= 0L) {
            return bad("delivery accepted without identity")
        }
        if (strict && deliveryAttempts > MAX_DELIVERY_ATTEMPTS) return bad("delivery attempt cap")
        if (strict && deliveryId > last) return bad("delivery above the ordering floor")
        val deliveryDiagnostic = when (val dg = f["deliveryDiag"]) {
            null -> null
            else -> {
                val parts = dg.split(':')
                if (parts.size != 3) return bad("delivery diagnostic")
                val dgi = canonicalNumber(parts[0], strict)
                val dgs = runCatching { DeliveryState.valueOf(parts[1]) }.getOrNull()
                val dga = canonicalNumber(parts[2], strict)
                    ?.takeIf { it in 0..MAX_DELIVERY_ATTEMPTS.toLong() }?.toInt()
                if (dgi == null || dgi < 0L || dgi > MAX_FIN_ID) return bad("delivery diagnostic id")
                if (dgs == null || dgs == DeliveryState.NONE) return bad("delivery diagnostic state")
                if (dga == null) return bad("delivery diagnostic attempts")
                if (strict && dgi > last) return bad("delivery diagnostic above the ordering floor")
                DeliveryDiagnostic(dgi, dgs, dga)
            }
        }
        val alertPosted = canonicalNumber(f["alertPosted"], strict) ?: return bad("alertPosted")
        val alertState = when (val a = f["alertState"]) {
            null -> if (strict) return bad("alertState") else 0L
            else -> canonicalNumber(a, strict) ?: return bad("alertState")
        }
        if (alertPosted < 0L || alertPosted > MAX_FIN_ID || alertState < 0L || alertState > MAX_FIN_ID) {
            return bad("alert range")
        }
        // A non-positive journal stamp is a legal "no date" shape (rendered as record
        // incomplete), but it must still be in canonical signed decimal form.
        val lastRunMs = canonicalSignedLong(f["lastRunMs"]) ?: return bad("lastRunMs")
        val creditId = canonicalNumber(f["creditId"], strict) ?: return bad("creditId")
        val logMono = canonicalNumber(f["logMono"], strict) ?: return bad("logMono")
        // lastRunMs <= 0 is a LEGAL "no stamp" shape: the dashboard renders it as 'record
        // incomplete' (a per-field unknown), never as a whole-record refusal.
        if (strict && (creditId < 0L || logMono < 0L)) return bad("stamp range")
        val lastHealth = when (val h = f["health"]) {
            null -> if (strict) return bad("health") else null
            "" -> null
            else -> runCatching { HealthClass.valueOf(h) }.getOrNull() ?: return bad("health")
        }
        val streakBreak = when (f["streakBreak"]) {
            null -> false
            "1" -> true
            "0" -> false
            else -> return bad("streakBreak")
        }
        val rawFinPages = f["finPages"] ?: ""
        if (strict && rawFinPages.isNotEmpty() && rawFinPages.split(';').any { it.isEmpty() }) {
            return bad("finPages empty entry")
        }
        val state = Snap(
            boot = boot,
            seq = seq,
            lastId = last,
            schema = schema,
            legacy = legacy,
            legacyKnown = legacyKnown,
            count = count,
            countEver = countEver,
            pending = pending,
            ownership = ownership,
            startMalformed = startMalformed,
            completed = completed,
            doneMalformed = doneMalformed,
            fin = FinIndex.of(fin.map { e -> e.key to e.value }),
            finLegacy = finLegacy,
            dedupKnown = dedupKnown,
            reserved = reserved,
            retired = retired,
            history = history,
            historyKnown = historyKnown && !historyIncomplete,
            interruptNoted = interruptNoted,
            alertState = alertState,
            alertPosted = alertPosted,
            delivery = Delivery(deliveryId, deliveryState, deliveryAttempts, deliveryUnsaved,
                deliveryUnconfirmed),
            deliveryDiagnostic = deliveryDiagnostic,
            lastHealth = lastHealth,
            lastLogMono = logMono,
            streakBreak = streakBreak,
            lastRunMs = if (lastRunMs > 0L) lastRunMs else completed?.completedMs ?: 0L,
            creditId = creditId
        )
        // Relation validation runs in validateCandidate once the fin pages are folded in;
        // the strict decode itself enforces the record grammar and tuple/syntax invariants.
        return Parsed.Ok(
            Decoded(
                state,
                // strict: the manifest is parsed by the CALLER against the page files;
                // compat: no manifest exists (the fin evidence rode the blob / shard keys).
                finPages = if (strict) (f["finPages"] ?: "").split(';').filter { it.isNotEmpty() }
                else emptyList()
            )
        )
    }

    private val OPTIONAL_KEYS = listOf(
        "finL", "startMalformed", "doneMalformed", "historyKnown", "streakBreak", "owners",
        "deliveryUnsaved", "deliveryUnconfirmed", "deliveryDiag",
        // the completion group (present only when a record exists — group-checked above)
        "doneId", "doneMs", "doneSource", "doneKind", "doneAction", "doneTitle", "doneBody",
        "doneLine", "doneClass", "doneCredit"
    )

    private fun esc(s: String): String = buildString(s.length) {
        for (ch in s) when (ch) {
            '%' -> append("%25")
            '\n' -> append("%0A")
            '\r' -> append("%0D")
            '\u0001' -> append("%01")
            '\u0003' -> append("%03")
            '=' -> append("%3D")
            else -> append(ch)
        }
    }

    private fun unesc(s: String): String {
        if ('%' !in s) return s
        val out = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '%' && i + 2 < s.length) {
                when (s.substring(i, i + 3)) {
                    "%25" -> { out.append('%'); i += 3; continue }
                    "%0A" -> { out.append('\n'); i += 3; continue }
                    "%0D" -> { out.append('\r'); i += 3; continue }
                    "%01" -> { out.append('\u0001'); i += 3; continue }
                    "%03" -> { out.append('\u0003'); i += 3; continue }
                    "%3D" -> { out.append('='); i += 3; continue }
                }
            }
            out.append(ch)
            i++
        }
        return out.toString()
    }

    private fun nowMs(): Long = System.currentTimeMillis()
}

/**
 * r58-B (E12): the finalized-evidence index.
 *
 * The evidence used to be a flat `Map<Long, String>` that EVERY commit copied (in `finish`),
 * re-grouped and re-sorted into shards (`finByPage`), and re-hashed in full for the manifest —
 * O(all evidence) work per pass, growing without bound as the record filled up. [FinIndex]
 * materializes each page ONCE (its sorted entries, its payload text and its sha256): adding a
 * completion copies ONE page's list, re-hashes ONE page, and the manifest is a 32-element
 * concatenation of cached shas. Pages are never re-sorted on the hot path.
 */
/** r60-B (G13): a lazily materialized fin page failed its verification — fail closed. */
internal class FinPageCorrupt(reason: String) : IllegalStateException(reason)

internal class FinIndex private constructor(
    private val pages: Map<Int, Page>,
    initialSize: Int,
    private val tree: FinTree? = null,
    private val treeLoader: ((Int, Int, String) -> Pair<List<Pair<Long, String>>, String>)? = null,
    private val trust: PageTrust? = null,
    private val dirty: Set<Int> = emptySet(),
    private val inheritedSource: FinIndex? = null
) {
    private var cachedSize: Int = initialSize
    private var sizeResolved: Boolean = initialSize >= 0
    val size: Int get() {
        if (!sizeResolved) {
            cachedSize = tree?.allDescriptors()?.sumOf { it.second } ?: 0
            sizeResolved = true
        }
        return cachedSize
    }
    val isTree: Boolean get() = tree != null
    val pendingTreeBytes: ByteArray? get() = tree?.pendingBytes
    fun treeRootCount(): Pair<String, Int>? = tree?.let { it.root to it.count }
    fun treeBytesForCommit(): ByteArray? = tree?.bytesForCommit()
    fun dirtyPages(): Set<Int> = dirty
    fun pageCounts(): Map<Int, Int> {
        if (tree != null) {
            val out = HashMap<Int, Int>()
            for (d in tree.allDescriptors()) out[d.first] = d.second
            for ((page, p) in pages) out[page] = if (p.eager) p.entries.size else p.declaredCount
            return out
        }
        return pages.mapValues { it.value.declaredCount }
    }
    private val treePages = HashMap<Int, Page>()

    @Volatile
    private var verifiedOnce: Boolean = false

    private fun pageFor(shard: Int): Page? {
        pages[shard]?.let { return it }
        synchronized(treePages) {
            treePages[shard]?.let { return it }
        }
        val t = tree ?: return null
        val desc = t.descriptor(shard) ?: return null
        val loader = treeLoader ?: return null
        val page = Page(desc.first, desc.second, eager = false) {
            loader(shard, desc.first, desc.second)
        }
        synchronized(treePages) { treePages[shard] = page }
        return page
    }

    private fun entriesSemanticsValid(
        shard: Int,
        entries: List<Pair<Long, String>>,
        count: Int
    ): Boolean {
        if (count < 0 || count > PassJournal.FIN_PAGE_MAX) return false
        if (entries.size != count) return false
        var prev = 0L
        for ((id, digest) in entries) {
            if (id <= 0L || id > PassJournal.MAX_FIN_ID) return false
            if (id <= prev) return false
            if (PassJournal.finShardOf(id) != shard) return false
            if (!PassJournal.digestValid(digest)) return false
            prev = id
        }
        return true
    }

    private fun verifySidecar(declared: Map<Int, Pair<Int, String>>): Boolean {
        val t = trust ?: return true
        val map = t.load() ?: return false
        val eagerShards = pages.filterValues { it.eager }.keys
        val expected = declared.keys.filter { it !in eagerShards }.toSet()
        val actual = map.keys.filter { it !in eagerShards }.toSet()
        if (expected != actual) return false
        for (shard in expected) {
            val e = map.getValue(shard)
            val d = declared.getValue(shard)
            if (e.count != d.first || e.sha != d.second) return false
            if (!t.statConsistent(shard, e)) return false
        }
        return true
    }

    internal var lastVerifyFailure: String? = null

    private fun verifyAllFull(): Boolean {
        lastVerifyFailure = null
        fun fail(why: String): Boolean { lastVerifyFailure = why; return false }
        return try {
            if (tree != null) {
                val descs = tree.allDescriptors()
                if (descs.size != tree.count) return fail("page count ${descs.size} != ${tree.count}")
                if (descs.sumOf { it.second } != size) return fail("entry count != $size")
                val byShard = HashMap<Int, Pair<Int, String>>(descs.size)
                for (d in descs) {
                    if (d.second < 0 || d.second > PassJournal.FIN_PAGE_MAX) return fail("desc count")
                    byShard[d.first] = d.second to d.third
                }
                if (!verifySidecar(byShard)) return fail("sidecar")
                for ((shard, declared) in byShard) {
                    val page = pageFor(shard) ?: return fail("missing page $shard")
                    val entries = page.entries
                    if (!entriesSemanticsValid(shard, entries, declared.first)) return fail("semantics $shard/${declared.first}")
                    if (page.sha != declared.second) return fail("sha mismatch $shard")
                    if (page.eager && FileJournal.sha256Hex(page.payload) != page.sha) return fail("payload $shard")
                }
                for ((shard, page) in pages) {
                    if (!byShard.containsKey(shard)) return fail("extra page $shard")
                    if (page.eager && FileJournal.sha256Hex(page.payload) != page.sha) return fail("payload extra $shard")
                }
                true
            } else {
                val declared = pages.mapValues { it.value.declaredCount to it.value.sha }
                if (!verifySidecar(declared)) return fail("sidecar inline")
                for ((shard, page) in pages) {
                    val entries = page.entries
                    if (!entriesSemanticsValid(shard, entries, page.declaredCount)) return fail("semantics inline $shard")
                    if (FileJournal.sha256Hex(page.payload) != page.sha) return fail("payload inline $shard")
                }
                true
            }
        } catch (t: Throwable) {
            fail("exception ${t.message}")
        }
    }

    private fun verifyOverlayOnly(): Boolean {
        return try {
            val t = tree
            if (t != null) {
                // Source descriptors were verified by the inherited source; check the new
                // overridden descriptors against the tree's authenticated root.
                for (d in t.allDescriptors()) {
                    if (d.second < 0 || d.second > PassJournal.FIN_PAGE_MAX) return false
                    if (pages.containsKey(d.first)) {
                        val page = pages.getValue(d.first)
                        if (!entriesSemanticsValid(d.first, page.entries, d.second)) return false
                        if (page.sha != d.third) return false
                        if (page.eager && FileJournal.sha256Hex(page.payload) != page.sha) {
                            return false
                        }
                    }
                }
                for ((shard, page) in pages) {
                    if (page.eager) {
                        if (!entriesSemanticsValid(shard, page.entries, page.declaredCount)) {
                            return false
                        }
                        if (FileJournal.sha256Hex(page.payload) != page.sha) return false
                    }
                }
            } else {
                for ((shard, page) in pages) {
                    if (!page.eager) continue
                    if (!entriesSemanticsValid(shard, page.entries, page.declaredCount)) {
                        return false
                    }
                    if (FileJournal.sha256Hex(page.payload) != page.sha) return false
                }
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    /**
     * r60-B (G13) → r62-B: the FULL integrity scan, separated from the bounded hot-path
     * lookups. Materializing every page re-verifies its bytes/sha, count, ownership,
     * uniqueness, ordering and digests; a present sidecar must be canonical and consistent.
     * [full] = false uses the same authenticated content proof (size/mtime are only hints).
     */
    fun verifyAll(full: Boolean = true): Boolean {
        if (verifiedOnce) return true
        val source = inheritedSource
        if (source != null && source.verifiedOnce) {
            val ok = verifyOverlayOnly()
            if (ok) verifiedOnce = true
            return ok
        }
        val ok = if (source != null && !source.verifyAll(full)) false else verifyAllFull()
        if (ok) verifiedOnce = true
        return ok
    }

    /**
     * One shard: its DECLARED entry count and sha256 come from the verified manifest; the
     * entries and payload materialize on FIRST ACCESS ONLY (r60-B, G13).
     */
    class Page internal constructor(
        val declaredCount: Int,
        val sha: String,
        /** True when the entries are already materialized (migrated/in-memory evidence). */
        val eager: Boolean,
        private val materializer: () -> Pair<List<Pair<Long, String>>, String>
    ) {
        private val materialized by lazy(LazyThreadSafetyMode.NONE) { materializer() }
        val entries: List<Pair<Long, String>> get() = materialized.first
        val payload: String get() = materialized.second

        internal fun with(id: Long, digest: String): Page {
            // Copy this bounded page's list only, insert in order.
            val prev = entries
            val next = ArrayList<Pair<Long, String>>(prev.size + 1)
            var placed = false
            for (e in prev) {
                if (e.first == id) {
                    next.add(id to digest)
                    placed = true
                } else {
                    if (!placed && e.first > id) {
                        next.add(id to digest)
                        placed = true
                    }
                    next.add(e)
                }
            }
            if (!placed) next.add(id to digest)
            return eager(next)
        }

        companion object {
            /** An already-materialized page: the payload is built and hashed EXACTLY once. */
            fun eager(entries: List<Pair<Long, String>>): Page {
                pageHashes.incrementAndGet()
                val payload = PassJournal.finPagePayload(entries)
                val sha = FileJournal.sha256Hex(payload)
                return Page(entries.size, sha, eager = true) { entries to payload }
            }
        }
    }

    fun get(id: Long): String? {
        val shard = PassJournal.finShardOf(id)
        val page = pageFor(shard) ?: return null
        var lo = 0
        var hi = page.entries.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val key = page.entries[mid].first
            when {
                key < id -> lo = mid + 1
                key > id -> hi = mid - 1
                else -> return page.entries[mid].second
            }
        }
        return null
    }

    operator fun contains(id: Long): Boolean = get(id) != null

    /** Only the HIGHEST page can hold the highest id, so this reads at most one page. */
    val lastId: Long
        get() {
            if (tree != null) {
                val last = tree.lastDescriptor()
                pages[last.first]?.let { p ->
                    return p.entries.lastOrNull()?.first ?: 0L
                }
                return pageFor(last.first)?.entries?.lastOrNull()?.first ?: 0L
            }
            return pages.keys.maxOrNull()?.let { pages.getValue(it).entries.last().first } ?: 0L
        }

    val isEmpty: Boolean get() = size == 0

    fun with(id: Long, digest: String): FinIndex {
        if (get(id) == digest) return this
        val shard = PassJournal.finShardOf(id)
        if (tree != null) {
            val existingPage = pageFor(shard)
            val prevEntries = existingPage?.entries ?: emptyList()
            val replaced = prevEntries.any { it.first == id }
            val next = ArrayList<Pair<Long, String>>(prevEntries.size + 1)
            var placed = false
            for (e in prevEntries) {
                if (e.first == id) { next.add(id to digest); placed = true }
                else {
                    if (!placed && e.first > id) { next.add(id to digest); placed = true }
                    next.add(e)
                }
            }
            if (!placed) next.add(id to digest)
            val page = Page.eager(next)
            val newTree = tree.withDescriptor(shard, next.size, page.sha)
            val nextPages = HashMap<Int, Page>(pages.size + 1)
            nextPages.putAll(pages)
            nextPages[shard] = page
            return FinIndex(nextPages, if (replaced) size else size + 1,
                newTree, treeLoader, trust, dirty + shard, inheritedSource = this)
        }
        val prev = pages[shard]
        val prevEntries = prev?.entries
        val replaced = prevEntries != null && prevEntries.any { it.first == id }
        val page = prev?.with(id, digest) ?: Page.eager(listOf(id to digest))
        val next = HashMap<Int, Page>(pages.size + 1)
        next.putAll(pages)
        next[shard] = page
        return chooseRepresentation(next, if (replaced) size else size + 1, trust,
            dirty + shard, inheritedSource = this)
    }

    fun pageNumbers(): Set<Int> =
        if (tree != null) tree.allDescriptors().mapTo(HashSet()) { it.first } + pages.keys
        else pages.keys

    fun pagePayload(page: Int): String? {
        if (tree != null) {
            pages[page]?.let { return it.payload }
            return pageFor(page)?.payload ?: return null
        }
        return pages[page]?.payload
    }

    fun pageSha(page: Int): String? {
        if (tree != null) {
            pages[page]?.let { return it.sha }
            return tree.descriptor(page)?.second
        }
        return pages[page]?.sha
    }

    /** r59-A (F1): every page's content digest — straight from the verified manifest. */
    fun shaByPage(): Map<Int, String> {
        if (tree != null) {
            val out = HashMap<Int, String>()
            for (d in tree.allDescriptors()) out[d.first] = d.third
            for ((page, p) in pages) out[page] = p.sha
            return out
        }
        return pages.mapValues { it.value.sha }
    }

    fun entries(): Sequence<Pair<Long, String>> =
        if (tree != null) tree.allDescriptors().asSequence().flatMap { d ->
            pageFor(d.first)?.entries?.asSequence() ?: emptySequence()
        } else pages.keys.sorted().asSequence().flatMap { pages.getValue(it).entries.asSequence() }

    /** r61-A (H3): entries of pages whose materializer is already in memory (migration). */
    fun eagerEntriesWithPage(): Sequence<Triple<Int, Long, String>> =
        pages.asSequence().filter { it.value.eager }.flatMap { (page, p) ->
            p.entries.asSequence().map { Triple(page, it.first, it.second) }
        }

    /**
     * The integrity manifest carried INSIDE the image (E6): `page:entries:sha256` per populated
     * page, ascending. Declared counts and shas are manifest data — O(pages), ZERO page reads.
     *
     * r61-D (H13): a large page set serializes as the bounded `@root:count` marker. r62-B:
     * representation choice is centralized here so inline indexes above the page/byte budget
     * promote and existing inline generations stay readable and promote on their next commit.
     */
    fun manifest(): String =
        if (tree != null) FinTree.marker(tree.root, tree.count)
        else pages.keys.sorted().joinToString(";") { k ->
            val p = pages.getValue(k)
            "$k:${p.declaredCount}:${p.sha}"
        }

    companion object {
        val EMPTY = FinIndex(emptyMap(), 0)

        /**
         * r58-B (E12) test seam: how many shard pages have been materialised and hashed. One
         * completion must cost ONE bounded page; the old flat map re-hashed every shard per commit.
         */
        internal val pageHashes = java.util.concurrent.atomic.AtomicLong()

        private fun manifestBytes(pages: Map<Int, Page>): Long {
            var total = 0L
            var first = true
            for (k in pages.keys.sorted()) {
                val p = pages.getValue(k)
                if (!first) total += 1L
                first = false
                total += k.toString().length.toLong() + 1L +
                    p.declaredCount.toString().length.toLong() + 1L + 64L
            }
            return total
        }

        private fun shouldPack(pages: Map<Int, Page>): Boolean =
            pages.size > FinTree.INLINE_PAGES_MAX ||
                manifestBytes(pages) > FinTree.INLINE_MANIFEST_MAX_BYTES.toLong()

        private fun chooseRepresentation(
            pages: Map<Int, Page>,
            size: Int,
            trust: PageTrust?,
            dirty: Set<Int> = emptySet(),
            inheritedSource: FinIndex? = null
        ): FinIndex {
            if (pages.isEmpty()) {
                return FinIndex(pages, size, trust = trust, dirty = dirty,
                    inheritedSource = inheritedSource)
            }
            if (!shouldPack(pages)) {
                return FinIndex(pages, size, trust = trust, dirty = dirty,
                    inheritedSource = inheritedSource)
            }
            val descs = pages.keys.sorted().map { k ->
                val p = pages.getValue(k)
                Triple(k, p.declaredCount, p.sha)
            }
            val tree = FinTree.fromDescriptors(descs)
            return FinIndex(pages, size, tree, treeLoader = null, trust = trust, dirty = dirty,
                inheritedSource = inheritedSource)
        }

        fun of(entries: Iterable<Pair<Long, String>>, trust: PageTrust? = null): FinIndex {
            val byShard = TreeMap<Int, MutableList<Pair<Long, String>>>()
            for ((id, digest) in entries) {
                byShard.getOrPut(PassJournal.finShardOf(id)) { mutableListOf() }.add(id to digest)
            }
            val pages = HashMap<Int, Page>(byShard.size)
            var n = 0
            for ((shard, list) in byShard) {
                PassJournal.Work.entriesSorted.addAndGet(list.size.toLong())
                list.sortBy { it.first }
                pages[shard] = Page.eager(list)
                n += list.size
            }
            return chooseRepresentation(pages, n, trust)
        }

        /** Build straight from verified page payloads (legacy callers). */
        fun fromPagePayloads(payloads: Map<Int, String>, shas: Map<Int, String>): FinIndex {
            val parsed = LinkedHashMap<Int, List<Pair<Long, String>>>()
            for ((shard, payload) in payloads) {
                if (payload.isEmpty()) continue
                val map = PassJournal.parseFinPage(payload)
                parsed[shard] = map.entries.map { it.key to it.value }
            }
            return fromParsedPages(parsed, payloads, shas)
        }

        /**
         * r59-B (F13): build from entries the strict decoder ALREADY parsed. Entries are sorted
         * only when the page is not already ascending (canonical pages pay zero sorts).
         */
        fun fromParsedPages(
            parsedPages: Map<Int, List<Pair<Long, String>>>,
            payloads: Map<Int, String>,
            shas: Map<Int, String>,
            trust: PageTrust? = null
        ): FinIndex {
            val pages = HashMap<Int, Page>(parsedPages.size)
            var n = 0
            for ((shard, entries) in parsedPages) {
                val payload = payloads[shard] ?: continue
                val sorted = entries.zipWithNext().all { (a, b) -> a.first < b.first }
                val list = if (sorted) entries else {
                    PassJournal.Work.entriesSorted.addAndGet(entries.size.toLong())
                    entries.sortedBy { it.first }
                }
                val sha = shas[shard] ?: FileJournal.sha256Hex(payload)
                pages[shard] = Page(list.size, sha, eager = true) { list to payload }
                n += list.size
            }
            return chooseRepresentation(pages, n, trust)
        }

        /**
         * r60-B (G13): an index over VERIFIED manifest declarations. No page byte is read here;
         * [loader] supplies one page's entries+payload on demand and must itself re-verify the
         * page (sha, declared count, ownership, uniqueness, digest grammar) before returning.
         * r62-B: an oversized inline manifest is readable and promotes to the packed tree
         * representation in memory, so the next commit publishes the bounded marker/finmeta.
         */
        fun fromManifest(
            manifest: Map<Int, Pair<Int, String>>,
            loader: (Int) -> Pair<List<Pair<Long, String>>, String>,
            trust: PageTrust? = null
        ): FinIndex {
            val pages = HashMap<Int, Page>(manifest.size)
            var n = 0
            for ((shard, declared) in manifest) {
                pages[shard] = Page(declared.first, declared.second, eager = false) { loader(shard) }
                n += declared.first
            }
            return chooseRepresentation(pages, n, trust)
        }

        /** r61-D (H13): an index backed by the authenticated packed tree, loaded lazily. */
        fun fromTree(
            tree: FinTree,
            loader: (Int, Int, String) -> Pair<List<Pair<Long, String>>, String>,
            trust: PageTrust? = null,
            dirty: Set<Int> = emptySet()
        ): FinIndex = FinIndex(emptyMap(), -1, tree, loader, trust, dirty)
    }
}
