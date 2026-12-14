package com.sentra.helper

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.util.IdentityHashMap

/**
 * P0-04 / r54: the durable pass journal — ONE authoritative transactional store.
 *
 * The v1 journal was a bag of individual preference keys. `SharedPreferences` updates MEMORY
 * before DISK, so a rejected `commit()` could not roll a multi-key read-modify-write back: the
 * rejected completion stayed visible, the counter stayed advanced, and the NEXT commit made the
 * ghost durable. Reads were also unthrottled across callers and the dedup ring held 32 ids.
 *
 * The journal is now a single serialized blob ([KEY_BLOB]) mirroring the pre-audit flat keys for
 * old readers in the SAME editor commit:
 *
 *  - `boot` / `seq` / `last` — the id source, SEPARATE from the ordering guarantee `last`. Both
 *    are reserved together with the START, in one commit, so identity can never outrun a failed
 *    START; unreadable ordering state refuses allocation instead of inventing `1000001`.
 *  - `pending` — the START marker (id + stamp, stamp 0 = unknown). A START is a PREREQUISITE:
 *    without a confirmed one a completion is refused with zero mutations.
 *  - `done*` — the completion record with its completion stamp (never the START stamp).
 *  - `fin` — every finalized id with a payload digest. Uniqueness lives in the transaction, so a
 *    duplicate is a byte-preserving no-op after any number of newer passes, a different payload
 *    under the same id is a conflict, and unreadable evidence fails closed.
 *  - `history` — the ring log, committed with the completion, so a rejected finalization leaves
 *    no ghost line.
 *  - `count` / `countEver` / `schema` / `legacy` — credit and its provenance. Migration happens
 *    exactly once, atomically, on first use; an absent total with prior evidence is INCOMPLETE
 *    and is never reset to 1; `Int.MAX_VALUE` saturates without an increment claim.
 *  - `noted` — the acknowledged interruption id, committed together with its evidence line.
 *
 * r57-A (D1): the journal's persistence boundary is ISOLATED — the blob and every journal-owned
 * key live in their OWN preference store ([SafeStore.JOURNAL_FILE]), so an unrelated writer's
 * commit in the shared `sentra_guard` store can never flush a rejected (memory-staged) journal
 * blob to disk and let a cold reload count a completion the journal refused. The
 * EventLog-visible legacy keys are copied into the shared store only AFTER a durable commit.
 *
 * Serialization: every mutation runs under a per-store lock, builds the next state as a COPY of
 * the confirmed one, commits ONE editor, and only swaps the confirmed state when the commit AND
 * its read-back succeeded. A rejected commit therefore leaves the confirmed state unchanged and
 * the result is [FinishResult.Rejected]; a lost read-back is [FinishResult.Indeterminate]. A
 * later read reconciles by pass id. r57-A (D9): allocation commits are compare-and-set against
 * the durable image they were derived from, so two warmed processes on one image can never both
 * reserve the same id — the stale writer re-derives from the winner's committed state.
 */
object PassJournal {

    private const val TAG = "SentraJournal"

    /** The one authoritative key. */
    internal const val KEY_BLOB = "journal_v2"

    /**
     * r57-A (D1): the journal's ISOLATED preference store — no unrelated writer ever touches it
     * (see [SafeStore.JOURNAL_FILE] for the boundary rationale).
     */
    internal const val JOURNAL_FILE = SafeStore.JOURNAL_FILE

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
     * r57-B (finalization cost): that permanence used to live INSIDE the blob — every journal
     * transaction re-encoded, re-sorted and rewrote the whole map (a ~100 KB `fin=` line at a
     * few thousand completions). The evidence now lives in its own FIXED-SHARD keys next to
     * the blob: a transaction stages only the shard(s) whose entries it changed, so the
     * per-commit cost is entries/shards instead of the whole history, while uniqueness stays
     * permanent (each id:digest pair is kept forever, in exactly one shard).
     */

    /** The permanent-finalization evidence shards (r57-B), inside the ISOLATED journal store. */
    internal const val FIN_SHARD_PREFIX = "fin_"

    /** Fixed shard count: per-commit fin cost is bounded by entries/[FIN_SHARDS]. */
    internal const val FIN_SHARDS = 32

    internal fun finShardKey(shard: Int): String = "$FIN_SHARD_PREFIX$shard"

    private fun finShardOf(id: Long): Int = (id % FIN_SHARDS).toInt()

    /** Sequence room per boot. Far above any plausible number of passes in one process. */
    private const val BOOT_SPAN = 1_000_000L

    /** Consecutive-equivalent healthy passes are only re-recorded after this much elapsed time. */
    const val OK_LOG_THROTTLE_MS = 60_000L

    private const val MAGIC = "1"

