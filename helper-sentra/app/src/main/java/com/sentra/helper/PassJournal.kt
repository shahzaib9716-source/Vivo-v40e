package com.sentra.helper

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
 * Serialization: every mutation runs under a per-store lock, builds the next state as a COPY of
 * the confirmed one, commits ONE editor, and only swaps the confirmed state when the commit AND
 * its read-back succeeded. A rejected commit therefore leaves the confirmed state unchanged and
 * the result is [FinishResult.Rejected]; a lost read-back is [FinishResult.Indeterminate]. A
 * later read reconciles by pass id.
 */
object PassJournal {

    private const val TAG = "SentraJournal"

    /** The one authoritative key. */
    internal const val KEY_BLOB = "journal_v2"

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

    /** Every id ever finalized is kept; this only bounds a pathological store. */
    private const val MAX_FINALIZED = 4096

    /** Sequence room per boot. Far above any plausible number of passes in one process. */
    private const val BOOT_SPAN = 1_000_000L

    /** Consecutive-equivalent healthy passes are only re-recorded after this much elapsed time. */
    const val OK_LOG_THROTTLE_MS = 60_000L

    private const val MAGIC = "1"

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
        val completed: Completion? = null,
        val doneMalformed: Boolean = false,
        val fin: Map<Long, String> = emptyMap(),
        val dedupKnown: Boolean = true,
        val history: List<String> = emptyList(),
        val historyKnown: Boolean = true,
        val interruptNoted: Long = 0L,
        val alertState: Long = 0L,
        val alertPosted: Long = 0L,
        val delivery: Delivery = Delivery(),
        val lastHealth: HealthClass? = null,
        val lastLogMono: Long = 0L,
        /** Completion stamp as the legacy readers see it; survives a store with no record. */
        val lastRunMs: Long = 0L,
        val creditId: Long = 0L
    )

    private sealed class Load {
        data class Ok(val state: Snap) : Load()
        object Unreadable : Load()
        data class Invalid(val reason: String) : Load()
    }

    private class Store {
        val lock = Any()
        /** The CONFIRMED state. Only ever replaced after a committed, read-back transaction. */
        var confirmed: Load.Ok? = null
    }

    private val registry = IdentityHashMap<SharedPreferences, Store>()

    private fun store(context: Context): Store? {
        val prefs = SafeStore.prefs(context) ?: return null
        return synchronized(registry) { registry.getOrPut(prefs) { Store() } }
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
     */
    fun startPass(context: Context, startedMs: Long): StartResult {
        val store = store(context) ?: return StartResult.Refused("storage unavailable")
        synchronized(store.lock) {
            val st = when (val load = load(context, store)) {
                is Load.Ok -> load.state
                Load.Unreadable -> return StartResult.Refused("journal unreadable")
                is Load.Invalid -> return StartResult.Refused(load.reason)
            }
            val id = allocate(st) ?: return StartResult.Refused("ordering state unreadable")
            val next = reconcileInto(st, startedMs, nowMs())
                .copy(pending = StartMarker(id, startedMs))
            return when (commit(context, store, next)) {
                Commit.Saved -> StartResult.Started(id, startedMs).also { markInFlight(id) }

                Commit.Rejected -> StartResult.Refused("start not durable")
                is Commit.Indeterminate -> StartResult.Refused("start unconfirmed")
            }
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
     */
    private fun allocate(st: Snap): Long? {
        if (!st.dedupKnown) return null
        val floor = maxOf(st.lastId, st.pending?.id ?: 0L, st.completed?.id ?: 0L)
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
            val st = (load(context, store) as? Load.Ok)?.state ?: return false
            if (id <= 0L || id < st.lastId) return false
            if (st.fin.containsKey(id)) return false
            val next = reconcileInto(st, startedMs, nowMs()).copy(
                boot = id / BOOT_SPAN, seq = id % BOOT_SPAN, lastId = id,
                pending = StartMarker(id, startedMs)
            )
            return commit(context, store, next) == Commit.Saved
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

        data class Duplicate(val completion: Completion) : FinishResult()
        class NotStarted(val reason: String) : FinishResult()
        class Rejected(val reason: String) : FinishResult()

        /** The write may or may not have landed; the confirmed state did NOT advance. */
        class Indeterminate(val reason: String) : FinishResult()
        data class Conflict(val completion: Completion?) : FinishResult()
    }

    /**
     * Atomically finalize one pass: outcome, completion stamp, credit and history line ride ONE
     * commit of the whole journal. Nothing is credited or published without it.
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
            // A duplicate needs no START: the pass is already durable. Only an id that was never
            // finalized needs the START prerequisite.
            val digest = digestOf(req)
            val known = st.fin[req.id]
            if (known != null) {
                if (known != digest) {
                    val stored = st.completed?.takeIf { it.id == req.id }
                    return FinishResult.Conflict(stored)
                }
                // Byte-preserving no-op; only a leftover START of this same pass is repaired.
                if (pending != null && pending.id == req.id) {
                    val repaired = st.copy(pending = null)
                    if (commit(context, store, repaired) != Commit.Saved) {
                        return FinishResult.Indeterminate("duplicate not acknowledged")
                    }
                }
                return FinishResult.Duplicate(st.completed?.takeIf { it.id == req.id } ?: completionOf(req))
            }
            if (pending == null) {
                // No START left. Allow a genuine late finish whose START was superseded by a
                // NEWER completed pass; anything else was never confirmed as started.
                val superseded = st.completed != null && req.id < st.completed.id && req.id <= st.lastId
                if (!superseded) return FinishResult.NotStarted("no confirmed START")
            }
            // A newer START may already have superseded this id (22 finishing after 23 started):
            // accept it, but only the pass that owns the current START clears it.
            if (pending != null && req.id > pending.id) {
                return FinishResult.NotStarted("START belongs to #${pending.id}")
            }
            // Unreadable uniqueness evidence: the id may or may not have been finalized already.
            if (!st.dedupKnown) return FinishResult.Indeterminate("dedup evidence unreadable")
            // r54-b: unreadable HISTORY cannot hold a record. Crediting anyway produced a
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
            // two concurrent healthy passes cannot both pass the throttle.
            val doLog = req.log && (req.force || shouldLogState(st, req.healthClass))
            var next = st.copy(
                fin = trimFinalized(fin),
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
                lastLogMono = if (doLog) Monotonic.now() else st.lastLogMono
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
                    if (doLog) streakBroken = false
                    FinishResult.Saved(completion.credited, credit.next, credit.saturated)
                }
                Commit.Rejected -> FinishResult.Rejected("commit rejected")
                is Commit.Indeterminate -> FinishResult.Indeterminate(c.reason)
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

    private fun trimFinalized(fin: Map<Long, String>): Map<Long, String> {
        if (fin.size <= MAX_FINALIZED) return fin
        return fin.entries.sortedByDescending { it.key }.take(MAX_FINALIZED)
            .associateTo(LinkedHashMap()) { it.key to it.value }
    }

    private fun completionOf(req: Finish): Completion = Completion(
        id = req.id, completedMs = req.completedMs, source = req.source,
        kind = req.report.kind.name, action = req.report.action.name,
        title = req.report.title, body = req.report.body, line = req.line,
        healthClass = req.healthClass, credited = false
    )

    /** Deterministic digest of the fields that are persisted with the record. */
    private fun digestOf(req: Finish): String {
        val payload = listOf(
            req.completedMs, req.source, req.report.kind.name, req.report.action.name,
            req.report.title, req.report.body, req.line, req.healthClass.name
        ).joinToString("\u0002")
        var h = -0x340d631b7bdddcdbL
        for (ch in payload) {
            h = h xor ch.code.toLong()
            h *= 0x100000001b3L
        }
        return java.lang.Long.toHexString(h)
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
            return commit(context, store, next) == Commit.Saved
        }
    }

    private fun needsNotice(st: Snap): Boolean {
        val marker = st.pending ?: return false
        if (marker.id == inFlightId) return false
        if (marker.id <= (st.completed?.id ?: 0L)) return false
        return st.interruptNoted < marker.id
    }

    private fun notice(st: Snap, nowMs: Long): Snap {
        val marker = st.pending ?: return st
        if (!needsNotice(st)) return st
        val line = RingLog.line(
            nowMs, "startup",
            "INTERRUPTED — check started ${stampOrUnknown(marker.startedMs)} left no saved result"
        )
        return st.copy(
            history = if (st.historyKnown) RingLog.append(st.history, line) else st.history,
            interruptNoted = marker.id,
            // r54-b: an interruption ends the stable streak — the next healthy pass is
            // recorded even if it lands inside the throttle window.
            lastHealth = null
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

    /** Append lines bound to an existing record in one transaction (boot output on replay). */
    fun appendBound(context: Context, id: Long, lines: List<String>) {
        if (lines.isEmpty()) return
        val store = store(context) ?: return
        synchronized(store.lock) {
            val st = (load(context, store) as? Load.Ok)?.state ?: return
            if (!st.historyKnown) return
            var h = st.history
            for (l in lines) h = RingLog.append(h, l)
            commit(context, store, st.copy(history = h))
        }
    }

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
    private fun snapshotOf(context: Context): Snap? {
        val store = store(context) ?: return null
        synchronized(store.lock) {
            return (load(context, store) as? Load.Ok)?.state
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
     * r54-b: ONE immutable dashboard snapshot. The journal state AND the mirrored ring/count/
     * stamp are read inside the same lock, once, so a repaint can no longer pair pass 1's
     * completion with pass 2's stamp (the torn dashboard), and no field is re-probed later.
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
        val lastState: EventLog.FieldState
    ) {
        val freshInstall: Boolean
            get() = historyState == EventLog.FieldState.ABSENT &&
                countState == EventLog.FieldState.ABSENT && lastState == EventLog.FieldState.ABSENT
    }

    fun dashboard(context: Context): Dashboard {
        val store = store(context)
        // Pair of (journal load, mirrored ring/count/stamp) captured under ONE lock.
        val pair: Pair<Load, EventLog.Dashboard?> = if (store == null) {
            Load.Unreadable to null
        } else synchronized(store.lock) {
            // The ring/count/stamp reads happen INSIDE the journal lock: one point in time.
            load(context, store) to EventLog.snapshot(context)
        }
        val load = pair.first
        val st = (load as? Load.Ok)?.state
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
        val inFlight = inFlightId
        val interrupted = st != null && marker != null && marker.id != inFlight &&
            marker.id >= (st.completed?.id ?: 0L)
        val log = pair.second ?: EventLog.snapshot(context)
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
            history = log.history,
            historyState = log.historyState,
            fixCount = log.fixCount,
            countState = log.countState,
            lastRunMs = log.lastRunMs,
            lastState = log.lastState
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
     * healthy pass is recorded even if it falls inside the throttle window. In-memory by
     * design: the confirmed state did not advance for those passes.
     */
    @Volatile
    private var streakBroken = false

    fun breakStableStreak() {
        streakBroken = true
    }

    fun shouldLog(context: Context, cls: HealthClass): Boolean =
        shouldLogState(snapshotOf(context), cls)

    /** Throttle decision over a KNOWN state so two concurrent callers cannot both log. */
    private fun shouldLogState(st: Snap?, cls: HealthClass): Boolean {
        if (cls != HealthClass.HEALTHY) return true
        if (streakBroken) return true
        if (st == null) return true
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
            // id 0 = a pass that could not even be started: the attempt is still worth recording.
            if (id > 0L) {
                if (id <= st.alertPosted) return DeliveryClaim.Skip("already delivered")
                val newest = maxOf(st.delivery.id, st.alertState)
                if (newest > id) return DeliveryClaim.Skip("superseded by #$newest")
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
            }
        }
    }

    /** Record the outcome of the platform call that [beginDelivery] authorized. */
    fun completeDelivery(context: Context, id: Long, state: DeliveryState) {
        val store = store(context) ?: return
        synchronized(store.lock) {
            val st = (load(context, store) as? Load.Ok)?.state ?: return
            val attempts = if (st.delivery.id == id) st.delivery.attempts else 1
            val next = st.copy(
                delivery = Delivery(id, state, attempts),
                alertPosted = if (state == DeliveryState.ACCEPTED) maxOf(st.alertPosted, id) else st.alertPosted
            )
            commit(context, store, next)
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
    }

    private fun commit(context: Context, store: Store, next: Snap): Commit {
        val prefs = SafeStore.prefs(context) ?: return Commit.Indeterminate("storage unavailable")
        val encoded = encode(next)
        try {
            val e = prefs.edit()
            mirror(e, next, encoded)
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
        val back = when (val r = SafeStore.readStringValue(context, KEY_BLOB)) {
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
        store.confirmed = Load.Ok(next)
        return Commit.Saved
    }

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
        // The stamp pair is independent of the record: a pre-v2 store can carry one without the
        // other, and wiping it would fake "no pass ever ran".
        if (s.lastRunMs > 0L) e.putLong(EventLog.KEY_LAST, s.lastRunMs) else e.remove(EventLog.KEY_LAST)
        if (s.creditId > 0L) e.putLong(EventLog.KEY_CREDIT_ID, s.creditId) else e.remove(EventLog.KEY_CREDIT_ID)
        when (val n = s.count) {
            is Count.Value -> e.putString(EventLog.KEY_FIX_COUNT, n.n.toString())
            is Count.Malformed -> e.putString(EventLog.KEY_FIX_COUNT, n.raw)
            else -> e.remove(EventLog.KEY_FIX_COUNT)
        }
        if (s.historyKnown) e.putString(EventLog.KEY, RingLog.encode(s.history)) else e.remove(EventLog.KEY)
        if (s.legacy != null && s.legacy!! > 0) e.putString(KEY_LEGACY_COUNT, s.legacy.toString())
        else e.remove(KEY_LEGACY_COUNT)
        if (s.schema > 0) e.putString(KEY_COUNT_SCHEMA, s.schema.toString()) else e.remove(KEY_COUNT_SCHEMA)
        if (s.fin.isNotEmpty()) {
            e.putString(KEY_CREDIT_IDS, s.fin.keys.sortedDescending().take(32).joinToString(","))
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
     * corrupt blob stays Invalid (fail closed) until a transaction rewrites it.
     */
    private fun load(context: Context, store: Store): Load {
        store.confirmed?.let { return it }
        return when (val raw = SafeStore.readStringValue(context, KEY_BLOB)) {
            is SafeStore.ReadResult.Present -> when (val parsed = decode(raw.value)) {
                is Load.Ok -> parsed.also { store.confirmed = it }
                else -> parsed
            }
            SafeStore.ReadResult.Absent -> importLegacy(context)?.also { store.confirmed = it } ?: Load.Unreadable
            else -> Load.Unreadable
        }
    }

    /** First use on a pre-v2 store: adopt the old total once, atomically, with provenance. */
    private fun importLegacy(context: Context): Load.Ok? {
        val countRaw = SafeStore.readStringValue(context, EventLog.KEY_FIX_COUNT)
        if (countRaw == SafeStore.ReadResult.Unreadable) return null
        val legacyRaw = SafeStore.readStringValue(context, KEY_LEGACY_COUNT)
        val creditedIds = SafeStore.readStringValue(context, KEY_CREDIT_IDS)
        // The pre-v2 history is the only copy of previous passes: adopt it verbatim rather than
        // starting empty (an empty ring reads as "no passes ever ran").
        var historyKnown = true
        val historyRaw = SafeStore.readStringValue(context, EventLog.KEY)
        val history = when (historyRaw) {
            is SafeStore.ReadResult.Present -> RingLog.decode(historyRaw.value) ?: run {
                historyKnown = false
                emptyList()
            }
            SafeStore.ReadResult.Absent -> emptyList()
            else -> run {
                historyKnown = false
                emptyList()
            }
        }
        val lastRun = (SafeStore.readLongValue(context, EventLog.KEY_LAST) as? SafeStore.ReadResult.Present)?.value ?: 0L
        val creditId = (SafeStore.readLongValue(context, EventLog.KEY_CREDIT_ID) as? SafeStore.ReadResult.Present)?.value ?: 0L
        var dedupKnown = true
        val fin = LinkedHashMap<Long, String>()
        if (creditedIds is SafeStore.ReadResult.Present) {
            for (part in creditedIds.value.split(',')) {
                val id = part.trim().toLongOrNull()
                if (id == null || id <= 0L) dedupKnown = false else fin[id] = "";
            }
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
        val priorEvidence = count != Count.Absent || legacyRaw is SafeStore.ReadResult.Present
        // Fresh store: provenance is zero (runtime-proven), NOT "unknown"/legacy. Evidence that
        // exists but cannot be interpreted stays unknown and blocks any reset.
        val legacy = when {
            explicitLegacy != null -> explicitLegacy
            countKnown != null -> countKnown
            priorEvidence -> null
            else -> 0
        }
        val legacyKnown = legacy != null && count != Count.Unknown
        val doneId = (SafeStore.readLongValue(context, KEY_DONE_ID) as? SafeStore.ReadResult.Present)?.value
        val state = Snap(
            count = count,
            countEver = priorEvidence,
            legacy = legacy,
            legacyKnown = legacyKnown,
            schema = 1,
            fin = fin,
            dedupKnown = dedupKnown,
            history = history,
            historyKnown = historyKnown,
            lastRunMs = lastRun,
            creditId = creditId,
            alertState = (SafeStore.readLongValue(context, KEY_ALERT_STATE_ID) as? SafeStore.ReadResult.Present)?.value ?: 0L,
            alertPosted = (SafeStore.readLongValue(context, KEY_ALERT_POSTED_ID) as? SafeStore.ReadResult.Present)?.value ?: 0L,
            startMalformed = SafeStore.contains(context, KEY_START_ID) &&
                (SafeStore.readLongValue(context, KEY_START_ID) !is SafeStore.ReadResult.Present)
        )
        if (doneId != null && doneId > 0L) {
            val ms = (SafeStore.readLongValue(context, KEY_DONE_MS) as? SafeStore.ReadResult.Present)?.value ?: 0L
            if (ms <= 0L) return Load.Ok(state.copy(doneMalformed = true))
            return Load.Ok(
                state.copy(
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
        append("fin=").append(s.fin.entries.sortedByDescending { it.key }
            .joinToString(",") { "${it.key}:${it.value}" }).append('\n')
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
    }

    private fun decode(raw: String): Load {
        val lines = raw.split('\n')
        if (lines.firstOrNull() != MAGIC) return Load.Invalid("schema")
        val f = HashMap<String, String>()
        for (line in lines.drop(1)) {
            if (line.isEmpty()) continue
            val i = line.indexOf('=')
            if (i <= 0) return Load.Invalid("line")
            f[line.substring(0, i)] = line.substring(i + 1)
        }
        val boot = f["boot"]?.toLongOrNull()
        val seq = f["seq"]?.toLongOrNull()
        val last = f["last"]?.toLongOrNull() ?: return Load.Invalid("ordering")
        var dedupKnown = f["dedup"] != "0"
        val fin = LinkedHashMap<Long, String>()
        for (part in (f["fin"] ?: "").split(',')) {
            if (part.isEmpty()) continue
            val i = part.indexOf(':')
            val id = if (i > 0) part.substring(0, i).toLongOrNull() else null
            val digest = if (i > 0) part.substring(i + 1) else ""
            if (id == null || id <= 0L || digest.isEmpty()) {
                dedupKnown = false
            } else {
                fin[id] = digest
            }
        }
        val pending = f["pending"]?.let { p ->
            val i = p.indexOf(':')
            val id = if (i > 0) p.substring(0, i).toLongOrNull() else null
            val ms = if (i > 0) p.substring(i + 1).toLongOrNull() ?: 0L else 0L
            id?.takeIf { it > 0L }?.let { StartMarker(it, ms) }
        }
        val doneId = f["doneId"]?.toLongOrNull()
        var doneMalformed = false
        val completed = if (doneId != null && doneId > 0L) {
            val ms = f["doneMs"]?.toLongOrNull()
            if (ms == null || ms <= 0L) {
                doneMalformed = true
                null
            } else {
                Completion(
                    id = doneId, completedMs = ms,
                    source = unesc(f["doneSource"] ?: ""),
                    kind = unesc(f["doneKind"] ?: ""),
                    action = unesc(f["doneAction"] ?: ""),
                    title = unesc(f["doneTitle"] ?: ""),
                    body = unesc(f["doneBody"] ?: ""),
                    line = unesc(f["doneLine"] ?: ""),
                    healthClass = runCatching { HealthClass.valueOf(f["doneClass"] ?: "") }
                        .getOrDefault(HealthClass.WARNING),
                    credited = f["doneCredit"] == "1"
                )
            }
        } else null
        val count = when (val c = f["count"]) {
            null, "" -> Count.Absent
            "?" -> Count.Unknown
            else -> when {
                c.startsWith("!") -> Count.Malformed(unesc(c.substring(1)))
                else -> c.toIntOrNull()?.takeIf { it >= 0 }?.let { Count.Value(it) } ?: Count.Unknown
            }
        }
        val history = (f["history"] ?: "").split('\u0003').filter { it.isNotEmpty() }.map(::unesc)
        val delivery = f["delivery"]?.let { d ->
            val i = d.indexOf(':')
            if (i <= 0) Delivery() else {
                val id = d.substring(0, i).toLongOrNull() ?: 0L
                val rest = d.substring(i + 1)
                val j = rest.indexOf(':')
                val state = runCatching {
                    DeliveryState.valueOf(if (j >= 0) rest.substring(0, j) else rest)
                }.getOrDefault(DeliveryState.NONE)
                val attempts = (if (j >= 0) rest.substring(j + 1) else "").toIntOrNull() ?: 0
                Delivery(id, state, attempts)
            }
        } ?: Delivery()
        return Load.Ok(
            Snap(
                boot = boot ?: 0L,
                seq = seq ?: 0L,
                lastId = last,
                schema = f["schema"]?.toIntOrNull() ?: 0,
                legacy = f["legacy"]?.toIntOrNull(),
                legacyKnown = f["legacyKnown"] != "0",
                count = count,
                countEver = f["countEver"] == "1",
                pending = pending,
                startMalformed = f["startMalformed"] == "1" ||
                    (f["pending"] != null && pending == null),
                completed = completed,
                doneMalformed = doneMalformed || f["doneMalformed"] == "1",
                fin = fin,
                dedupKnown = dedupKnown,
                history = history,
                historyKnown = f["historyKnown"] != "0",
                interruptNoted = f["noted"]?.toLongOrNull() ?: 0L,
                alertState = f["alertState"]?.toLongOrNull() ?: 0L,
                alertPosted = f["alertPosted"]?.toLongOrNull() ?: 0L,
                delivery = delivery,
                lastHealth = runCatching { HealthClass.valueOf(f["health"] ?: "") }.getOrNull(),
                lastLogMono = f["logMono"]?.toLongOrNull() ?: 0L,
                lastRunMs = f["lastRunMs"]?.toLongOrNull() ?: completed?.completedMs ?: 0L,
                creditId = f["creditId"]?.toLongOrNull() ?: 0L
            )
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