    /** r57-A (D6): the current payload-digest format version (see [digestOf]). */
    private const val DIGEST_VERSION = "v2"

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
        val attempts: Int = 0
    ) {
        val pending: Boolean get() = state == DeliveryState.ATTEMPTED ||
            state == DeliveryState.FAILED || state == DeliveryState.UNCONFIRMED
    }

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
        val completed: Completion? = null,
        val doneMalformed: Boolean = false,
        /** r56-A (RC3): permanent evidence — every id ever finalized keeps its payload digest. */
        val fin: Map<Long, String> = emptyMap(),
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

    private sealed class Load {
        data class Ok(
            val state: Snap,
            /**
             * r57-A (D9): the raw durable blob this state was decoded from (null = adopted
             * from the legacy image, so the comparison target is "no blob yet").
             */
            val base: String? = null,
            /**
             * r57-B: the decoded blob still carried an inline `fin=` line (a pre-shard
             * record). Until a transaction of this process rewrites the state, the inline
             * entries are part of the durable evidence, so the next commit dumps every
             * populated shard (one-time migration) instead of diffing against shards that do
             * not cover the inline entries yet.
             */
            val blobCarriedFin: Boolean = false
        ) : Load()
        object Unreadable : Load()
        data class Invalid(val reason: String) : Load()
    }

    private class Store {
        val lock = Any()
        /** The CONFIRMED state. Only ever replaced after a committed, read-back transaction. */
        var confirmed: Load.Ok? = null
    }

    /**
     * r57-A (D9): ONE store PER PROCESS, keyed by the application context. Two contexts over
     * the same image are two independent journal instances (separate processes/classloaders),
     * each with its own confirmed cache; allocation fences them against the DURABLE image
     * (see [commit]'s compare-and-set), never against another instance's memory.
     */
    private val registry = IdentityHashMap<Context, Store>()

    private fun store(context: Context): Store? {
        val app = try {
            context.applicationContext
        } catch (t: Throwable) {
            context
        }
        val prefs = SafeStore.prefs(app, SafeStore.JOURNAL_FILE) ?: return null
        return synchronized(registry) { registry.getOrPut(app) { Store() } }
    }

    /* ------------------------------------------------------------------ identity */

    /** The pass currently executing in THIS process (0 = none). */
    @Volatile
    var inFlightId: Long = 0L
        private set

    fun markInFlight(id: Long) { inFlightId = id }
    fun clearInFlight(id: Long) { if (inFlightId == id) inFlightId = 0L }

    /** Test seam: simulate a cold process (drop every confirmed state). */
    fun resetProcessForTests() {
        synchronized(registry) { registry.clear() }
        inFlightId = 0L
        streakBroken = false
        recordedInProcess = false
    }

    /** Test seam kept from v1: identity lives durably now, so this is a process restart. */
    fun resetIdentityForTests() = resetProcessForTests()

    sealed class StartResult {
        data class Started(val id: Long, val startedMs: Long) : StartResult()
        data class Refused(val reason: String) : StartResult()
    }

    /**
     * Reserve identity AND ordering AND the START inside one commit. Refuses (fail closed) when
     * the ordering state cannot be read — a reused or invented id is worse than no id.
     *
     * r57-A (D9): the allocation decision is made against the DURABLE image and committed with
     * a compare-and-set. A second warmed process that derived the same id from an older image
     * loses the CAS, reloads the fresh image (with the winner's reservation) and allocates
     * above it — the loser can no longer overwrite the winner's START marker.
     */
    fun startPass(context: Context, startedMs: Long): StartResult {
        val store = store(context) ?: return StartResult.Refused("storage unavailable")
        synchronized(store.lock) {
            for (attempt in 1..4) {
                val st = when (val load = load(context, store)) {
                    is Load.Ok -> load
                    Load.Unreadable -> return StartResult.Refused("journal unreadable")
                    is Load.Invalid -> return StartResult.Refused(load.reason)
                }
                val id = allocate(st.state) ?: return StartResult.Refused("ordering state unreadable")
                // r56-A (RM6): the START itself reserves ORDERING durably — boot/seq/last advance in
                // the SAME commit as the marker, so even a store that loses the marker cannot hand
                // the id out twice, and a second JVM on the same image allocates above it.
                val next = reconcileInto(st.state, startedMs, nowMs())
                    .copy(
                        pending = StartMarker(id, startedMs),
                        boot = id / BOOT_SPAN,
                        seq = id % BOOT_SPAN,
                        lastId = maxOf(st.state.lastId, id),
                        reserved = st.state.reserved + id
                    )
                return when (val c = commit(context, store, next, expect = st.base ?: "")) {
                    Commit.Saved -> StartResult.Started(id, startedMs).also { markInFlight(id) }

                    Commit.Rejected -> StartResult.Refused("start not durable")
                    is Commit.Indeterminate -> StartResult.Refused("start unconfirmed")
                    is Commit.Stale -> {
                        store.confirmed = null               // re-derive from the fresh image
                        continue
                    }
                }
            }
            return StartResult.Refused("ordering raced with another writer")
        }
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
        // completed records, (RM6) adopted legacy credit evidence and the delivery watermarks.
        val floor = maxOf(
            st.lastId,
            st.pending?.id ?: 0L,
            st.completed?.id ?: 0L,
            st.reserved.maxOrNull() ?: 0L,
            st.fin.maxOfOrNull { it.key } ?: 0L,
            st.finLegacy.maxOrNull() ?: 0L,
            st.alertState,
            st.alertPosted,
            st.delivery.id
        )
        if (floor < 0L) return null
        var seed = st.boot
        var seq = st.seq
        if (seed <= 0L || seq < 0L || seq >= BOOT_SPAN) {
            // Corrupt seed: rebuild it from the highest id this store ever proved.
            seed = floor / BOOT_SPAN + 1L
            seq = floor % BOOT_SPAN
        }
        var candidate = seed * BOOT_SPAN + seq + 1L
        if (candidate <= floor) {
            // The persisted seed/seq lag the floor (a lost identity write): climb above it.
            candidate = floor + 1L
            seed = candidate / BOOT_SPAN
            seq = candidate % BOOT_SPAN
        }
        if (candidate <= 0L) return null
        return candidate
    }

    /** Persist the START for an already reserved id. False = not durable. */
    fun begin(context: Context, id: Long, startedMs: Long): Boolean {
        val store = store(context) ?: return false
        synchronized(store.lock) {
            val st = (load(context, store) as? Load.Ok) ?: return false
            if (id <= 0L || id < st.state.lastId) return false
            if (st.state.fin.containsKey(id) || id in st.state.finLegacy) return false
            val next = reconcileInto(st.state, startedMs, nowMs()).copy(
                boot = id / BOOT_SPAN, seq = id % BOOT_SPAN, lastId = id,
                pending = StartMarker(id, startedMs),
                reserved = st.state.reserved + id
            )
            // r57-A (D9): fenced like the START — a stale writer loses the CAS.
            return commit(context, store, next, expect = st.base ?: "") == Commit.Saved
        }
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

    sealed class FinishResult {
        data class Saved(val credited: Boolean, val count: Int?, val saturated: Boolean = false) :
            FinishResult()

        /** The stored record wins; null when only adopted legacy evidence exists for the id. */
        data class Duplicate(val completion: Completion?) : FinishResult()
        class NotStarted(val reason: String) : FinishResult()
        class Rejected(val reason: String) : FinishResult()

        /** The write may or may not have landed; the confirmed state did NOT advance. */
        class Indeterminate(val reason: String) : FinishResult()
        data class Conflict(val completion: Completion?) : FinishResult()
    }

    /**
     * Atomically finalize one pass: outcome, completion stamp, credit and history line ride ONE
     * commit of the whole journal. Nothing is credited or published without it.
     *
     * r56-A (RC1): this is the SOLE writer of pass-bound history lines — the mid-pass extra
     * evidence and the boot surface's output ride every commit path they belong to, and there
     * is no fallback writer anywhere else. r56-A (RC3): a completion requires durable
     * membership in the outstanding reservation set; the digest binds EVERY persisted payload
     * field; finalized identity is permanent evidence.
     */
    fun finish(context: Context, req: Finish): FinishResult {
        val store = store(context) ?: return FinishResult.Indeterminate("storage unavailable")
        synchronized(store.lock) {
            val st = when (val load = load(context, store)) {
                is Load.Ok -> load.state
                Load.Unreadable -> return FinishResult.Indeterminate("journal unreadable")
                is Load.Invalid -> return FinishResult.Indeterminate("journal malformed: ${load.reason}")
            }
            val pending = st.pending
            val digest = digestOf(req)
            // Durable duplicate/conflict evidence first, then adopted legacy evidence.
            // r57-A (D6): the digest is VERSIONED. A mismatch between two digests of the SAME
            // version is a conflict; an OLD-format digest (a pre-r57 blob, upgraded in place)
            // is unknown-payload evidence — the replay is answered as a duplicate, never as a
            // conflict, because the stored bytes cannot be compared with the new payload hash.
            val known = st.fin[req.id]
            if (known != null) {
                if (known.startsWith("$DIGEST_VERSION:") && known != digest) {
                    val stored = st.completed?.takeIf { it.id == req.id }
                    return FinishResult.Conflict(stored)
                }
                // Byte-preserving no-op; only a leftover START of this same pass is repaired.
                if (pending != null && pending.id == req.id) {
                    val repaired = st.copy(pending = null, reserved = st.reserved - req.id)
                    if (commit(context, store, repaired) != Commit.Saved) {
                        return FinishResult.Indeterminate("duplicate not acknowledged")
                    }
                }
                return FinishResult.Duplicate(st.completed?.takeIf { it.id == req.id })
            }
            if (req.id in st.finLegacy) {
                // Adopted legacy credit evidence: the id IS finalized, the payload unknowable.
                return FinishResult.Duplicate(st.completed?.takeIf { it.id == req.id })
            }
            // r56-A (RC3): DURABLE membership in the outstanding reservation set — never an id
            // comparison against the newest record. The START's own id is implicitly reserved.
            val outstanding = req.id in st.reserved || pending?.id == req.id
            if (!outstanding) return FinishResult.NotStarted("no durable reservation for #${req.id}")
            // Unreadable uniqueness evidence: the id may or may not have been finalized already.
            if (!st.dedupKnown) return FinishResult.Indeterminate("dedup evidence unreadable")
            // Unreadable HISTORY cannot hold a record. Crediting anyway produced a
            // "saved" pass with no line anywhere (and the ring was silently destroyed by the
            // next write). Fail closed: nothing is credited or published without a record.
            if (!st.historyKnown) return FinishResult.Indeterminate("history unreadable")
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
            val fin = LinkedHashMap(st.fin)
            fin[req.id] = digest
            // Both the log decision and the stamp live in the same transaction, under the lock:
            // two concurrent healthy passes cannot both pass the throttle. A durable streak
            // break (RM9) forces the record even inside the throttle window.
            val doLog = req.log &&
                (req.force || st.streakBreak ||
                    shouldLogState(st, req.healthClass, excludeId = req.id,
                        continuityProven = recordedInProcess))
            var next = st.copy(
                fin = fin,
                reserved = st.reserved - req.id,
                count = when (val n = credit.next) {
                    null -> st.count
                    else -> Count.Value(n)
                },
                countEver = st.countEver || credit.next != null,
                schema = 1,
                pending = if (ownsStart) null else st.pending,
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
                    alertState = req.id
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

            return when (val c = commit(context, store, next)) {
                Commit.Saved -> {
                    if (doLog) {
                        streakBroken = false
                        // r57-B (D11): this process owns the throttle anchor from here on.
                        recordedInProcess = true
                    }
                    FinishResult.Saved(completion.credited, credit.next, credit.saturated)
                }
                Commit.Rejected -> FinishResult.Rejected("commit rejected")
                is Commit.Indeterminate -> FinishResult.Indeterminate(c.reason)
                is Commit.Stale -> FinishResult.Indeterminate(c.reason)
            }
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
     * r57-A (D6): the digest is VERSIONED and binds EVERY transaction-bound input: the record
     * fields, the credit decision input, the pass's ordered extra evidence and the boot
     * surface's output line. The winner's transaction commits all of them, so a replay whose
     * bound evidence differs is a different payload — a conflict, not a duplicate. A faithful
     * replay hashes identically and stays a byte-preserving duplicate. Old-format digests (the
     * pre-r57 FNV text, as left by c660f0c-era blobs) are recognized by the missing version
     * prefix and answered as unknown-payload legacy evidence instead of a conflict.
     */
    private fun digestOf(req: Finish): String {
        val payload = listOf(
            req.completedMs, req.source, req.report.kind.name, req.report.action.name,
            req.report.title, req.report.body, req.line, req.healthClass.name,
            req.creditEligible,
            req.extra,                                        // ordered: the evidence sequence
            req.bootLine ?: ""
        ).joinToString("\u0002")
        val md = java.security.MessageDigest.getInstance("SHA-256")
        val h = md.digest(payload.toByteArray(Charsets.UTF_8))
        return DIGEST_VERSION + ":" + h.joinToString("") { "%02x".format(it) }
    }

    /* ------------------------------------------------------------------ history */

    /** Append a non-pass line (boot, watchdog, self-hide) inside its own transaction. */
    fun appendHistory(context: Context, entry: String): List<String> {
        val store = store(context) ?: return emptyList()
        synchronized(store.lock) {
            val st = (load(context, store) as? Load.Ok)?.state ?: return emptyList()
            if (!st.historyKnown) return emptyList()
            val next = st.copy(history = RingLog.append(st.history, entry))
            return if (commit(context, store, next) == Commit.Saved) next.history else st.history
        }
    }

    /* ------------------------------------------------------------------ interruption */

    /**
     * Commit the interruption evidence AND its acknowledgement together, before a new START.
     * Returns true when nothing is left unreconciled.
     */
    fun reconcile(context: Context, nowMs: Long = nowMs()): Boolean {
        val store = store(context) ?: return false
        synchronized(store.lock) {
            val st = (load(context, store) as? Load.Ok)?.state ?: return false
            if (!needsNotice(st)) return true
            val next = notice(st, nowMs)
            // r56-A (RM5): nothing was acknowledged (unreadable history) — unreconciled.
            if (next === st) return false
            return commit(context, store, next) == Commit.Saved
        }
    }

    private fun needsNotice(st: Snap): Boolean {
        val marker = st.pending ?: return false
        if (marker.id == inFlightId) return false
        if (marker.id <= (st.completed?.id ?: 0L)) return false
        return st.interruptNoted < marker.id
    }

    /**
     * r56-A (RM5): the interruption line AND its acknowledgement are ONE transaction — and an
     * unreadable history cannot carry the evidence line, so nothing is acknowledged at all
     * (the old code advanced `noted` with no evidence and returned "reconciled").
     *
     * r57-A (D2): the acknowledgement RETIRES the dead pass everywhere — its reservation is
     * dropped AND its START marker is cleared, so the marker (which the old code kept as
     * "historical evidence" inside the ACTIVE pending slot) can no longer vouch for a late
     * completion: not warm (membership needs the reservation), not cold (decode no longer
     * re-derives a reservation from an already-acknowledged marker), and not after the
     * replacement START (the reconciled set is the replacement's, not the dead id's). The
     * interruption itself stays `noted` + the history line — historical evidence, retired.
     */
    private fun notice(st: Snap, nowMs: Long): Snap {
        val marker = st.pending ?: return st
        if (!needsNotice(st)) return st
        if (!st.historyKnown) return st                       // no evidence ⇒ no acknowledgement
        val line = RingLog.line(
            nowMs, "startup",
            "INTERRUPTED — check started ${stampOrUnknown(marker.startedMs)} left no saved result"
        )
        return st.copy(
            history = RingLog.append(st.history, line),
            interruptNoted = marker.id,
            reserved = st.reserved - marker.id,
            pending = if (st.interruptNoted >= marker.id) st.pending else null,
            // r54-b: an interruption ends the stable streak — the next healthy pass is
            // recorded even if it lands inside the throttle window.
            lastHealth = null,
            streakBreak = true
        )
    }

    /** Notice + new START are ONE transaction, so a trigger cannot swallow a dead pass. */
    private fun reconcileInto(st: Snap, startedMs: Long, nowMs: Long): Snap =
        if (needsNotice(st)) notice(st, nowMs) else st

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
        appendHistory(context, line)
    }

    fun readCompletion(context: Context): Read<Completion> {
        val st = snapshotOf(context) ?: return Read.Unreadable
        return when {
            st.doneMalformed -> Read.Invalid
            st.completed == null -> Read.Absent
            else -> Read.Present(st.completed)
        }
    }

    fun readStart(context: Context): Read<StartMarker> {
        val st = snapshotOf(context) ?: return Read.Unreadable
        return when {
            st.startMalformed -> Read.Invalid
            st.pending == null -> Read.Absent
            else -> Read.Present(st.pending)
        }
    }

    /** Load (never mutate) the confirmed state; null = unreadable/invalid. */
    private fun snapshotOf(context: Context): Snap? = observe(context).snap

    /**
     * r56-B (RM8): the journal state and the process-global in-flight id are captured as ONE
     * coherent observation under the store lock — the dashboard model can no longer pair a
     * snapshot with an in-flight id sampled at some later instant.
     */
    private class Observed(val snap: Snap?, val inFlightId: Long)

    private fun observe(context: Context): Observed {
        val store = store(context) ?: return Observed(null, inFlightId)
        synchronized(store.lock) {
            return Observed((load(context, store) as? Load.Ok)?.state, inFlightId)
        }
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
        val freshZero: Boolean = false
    ) {
        val freshInstall: Boolean
            get() = historyState == EventLog.FieldState.ABSENT &&
                lastState == EventLog.FieldState.ABSENT &&
                (countState == EventLog.FieldState.ABSENT || freshZero)
    }

    fun dashboard(context: Context): Dashboard {
        val observed = observe(context)
        val st = observed.snap
        val inFlight = observed.inFlightId
        val doneState = when {
            st == null -> EventLog.FieldState.UNREADABLE
            st.doneMalformed -> EventLog.FieldState.INVALID
            st.completed == null -> EventLog.FieldState.ABSENT
            else -> EventLog.FieldState.PRESENT
        }
        val startState = when {
            st == null -> EventLog.FieldState.UNREADABLE
            st.startMalformed -> EventLog.FieldState.INVALID
            st.pending == null -> EventLog.FieldState.ABSENT
            else -> EventLog.FieldState.PRESENT
        }
        val marker = st?.pending
        val interrupted = st != null && marker != null && marker.id != inFlight &&
            marker.id >= (st.completed?.id ?: 0L)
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
        return Dashboard(
            completed = st?.completed,
            completionState = doneState,
            start = marker,
            startState = startState,
            interrupted = interrupted,
            inFlight = inFlight > 0L,
            delivery = st?.delivery ?: Delivery(),
            legacyCount = st?.legacy?.takeIf { it > 0 },
            legacyInvalid = st?.legacyKnown == false,
            history = st?.history ?: emptyList(),
            historyState = historyState,
            fixCount = fixCount,
            countState = countState,
            lastRunMs = lastRun,
            lastState = lastState,
            freshZero = freshZero
        )
    }

    /** ONE dashboard read of the journal; never re-probes. */
    fun state(context: Context): State {
        val d = dashboard(context)
        return State(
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
        val store = store(ctx) ?: return
        try {
            synchronized(store.lock) {
                val st = (load(ctx, store) as? Load.Ok)?.state ?: return
                if (st.streakBreak) return
                commit(ctx, store, st.copy(streakBreak = true))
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

    fun alertStateId(context: Context): Long = snapshotOf(context)?.alertState ?: 0L

    fun alertPostedId(context: Context): Long = snapshotOf(context)?.alertPosted ?: 0L

    fun delivery(context: Context): Delivery = snapshotOf(context)?.delivery ?: Delivery()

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

    /**
     * r54-b: claim the publication slot INSIDE the journal lock, so an older pass (recovery,
     * duplicate, unsaved replay) can never relabel the state a newer pass already published.
     * The claim is committed (attempted) before the notification call, which is why a crashed
     * or failed delivery stays recoverable instead of looking "posted".
     *
     * r57-A (D8): two fences added. (1) A pass with NO durable identity (id 0 — the refused
     * START diagnostic) is published OUTSIDE pass delivery state: no claim commit, no attempt
     * counter, so the diagnostic can never replace a real pass's delivery record nor reset its
     * attempts. (2) The retry cap is enforced INSIDE the atomic claim — a record that already
     * sits at [MAX_DELIVERY_ATTEMPTS] is skipped here, so no publish loop can defeat the cap
     * by rewriting the attempt counter from outside.
     */
    fun beginDelivery(context: Context, id: Long): DeliveryClaim {
        val store = store(context) ?: return DeliveryClaim.Indeterminate("storage unavailable")
        synchronized(store.lock) {
            // One retry for a single lost read: a transient fault must not lose the guard.
            var load = load(context, store)
            if (load == Load.Unreadable) load = load(context, store)
            val st = when (load) {
                is Load.Ok -> load.state
                else -> return DeliveryClaim.Unreadable("ordering state unreadable")
            }
            if (id <= 0L) return DeliveryClaim.Publish   // identity-less diagnostic: not recorded
            if (id <= st.alertPosted) return DeliveryClaim.Skip("already delivered")
            val newest = maxOf(st.delivery.id, st.alertState)
            if (newest > id) return DeliveryClaim.Skip("superseded by #$newest")
            if (st.delivery.id == id && st.delivery.attempts >= MAX_DELIVERY_ATTEMPTS) {
                return DeliveryClaim.Skip("delivery attempt cap reached")
            }
            val attempts = if (st.delivery.id == id) st.delivery.attempts + 1 else 1
            val next = st.copy(
                alertState = maxOf(st.alertState, id),
                delivery = Delivery(id, DeliveryState.ATTEMPTED, attempts)
            )
            return when (commit(context, store, next)) {
                Commit.Saved -> DeliveryClaim.Publish
                Commit.Rejected -> DeliveryClaim.Indeterminate("attempt not durable")
                is Commit.Indeterminate -> DeliveryClaim.Indeterminate("attempt unconfirmed")
                is Commit.Stale -> DeliveryClaim.Indeterminate("claim raced a newer writer")
            }
        }
    }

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
        if (id <= 0L) return
        val store = store(context) ?: return
        synchronized(store.lock) {
            val st = (load(context, store) as? Load.Ok)?.state ?: return
            val attempts = if (st.delivery.id == id) st.delivery.attempts else 1
            val accepted = state == DeliveryState.ACCEPTED
            val next = if (st.delivery.id != 0L && id < st.delivery.id) {
                // Superseded: the newer claim stands; only the posted marker may advance.
                st.copy(alertPosted = if (accepted) maxOf(st.alertPosted, id) else st.alertPosted)
            } else {
                st.copy(
                    delivery = Delivery(id, state, attempts),
                    alertPosted = if (accepted) maxOf(st.alertPosted, id) else st.alertPosted
                )
            }
            if (next != st) commit(context, store, next)
        }
    }

    /** Kept for callers/tests that only have a positive result. */
    fun markPosted(context: Context, id: Long) = completeDelivery(context, id, DeliveryState.ACCEPTED)

    /**
     * Recovery: an intended alert that was never (confirmably) posted. Bounded — a store whose
     * delivered-marker write keeps failing no longer retries the same alert forever.
     */
    fun pendingAlert(context: Context): Completion? {
        val st = snapshotOf(context) ?: return null
        val c = st.completed ?: return null
        if (c.id <= st.alertPosted) return null
        val d = st.delivery
        if (d.id != c.id) {
            // Pre-r54-b store: an alert intent with no delivery record still has to be posted.
            return if (st.alertState > st.alertPosted) c else null
        }
        if (!d.pending) return null
        return if (d.attempts >= MAX_DELIVERY_ATTEMPTS) null else c
    }

    /* ------------------------------------------------------------------ storage */

    private sealed class Commit {
        object Saved : Commit()
        object Rejected : Commit()
        class Indeterminate(val reason: String) : Commit()

        /** r57-A (D9): the durable image moved under the caller's decision (another writer). */
        class Stale(val reason: String) : Commit()
    }

    /**
     * ONE transaction of the ISOLATED journal store (r57-A D1): the blob and every journal-
     * owned key ride ONE editor of [SafeStore.JOURNAL_FILE] — a file no unrelated writer can
     * touch, so an unrelated commit can no longer flush a REJECTED (memory-staged) blob to
     * disk. The confirmed state only advances when the commit AND its read-back succeeded.
     *
     * When [expect] is given (allocation paths), the commit is a compare-and-set against the
     * durable image the decision was derived from; a mismatch is [Commit.Stale].
     *
     * The legacy-visible copies for the EventLog readers ([mirrorLegacyCopies]) are written
     * only AFTER a durable journal commit — they may lag, but can never run ahead of the
     * confirmed journal.
     */
    private fun commit(context: Context, store: Store, next: Snap, expect: String? = null): Commit {
        val prefs = SafeStore.prefs(context, SafeStore.JOURNAL_FILE)
            ?: return Commit.Indeterminate("storage unavailable")
        val encoded = encode(next)
        // r57-B: which fin SHARDS this transaction must (re)write — computed against the
        // confirmed state BEFORE it advances, and staged into the SAME editor as the blob, so
        // the shards commit and roll back with the journal atomically. A pre-shard record
        // (inline `fin=` line, [Load.Ok.blobCarriedFin]) is one-time dumped in full: its
        // entries are durable evidence the shard diff alone would not cover.
        val prev = store.confirmed
        val prevFin = prev?.state?.fin ?: emptyMap()
        val fullDump = prev == null || prev.blobCarriedFin
        val shardWrites = LinkedHashMap<Int, String>()
        for (shard in 0 until FIN_SHARDS) {
            val nextEntries = next.fin.entries
                .filter { finShardOf(it.key) == shard }
                .sortedBy { it.key }
            if (fullDump) {
                if (nextEntries.isNotEmpty()) {
                    shardWrites[shard] = nextEntries.joinToString(",") { "${it.key}:${it.value}" }
                } else if (prev != null) {
                    shardWrites[shard] = ""              // legacy layout: drop stale shard keys
                }
            } else {
                val prevEntries = prevFin.entries
                    .filter { finShardOf(it.key) == shard }
                    .sortedBy { it.key }
                if (prevEntries != nextEntries) {
                    shardWrites[shard] =
                        if (nextEntries.isEmpty()) ""
                        else nextEntries.joinToString(",") { "${it.key}:${it.value}" }
                }
            }
        }
        try {
            if (expect != null) {
                when (val cur = SafeStore.readStringValue(context, SafeStore.JOURNAL_FILE, KEY_BLOB)) {
                    is SafeStore.ReadResult.Present ->
                        if (cur.value != expect) return Commit.Stale("ordering raced with another writer")
                    SafeStore.ReadResult.Absent ->
                        if (expect.isNotEmpty()) return Commit.Stale("journal image appeared under this writer")
                    else -> Unit
                }
            }
            val e = prefs.edit()
            mirror(e, next, encoded)
            for ((shard, payload) in shardWrites) {
                if (payload.isEmpty()) e.remove(finShardKey(shard)) else e.putString(finShardKey(shard), payload)
            }
            if (!e.commit()) {
                Log.w(TAG, "journal commit rejected — confirmed state unchanged")
                return Commit.Rejected
            }
        } catch (t: Throwable) {
            Log.w(TAG, "journal commit failed — confirmed state unchanged", t)
            return Commit.Indeterminate(t.javaClass.simpleName)
        }
        // Durability acknowledgement. Memory-first storage still exposes the new value after a
        // failed disk write, so the read-back can only prove what landed on success.
        val back = when (val r = SafeStore.readStringValue(context, SafeStore.JOURNAL_FILE, KEY_BLOB)) {
            is SafeStore.ReadResult.Present -> r.value
            else -> null
        }
        if (back != encoded) {
            Log.w(TAG, "journal commit not visible on read-back — unconfirmed")
            // The write may well have landed: drop the confirmed state so the NEXT read
            // reconciles from storage instead of rebuilding from a stale copy.
            store.confirmed = null
            return Commit.Indeterminate("read-back mismatch")
        }
        store.confirmed = Load.Ok(next, encoded)
        mirrorLegacyCopies(context, next)
        return Commit.Saved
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
     * The journal-OWNED mirror keys, inside the same editor (and therefore the same commit and
     * the same failure mode) as the blob. Written to the ISOLATED journal file only.
     */
    private fun mirror(e: SharedPreferences.Editor, s: Snap, blob: String) {
        e.putString(KEY_BLOB, blob)
        e.putLong(KEY_BOOT, s.boot)
        e.putLong(KEY_SEQ, s.seq)
        if (s.pending != null) {
            e.putLong(KEY_START_ID, s.pending.id)
            e.putLong(KEY_START_MS, s.pending.startedMs)
        } else {
            e.remove(KEY_START_ID)
            e.remove(KEY_START_MS)
        }
        val done = s.completed
        if (done != null) {
            e.putLong(KEY_DONE_ID, done.id)
            e.putLong(KEY_DONE_MS, done.completedMs)
            e.putString(KEY_DONE_SOURCE, done.source)
            e.putString(KEY_DONE_KIND, done.kind)
            e.putString(KEY_DONE_ACTION, done.action)
            e.putString(KEY_DONE_TITLE, done.title)
            e.putString(KEY_DONE_BODY, done.body)
            e.putString(KEY_DONE_LINE, done.line)
            e.putString(KEY_DONE_CLASS, done.healthClass.name)
            e.putBoolean(KEY_DONE_CREDIT, done.credited)
        } else {
            for (k in listOf(
                KEY_DONE_ID, KEY_DONE_MS, KEY_DONE_SOURCE, KEY_DONE_KIND, KEY_DONE_ACTION,
                KEY_DONE_TITLE, KEY_DONE_BODY, KEY_DONE_LINE, KEY_DONE_CLASS, KEY_DONE_CREDIT
            )) e.remove(k)
        }
        // r57-A (D1): the EventLog-visible keys (enforcement_log/last/fix_count/pass_credit_id)
        // are written by [mirrorLegacyCopies] only, after this transaction proved durable —
        // they are not part of the journal store's image.
        if (s.legacy != null && s.legacy!! > 0) e.putString(KEY_LEGACY_COUNT, s.legacy.toString())
        else e.remove(KEY_LEGACY_COUNT)
        if (s.schema > 0) e.putString(KEY_COUNT_SCHEMA, s.schema.toString()) else e.remove(KEY_COUNT_SCHEMA)
        // RM6: adopted legacy credit ids stay listed alongside digested ones (round-trips).
        val creditIds = (s.fin.keys + s.finLegacy).sortedDescending().take(32)
        if (creditIds.isNotEmpty()) {
            e.putString(KEY_CREDIT_IDS, creditIds.joinToString(","))
        } else e.remove(KEY_CREDIT_IDS)
        e.putLong(KEY_ALERT_STATE_ID, s.alertState)
        e.putLong(KEY_ALERT_POSTED_ID, s.alertPosted)
        e.putLong(KEY_DELIVERY_ID, s.delivery.id)
        e.putString(KEY_DELIVERY_STATE, s.delivery.state.name)
        e.putInt(KEY_DELIVERY_ATTEMPTS, s.delivery.attempts)
        e.putLong(KEY_INTERRUPT_NOTED, s.interruptNoted)
        if (s.lastHealth != null) e.putString(KEY_LAST_HEALTH, s.lastHealth.name) else e.remove(KEY_LAST_HEALTH)
        e.putLong(KEY_LAST_LOG_MONO, s.lastLogMono)
    }

    /**
     * Load the confirmed state. Not cached unless [Load.Ok]; a transient fault is retried, a
     * corrupt blob stays Invalid (fail closed) until a transaction rewrites it. The blob lives
     * in the journal's OWN store (r57-A D1); an absent blob retries the legacy migration, a
     * refused migration is retried on every use (r57-A D4).
     *
     * r57-B: the permanent fin evidence is decoded from its fixed shards next to the blob
     * ([withFinShards]) — an inline pre-shard `fin=` line, when present, is still honored.
     */
    private fun load(context: Context, store: Store): Load {
        store.confirmed?.let { return it }
        return when (val raw = SafeStore.readStringValue(context, SafeStore.JOURNAL_FILE, KEY_BLOB)) {
            is SafeStore.ReadResult.Present -> when (val parsed = decode(raw.value)) {
                is Load.Ok -> parsed.withFinShards(context).also { store.confirmed = it }
                else -> parsed
            }
            SafeStore.ReadResult.Absent -> importLegacy(context)?.also { store.confirmed = it } ?: Load.Unreadable
            else -> Load.Unreadable
        }
    }

    /**
     * r57-B: fold the shard-held fin evidence into the decoded state. An unreadable shard or
     * a malformed entry degrades exactly like the old inline evidence did — dedup fails
     * closed — and a shard entry contradicting another copy of the same id does too.
     */
    private fun Load.Ok.withFinShards(context: Context): Load.Ok {
        var dedupKnown = state.dedupKnown
        val merged = LinkedHashMap(state.fin)
        for (shard in 0 until FIN_SHARDS) {
            when (val r = SafeStore.readStringValue(context, SafeStore.JOURNAL_FILE, finShardKey(shard))) {
                is SafeStore.ReadResult.Present -> for (part in r.value.split(',')) {
                    if (part.isEmpty()) continue
                    val i = part.indexOf(':')
                    val id = if (i > 0) part.substring(0, i).toLongOrNull() else null
                    val digest = if (i > 0) part.substring(i + 1) else null
                    when {
                        id == null || id <= 0L || digest.isNullOrEmpty() || digest.isEmpty() -> dedupKnown = false
                        else -> {
                            val prev = merged.put(id, digest)
                            if (prev != null && prev != digest) dedupKnown = false
                        }
                    }
                }
                SafeStore.ReadResult.Absent -> Unit
                else -> dedupKnown = false              // fin evidence unreadable: fail closed
            }
        }
        return if (merged == state.fin && dedupKnown == state.dedupKnown) this
        else Load.Ok(state.copy(fin = merged, dedupKnown = dedupKnown), base, blobCarriedFin)
    }

    /**
     * First use on a pre-v2 store: adopt the old total once, atomically, with provenance.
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
     * (no reuse, no double credit), an unreadable credit-id list fails dedup closed, and the
     * boot/sequence, completion and posted/delivery watermarks raise the ordering floor so no
     * new id is ever allocated under legacy evidence (and no delivery is skipped "as already
     * posted" because a new pass reused an old id). A credited completion recorded without a
     * total is PRIOR EVIDENCE: the store stays incomplete, never a fresh zero.
     */
    private fun importLegacy(context: Context): Load.Ok? {
        val countRaw = SafeStore.readStringValue(context, EventLog.KEY_FIX_COUNT)
        if (countRaw == SafeStore.ReadResult.Unreadable) return null
        // r57-A (D4): unreadable REQUIRED evidence refuses the migration outright — nothing is
        // adopted, cached or committed, and the originals are left byte-for-byte untouched.
        val historyRaw = SafeStore.readStringValue(context, EventLog.KEY)
        if (historyRaw == SafeStore.ReadResult.Unreadable) return null
        val legacyRaw = SafeStore.readStringValue(context, KEY_LEGACY_COUNT)
        val creditedIds = SafeStore.readStringValue(context, KEY_CREDIT_IDS)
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
        val lastRun = (SafeStore.readLongValue(context, EventLog.KEY_LAST) as? SafeStore.ReadResult.Present)?.value ?: 0L
        // r57-A (D3): the singular credit id IS finalized-credit evidence — a replay of that id
        // must be a duplicate, and the id raises the floor so it cannot be handed out again.
        var dedupKnown = true
        val finLegacy = LinkedHashSet<Long>()
        val creditIdRead = SafeStore.readLongValue(context, EventLog.KEY_CREDIT_ID)
        val creditId = (creditIdRead as? SafeStore.ReadResult.Present)?.value?.takeIf { it > 0L } ?: 0L
        if (creditId > 0L) finLegacy.add(creditId)
        if (creditIdRead is SafeStore.ReadResult.Malformed) dedupKnown = false
        when (creditedIds) {
            is SafeStore.ReadResult.Present -> {
                for (part in creditedIds.value.split(',')) {
                    val trimmed = part.trim()
                    if (trimmed.isEmpty()) continue
                    val id = trimmed.toLongOrNull()
                    if (id == null || id <= 0L) dedupKnown = false else finLegacy.add(id)
                }
            }
            // r57-A (D3): credit evidence that cannot be read must not silently vanish — dedup
            // fails closed instead of re-crediting an adopted id after the next restart.
            is SafeStore.ReadResult.Malformed -> dedupKnown = false
            SafeStore.ReadResult.Unreadable -> dedupKnown = false
            SafeStore.ReadResult.Absent -> Unit
        }
        // r57-A (D3): reservations, ordering floors, acknowledgements, credit and delivery
        // evidence are imported and validated — with a valid representation for the legacy ids.
        val startId = SafeStore.readLongValue(context, KEY_START_ID)
        val startMs = SafeStore.readLongValue(context, KEY_START_MS)
        var startMalformed = false
        var importedPending: StartMarker? = null
        when (startId) {
            is SafeStore.ReadResult.Present ->
                if (startId.value > 0L) {
                    importedPending = StartMarker(
                        startId.value,
                        (startMs as? SafeStore.ReadResult.Present)?.value ?: 0L
                    )
                } else startMalformed = true
            // Key present but unreadable (wrong type / storage fault on the specific key).
            else -> if (SafeStore.contains(context, KEY_START_ID)) startMalformed = true
        }
        val interruptNoted =
            (SafeStore.readLongValue(context, KEY_INTERRUPT_NOTED) as? SafeStore.ReadResult.Present)
                ?.value?.takeIf { it > 0L } ?: 0L
        // Ordering seed: adopt the legacy boot/seq mirrors when readable and sane; a corrupt
        // or missing seed is rebuilt from the ordering floor (see [allocate]).
        val legacyBoot = (SafeStore.readLongValue(context, KEY_BOOT) as? SafeStore.ReadResult.Present)
            ?.value?.takeIf { it > 0L } ?: 0L
        val legacySeq = (SafeStore.readLongValue(context, KEY_SEQ) as? SafeStore.ReadResult.Present)
            ?.value?.takeIf { it >= 0L } ?: 0L
        // Delivery watermarks: posted / alert-intent / delivery triple, validated.
        val alertState = (SafeStore.readLongValue(context, KEY_ALERT_STATE_ID) as? SafeStore.ReadResult.Present)
            ?.value?.takeIf { it >= 0L } ?: 0L
        val alertPosted = (SafeStore.readLongValue(context, KEY_ALERT_POSTED_ID) as? SafeStore.ReadResult.Present)
            ?.value?.takeIf { it >= 0L } ?: 0L
        val deliveryId = (SafeStore.readLongValue(context, KEY_DELIVERY_ID) as? SafeStore.ReadResult.Present)
            ?.value?.takeIf { it >= 0L } ?: 0L
        val deliveryAttempts = (SafeStore.readLongValue(context, KEY_DELIVERY_ATTEMPTS) as? SafeStore.ReadResult.Present)
            ?.value?.toInt()?.takeIf { it >= 0 } ?: 0
        val deliveryState = when (val ds = SafeStore.getString(context, KEY_DELIVERY_STATE)) {
            "" -> DeliveryState.NONE
            else -> runCatching { DeliveryState.valueOf(ds) }.getOrDefault(DeliveryState.NONE)
        }
        val count = when (countRaw) {
            is SafeStore.ReadResult.Present ->
                countRaw.value.toIntOrNull()?.takeIf { it >= 0 }?.let { Count.Value(it) }
                    ?: Count.Malformed(countRaw.value)
            SafeStore.ReadResult.Absent -> Count.Absent
            else -> Count.Unknown
        }
        val explicitLegacy = (legacyRaw as? SafeStore.ReadResult.Present)?.value?.toIntOrNull()
        val countKnown = (count as? Count.Value)?.n
        val doneId = (SafeStore.readLongValue(context, KEY_DONE_ID) as? SafeStore.ReadResult.Present)?.value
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
            alertState, alertPosted, deliveryId,
            if (legacyBoot > 0L) legacyBoot * BOOT_SPAN + legacySeq else 0L
        )
        var state = Snap(
            boot = legacyBoot,
            seq = legacySeq,
            lastId = importedFloor,
            count = liveCount,
            countEver = priorEvidence,
            legacy = legacy,
            legacyKnown = legacyKnown,
            schema = 1,
            pending = importedPending,
            reserved = if (importedPending != null && importedPending.id > interruptNoted) {
                setOf(importedPending.id)      // r57-A (D2): an already-acknowledged id is retired
            } else emptySet(),
            startMalformed = startMalformed,
            finLegacy = finLegacy,
            dedupKnown = dedupKnown,
            history = history,
            historyKnown = historyKnown,
            interruptNoted = interruptNoted,
            lastRunMs = lastRun,
            creditId = creditId,
            alertState = alertState,
            alertPosted = alertPosted,
            delivery = Delivery(deliveryId, deliveryState, deliveryAttempts)
        )
        if (doneId != null && doneId > 0L) {
            val ms = (SafeStore.readLongValue(context, KEY_DONE_MS) as? SafeStore.ReadResult.Present)?.value ?: 0L
            if (ms <= 0L) return Load.Ok(state.copy(doneMalformed = true))
            state = state.copy(
                // r57-A (D3): a recorded completion IS a run — the stamp proves it, so the store
                // cannot present itself as "never ran" next to the record.
                lastRunMs = maxOf(state.lastRunMs, ms),
                completed = Completion(
                    id = doneId, completedMs = ms,
                    source = SafeStore.getString(context, KEY_DONE_SOURCE),
                    kind = SafeStore.getString(context, KEY_DONE_KIND),
                    action = SafeStore.getString(context, KEY_DONE_ACTION),
                    title = SafeStore.getString(context, KEY_DONE_TITLE),
                    body = SafeStore.getString(context, KEY_DONE_BODY),
                    line = SafeStore.getString(context, KEY_DONE_LINE),
                    healthClass = runCatching {
                        HealthClass.valueOf(SafeStore.getString(context, KEY_DONE_CLASS))
                    }.getOrDefault(HealthClass.WARNING),
                    credited = SafeStore.getBoolean(context, KEY_DONE_CREDIT)
                )
            )
        }
        return Load.Ok(state)
    }

    /* ------------------------------------------------------------------ codec */

    private fun encode(s: Snap): String = buildString {
        append(MAGIC).append('\n')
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
        // r57-B: the fin map no longer rides the blob — its permanent evidence lives in the
        // fixed shard keys, staged per-changed-shard by [commit] (one-time migration out of
        // pre-shard `fin=` lines happens on the first commit after such a decode).
        if (s.finLegacy.isNotEmpty()) {
            append("finL=").append(s.finLegacy.sorted().joinToString(",")).append('\n')
        }
        if (s.reserved.isNotEmpty()) {
            append("res=").append(s.reserved.sorted().joinToString(",")).append('\n')
        }
        s.pending?.let { append("pending=").append(it.id).append(':').append(it.startedMs).append('\n') }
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
            append("alertState=").append(s.alertState).append('\n')
        }
        if (s.doneMalformed) append("doneMalformed=1\n")
        append("history=").append(s.history.joinToString("\u0003") { esc(it) }).append('\n')
        if (!s.historyKnown) append("historyKnown=0\n")
        append("noted=").append(s.interruptNoted).append('\n')
        append("alertPosted=").append(s.alertPosted).append('\n')
        append("delivery=").append(s.delivery.id).append(':')
            .append(s.delivery.state.name).append(':').append(s.delivery.attempts).append('\n')
        s.lastHealth?.let { append("health=").append(it.name).append('\n') }
        append("lastRunMs=").append(s.lastRunMs).append('\n')
        append("creditId=").append(s.creditId).append('\n')
        append("logMono=").append(s.lastLogMono).append('\n')
        if (s.streakBreak) append("streakBreak=1\n")
    }

    /**
     * r57-A (D5): STRICT decode of the versioned record. A field that is mandatory in a real
     * encoded record must be present and well-formed, keys are unique, flags are validated,
     * the completion and delivery groups are consistent, and the history encoding is checked.
     * Anything else is [Load.Invalid] — the caller rejects without rewriting or crediting, so
     * a deleted or malformed field can never re-credit a pass (missing fin), reset the total
     * (missing count), resurrect credit from separator-only history or a broken historyKnown
     * flag, re-dispatch an alert (missing alertPosted/delivery), or dispatch an empty alert
     * (a completion record without its title/body).
     */
    private fun decode(raw: String): Load {
        val lines = raw.split('\n')
        if (lines.firstOrNull() != MAGIC) return Load.Invalid("schema")
        val f = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val i = line.indexOf('=')
            if (i <= 0) return Load.Invalid("line")
            val key = line.substring(0, i)
            if (f.containsKey(key)) return Load.Invalid("duplicate key $key")
            f[key] = line.substring(i + 1)
        }
        // ---- ordering + provenance (all mandatory in a real encoded record)
        val boot = f["boot"]?.toLongOrNull() ?: return Load.Invalid("boot")
        val seq = f["seq"]?.toLongOrNull() ?: return Load.Invalid("seq")
        val last = f["last"]?.toLongOrNull() ?: return Load.Invalid("ordering")
        val schema = f["schema"]?.toIntOrNull() ?: return Load.Invalid("schema")
        val legacy = when (val v = f["legacy"]) {
            null -> return Load.Invalid("legacy")
            "" -> null
            else -> v.toIntOrNull()?.takeIf { it >= 0 } ?: return Load.Invalid("legacy")
        }
        val legacyKnown = when (f["legacyKnown"]) {
            "1" -> true
            "0" -> false
            else -> return Load.Invalid("legacyKnown")
        }
        val dedupFlag = when (f["dedup"]) {
            "1" -> true
            "0" -> false
            else -> return Load.Invalid("dedup")
        }

        // ---- credit
        var dedupKnown = dedupFlag
        val count = when (val c = f["count"] ?: return Load.Invalid("count")) {
            "" -> Count.Absent
            "?" -> Count.Unknown
            else -> when {
                c.startsWith("!") -> Count.Malformed(unesc(c.substring(1)))
                else -> c.toIntOrNull()?.takeIf { it >= 0 }?.let { Count.Value(it) }
                    ?: return Load.Invalid("count")
            }
        }
        val countEver = when (f["countEver"]) {
            "1" -> true
            "0" -> false
            else -> return Load.Invalid("countEver")
        }

        // ---- finalized identity
        // r57-B: an inline `fin=` line is OPTIONAL now — the evidence lives in the fixed
        // shards ([withFinShards]); a pre-shard record still carries the line and its
        // entries are honored (and migrated out by the next committed transaction).
        val fin = LinkedHashMap<Long, String>()
        val finLegacy = LinkedHashSet<Long>()
        val blobCarriedFin = f.containsKey("fin")
        if (blobCarriedFin) {
            for (part in f["fin"]!!.split(',')) {
                if (part.isEmpty()) continue
                val i = part.indexOf(':')
                val id = if (i > 0) part.substring(0, i).toLongOrNull() else null
                val digest = if (i > 0) part.substring(i + 1) else null
                when {
                    id == null || id <= 0L || digest == null -> dedupKnown = false
                    // r57-A (D6): a legacy EMPTY digest is known-finalized evidence with an
                    // unknowable payload — it never blocks allocation and never conflicts.
                    digest.isEmpty() -> finLegacy.add(id)
                    else -> fin[id] = digest
                }
            }
        }
        for (part in (f["finL"] ?: "").split(',')) {
            if (part.isEmpty()) continue
            val id = part.toLongOrNull()
            if (id == null || id <= 0L) dedupKnown = false else finLegacy.add(id)
        }
        // Outstanding reservations (RC3): ids whose START was durably confirmed.
        val reserved = LinkedHashSet<Long>()
        for (part in (f["res"] ?: "").split(',')) {
            if (part.isEmpty()) continue
            val id = part.toLongOrNull()
            if (id == null || id <= 0L) dedupKnown = false else reserved.add(id)
        }
        val interruptNoted = f["noted"]?.toLongOrNull() ?: return Load.Invalid("noted")
        val pending = f["pending"]?.let { p ->
            val i = p.indexOf(':')
            val id = if (i > 0) p.substring(0, i).toLongOrNull() else null
            val ms = if (i > 0) p.substring(i + 1).toLongOrNull() ?: 0L else 0L
            id?.takeIf { it > 0L }?.let { StartMarker(it, ms) }
        }
        // A present START marker is itself durable reservation evidence for its own id — but
        // r57-A (D2): only an UNACKNOWLEDGED one. A marker whose id was already retired as an
        // interruption is historical evidence, not an active reservation.
        pending?.let { if (it.id > interruptNoted) reserved.add(it.id) }
        val startMalformed = when (f["startMalformed"]) {
            null -> false
            "1" -> true
            "0" -> false
            else -> return Load.Invalid("startMalformed")
        } || (f["pending"] != null && pending == null)

        // ---- completion group (consistent: the record stands or falls as a whole)
        val doneId = f["doneId"]?.toLongOrNull()
        var doneMalformed = when (f["doneMalformed"]) {
            null -> false
            "1" -> true
            "0" -> false
            else -> return Load.Invalid("doneMalformed")
        }
        val completed = if (doneId != null && doneId > 0L) {
            val ms = f["doneMs"]?.toLongOrNull()
            if (ms == null || ms <= 0L) {
                doneMalformed = true
                null
            } else {
                // r57-A (D5): the alert text is part of the record — a completion whose
                // title/body fields were lost must not be dispatched as an empty alert.
                val doneGroupKeys = listOf("doneSource", "doneKind", "doneAction", "doneTitle",
                    "doneBody", "doneLine", "doneClass", "doneCredit", "alertState")
                if (doneGroupKeys.any { f[it] == null }) return Load.Invalid("done group")
                val healthClass = runCatching { HealthClass.valueOf(f["doneClass"]!!) }
                    .getOrNull() ?: return Load.Invalid("doneClass")
                val kind = runCatching { Reporter.Kind.valueOf(f["doneKind"]!!) }
                    .getOrNull() ?: return Load.Invalid("doneKind")
                val action = runCatching { Reporter.Action.valueOf(f["doneAction"]!!) }
                    .getOrNull() ?: return Load.Invalid("doneAction")
                val credited = when (f["doneCredit"]) {
                    "1" -> true
                    "0" -> false
                    else -> return Load.Invalid("done group")
                }
                Completion(
                    id = doneId, completedMs = ms,
                    source = unesc(f["doneSource"]!!),
                    kind = kind.name,
                    action = action.name,
                    title = unesc(f["doneTitle"]!!),
                    body = unesc(f["doneBody"]!!),
                    line = unesc(f["doneLine"]!!),
                    healthClass = healthClass,
                    credited = credited
                )
            }
        } else {
            if (listOf("doneMs", "doneSource", "doneKind", "doneAction", "doneTitle", "doneBody",
                    "doneLine", "doneClass", "doneCredit").any { f.containsKey(it) }) {
                return Load.Invalid("done group")          // group members without a record
            }
            null
        }

        // ---- history (mandatory, validly encoded; known-broken never credits)
        val historyField = f["history"] ?: return Load.Invalid("history")
        val historyKnown = when (f["historyKnown"]) {
            null, "1" -> true
            "0" -> false
            else -> return Load.Invalid("historyKnown")
        }
        for (entry in historyField.split('\u0003')) {
            if (entry.isEmpty()) continue
            var i = 0
            while (i < entry.length) {
                if (entry[i] == '%') {
                    if (i + 2 >= entry.length || entry.substring(i, i + 3) !in
                        listOf("%25", "%0A", "%0D", "%01", "%03", "%3D")) {
                        return Load.Invalid("history encoding")
                    }
                    i += 3
                } else i++
            }
        }
        val history = historyField.split('\u0003').filter { it.isNotEmpty() }.map(::unesc)
        // Separator-only garbage decodes to nothing: the ring is INCOMPLETE, not empty.
        val historyIncomplete = historyKnown && history.isEmpty() && historyField.isNotEmpty()

        // ---- delivery group (mandatory; a lost watermark must not re-dispatch)
        val deliveryField = f["delivery"] ?: return Load.Invalid("delivery")
        val di = deliveryField.indexOf(':')
        if (di <= 0) return Load.Invalid("delivery")
        val deliveryId = deliveryField.substring(0, di).toLongOrNull() ?: return Load.Invalid("delivery")
        if (deliveryId < 0L) return Load.Invalid("delivery")
        val deliveryRest = deliveryField.substring(di + 1)
        val dj = deliveryRest.indexOf(':')
        if (dj < 0) return Load.Invalid("delivery")
        val deliveryState = runCatching { DeliveryState.valueOf(deliveryRest.substring(0, dj)) }
            .getOrNull() ?: return Load.Invalid("delivery state")
        val deliveryAttempts = deliveryRest.substring(dj + 1).toIntOrNull()
            ?.takeIf { it >= 0 } ?: return Load.Invalid("delivery attempts")
        val alertPosted = f["alertPosted"]?.toLongOrNull() ?: return Load.Invalid("alertPosted")
        val alertState = f["alertState"]?.toLongOrNull() ?: 0L
        val lastRunMs = f["lastRunMs"]?.toLongOrNull() ?: return Load.Invalid("lastRunMs")
        val creditId = f["creditId"]?.toLongOrNull() ?: return Load.Invalid("creditId")
        val logMono = f["logMono"]?.toLongOrNull() ?: return Load.Invalid("logMono")
        val lastHealth = f["health"]?.let {
            runCatching { HealthClass.valueOf(it) }.getOrNull() ?: return Load.Invalid("health")
        }
        val streakBreak = when (f["streakBreak"]) {
            null -> false
            "1" -> true
            "0" -> false
            else -> return Load.Invalid("streakBreak")
        }
        return Load.Ok(
            Snap(
                boot = boot,
                seq = seq,
                lastId = last,
                schema = schema,
                legacy = legacy,
                legacyKnown = legacyKnown,
                count = count,
                countEver = countEver,
                pending = pending,
                startMalformed = startMalformed,
                completed = completed,
                doneMalformed = doneMalformed,
                fin = fin,
                finLegacy = finLegacy,
                dedupKnown = dedupKnown,
                reserved = reserved,
                history = history,
                historyKnown = historyKnown && !historyIncomplete,
                interruptNoted = interruptNoted,
                alertState = alertState,
                alertPosted = alertPosted,
                delivery = Delivery(deliveryId, deliveryState, deliveryAttempts),
                lastHealth = lastHealth,
                lastLogMono = logMono,
                streakBreak = streakBreak,
                lastRunMs = if (lastRunMs > 0L) lastRunMs else completed?.completedMs ?: 0L,
                creditId = creditId
            ),
            base = raw,
            blobCarriedFin = blobCarriedFin
        )
    }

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
