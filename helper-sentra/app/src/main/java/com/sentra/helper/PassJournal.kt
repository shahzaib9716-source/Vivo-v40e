package com.sentra.helper

import android.content.Context
import android.util.Log
import androidx.core.content.edit

/**
 * P0-04: the durable pass journal.
 *
 * A pass is more than a verdict. It needs an identity that survives a retrigger, an explicit
 * START that is distinguishable from its completion, and a single atomic commit that makes the
 * outcome, the completion stamp, the counter credit and the history line durable together.
 *
 * Storage layout (all in the one `sentra_guard` file, so ONE editor commit is atomic):
 *  - `pass_boot` / `pass_seq` — the monotonic id source (a boot seed, bumped once per process,
 *    plus a per-boot sequence; never derived from the wall clock, so a clock rollback cannot
 *    reorder ids);
 *  - `pass_start_id` / `pass_start_ms` — the START marker, written before any side effect;
 *  - `pass_done_*` — the completion record (id, completion wall stamp, source, frozen text and
 *    alert state). Different keys, same commit: a start without a completion is an interruption;
 *  - `pass_alert_state_id` / `pass_alert_posted_id` — the intended vs. actually posted alert, so
 *    a crash between persistence and posting is recoverable and an older completion cannot
 *    relabel a newer alert;
 *  - `pass_last_health` / `pass_last_log_mono` — the consecutive-health class and the monotonic
 *    instant of the last persisted line, for transition-aware throttling.
 *
 * Credit is idempotent by pass id: the completion record carries the credited id, and a second
 * finalization of the same (or an older) id can never increment again — no matter what the
 * visible ring log did in the meantime.
 */
object PassJournal {

    private const val TAG = "SentraJournal"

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
    internal const val KEY_LAST_HEALTH = "pass_last_health"
    internal const val KEY_LAST_LOG_MONO = "pass_last_log_mono"
    internal const val KEY_LEGACY_COUNT = "legacy_fix_count"
    internal const val KEY_COUNT_SCHEMA = "count_schema"
    internal const val KEY_CREDIT_IDS = "pass_credit_ids"

    /** How many recently credited pass ids are remembered for idempotent credit. */
    private const val MAX_CREDIT_IDS = 32

    /** Sequence room per boot. Far above any plausible number of passes in one process. */
    private const val BOOT_SPAN = 1_000_000L

    /** Consecutive-equivalent healthy passes are only re-recorded after this much elapsed time. */
    const val OK_LOG_THROTTLE_MS = 60_000L

    /** Health classes of a pass, for transition-aware throttling. */
    enum class HealthClass { HEALTHY, WARNING, UNKNOWN }

    data class StartMarker(val id: Long, val startedMs: Long)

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

    /* ------------------------------------------------------------------ pass identity */

    private val seqLock = Any()

    @Volatile private var bootSeed: Long? = null
    private var seq = 0L

    /** The pass currently executing in THIS process (0 = none). */
    @Volatile var inFlightId: Long = 0L
        private set

    fun markInFlight(id: Long) { inFlightId = id }
    fun clearInFlight(id: Long) { if (inFlightId == id) inFlightId = 0L }

    /** Test seam: forget the in-process seed so a "restart" can be simulated. */
    fun resetIdentityForTests() {
        synchronized(seqLock) {
            bootSeed = null
            seq = 0L
        }
        inFlightId = 0L
    }

    /**
     * Next stable, monotonic pass id. The boot seed is bumped once per process and persisted; a
     * wall-clock rollback has no influence at all. When storage refuses the seed we stay
     * monotonic in memory and lean on the completion record's id for de-duplication.
     */
    fun nextId(context: Context): Long = synchronized(seqLock) {
        var seed = bootSeed
        if (seed == null) {
            val persistedBoot = readLongOr(context, KEY_BOOT, 0L)
            val lastDone = readLongOr(context, KEY_DONE_ID, 0L)
            seed = maxOf(persistedBoot + 1L, lastDone / BOOT_SPAN + 1L, 1L)
            bootSeed = seed
            seq = readLongOr(context, KEY_SEQ, 0L).mod(BOOT_SPAN)
            writeLongs(context, KEY_BOOT to seed)
        }
        seq += 1
        val id = seed * BOOT_SPAN + seq
        writeLongs(context, KEY_SEQ to seq)
        id
    }

    private fun readLongOr(context: Context, key: String, fallback: Long): Long =
        when (val r = SafeStore.readLongValue(context, key)) {
            is SafeStore.ReadResult.Present -> r.value
            else -> fallback
        }

    private fun writeLongs(context: Context, vararg entries: Pair<String, Long>): Boolean = try {
        val prefs = SafeStore.prefs(context) ?: return false
        prefs.edit(commit = true) { for ((k, v) in entries) putLong(k, v) }
        true
    } catch (t: Throwable) {
        Log.w(TAG, "id persist failed", t)
        false
    }

    /* ------------------------------------------------------------------ start marker */

    /** Persist the START before any side effect. False = not durable (pass still proceeds). */
    fun begin(context: Context, id: Long, startedMs: Long): Boolean = try {
        val editor = SafeStore.prefs(context)?.edit() ?: return false
        editor.putLong(KEY_START_ID, id)
        editor.putLong(KEY_START_MS, startedMs)
        val saved = editor.commit()
        if (!saved) Log.w(TAG, "start marker commit rejected")
        saved
    } catch (t: Throwable) {
        Log.w(TAG, "start marker failed", t)
        false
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
        val log: Boolean
    )

    sealed class FinishResult {
        data class Saved(val credited: Boolean, val count: Int?) : FinishResult()
        data class Duplicate(val completion: Completion) : FinishResult()
        data class Unsaved(val reason: String) : FinishResult()
    }

    /**
     * Atomically finalize one pass. Everything that must stand or fall together — outcome,
     * completion stamp, history line, counter credit, credited-id — rides ONE editor commit,
     * and a read-back confirms it. A rejected commit is reported as [FinishResult.Unsaved] and
     * never credited.
     */
    fun finish(context: Context, req: Finish): FinishResult {
        val prior = readCompletion(context)
        if (prior is Read.Present && prior.value.id == req.id) {
            return FinishResult.Duplicate(prior.value)
        }
        val newer = prior as? Read.Present
        // An OLDER pass finalizing late is still a real pass: it is credited and logged, but it
        // must not overwrite the newer completion or relabel the newer alert state.
        val isNewest = newer == null || req.id > newer.value.id

        val historyRead = SafeStore.readStringValue(context, EventLog.KEY)
        val priorHistory = (historyRead as? SafeStore.ReadResult.Present)
            ?.let { RingLog.decode(it.value) } ?: emptyList()
        val historySaved = historyRead != SafeStore.ReadResult.Unreadable
        val nextHistory = if (historySaved && req.log) {
            RingLog.append(priorHistory, req.line)
        } else null

        val credit = planCredit(context, req.id, req.creditEligible)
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

        try {
            val editor = SafeStore.prefs(context)?.edit()
                ?: return FinishResult.Unsaved("storage unavailable")
            if (isNewest) {
                editor.putLong(KEY_DONE_ID, completion.id)
                editor.putLong(KEY_DONE_MS, completion.completedMs)
                editor.putString(KEY_DONE_SOURCE, completion.source)
                editor.putString(KEY_DONE_KIND, completion.kind)
                editor.putString(KEY_DONE_ACTION, completion.action)
                editor.putString(KEY_DONE_TITLE, completion.title)
                editor.putString(KEY_DONE_BODY, completion.body)
                editor.putString(KEY_DONE_LINE, completion.line)
                editor.putString(KEY_DONE_CLASS, completion.healthClass.name)
                editor.putBoolean(KEY_DONE_CREDIT, completion.credited)
                // The completion stamp lives in the legacy key too: it is what a pre-audit
                // reader (and the dashboard fallback) understands, and it is the COMPLETION,
                // never the start.
                editor.putLong(EventLog.KEY_LAST, completion.completedMs)
                editor.putString(KEY_LAST_HEALTH, req.healthClass.name)
                editor.putLong(KEY_LAST_LOG_MONO, Monotonic.now())
                editor.putLong(KEY_ALERT_STATE_ID, completion.id)
                editor.remove(KEY_START_ID)
                editor.remove(KEY_START_MS)
            }
            if (nextHistory != null) editor.putString(EventLog.KEY, RingLog.encode(nextHistory))
            credit.next?.let {
                editor.putString(EventLog.KEY_FIX_COUNT, it.toString())
                editor.putLong(EventLog.KEY_CREDIT_ID, completion.id)
            }
            credit.creditedIds?.let { editor.putString(KEY_CREDIT_IDS, it) }
            credit.migration?.let { legacy ->
                editor.putString(KEY_LEGACY_COUNT, legacy.toString())
                editor.putString(KEY_COUNT_SCHEMA, "1")
            }
            if (!editor.commit()) {
                Log.w(TAG, "pass commit rejected — result not saved")
                return FinishResult.Unsaved("commit rejected")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "pass commit failed — result not saved", t)
            return FinishResult.Unsaved(t.javaClass.simpleName)
        }

        // Durability acknowledgment: the record must read back before anything is published.
        val check = readCompletion(context)
        if (check !is Read.Present || (isNewest && check.value.id != req.id)) {
            Log.w(TAG, "pass commit not visible on read-back — result not saved")
            return FinishResult.Unsaved("read-back mismatch")
        }
        return FinishResult.Saved(completion.credited, credit.next)
    }

    private class Credit(val next: Int?, val migration: Int?, val creditedIds: String? = null) {
        val eligible: Boolean get() = next != null
    }

    /**
     * Counter plan. A corrupt/out-of-range/unreadable total is NEVER reset: the pass is saved
     * without credit. A pre-audit total is copied to a separate legacy key (provenance cannot
     * satisfy the new rule) and stays counted, never re-verified.
     *
     * Credit de-duplication is per PASS ID (the last few are kept), not a high-water mark: an
     * older pass finalizing after a newer one has still earned its own single increment.
     */
    private fun planCredit(context: Context, passId: Long, eligible: Boolean): Credit {
        val credited = readCreditedIds(context)
        val alreadyCredited = passId in credited
        val read = SafeStore.readStringValue(context, EventLog.KEY_FIX_COUNT)
        val needMigration = !SafeStore.contains(context, KEY_COUNT_SCHEMA) &&
            !SafeStore.contains(context, KEY_LEGACY_COUNT)
        val use = eligible && !alreadyCredited
        val nextIds = if (use) {
            (credited + passId).sortedDescending().take(MAX_CREDIT_IDS).joinToString(",")
        } else null
        when (read) {
            is SafeStore.ReadResult.Present -> {
                val value = read.value.toIntOrNull()
                if (value == null || value < 0) return Credit(null, null)
                val legacy = if (needMigration) value else null
                if (!use) return Credit(null, legacy)
                if (value == Int.MAX_VALUE) return Credit(Int.MAX_VALUE, legacy, nextIds)
                return Credit(value + 1, legacy, nextIds)
            }
            SafeStore.ReadResult.Absent ->
                return if (use) Credit(1, null, nextIds)
                else Credit(null, if (needMigration) 0 else null)
            else -> return Credit(null, null)
        }
    }

    private fun readCreditedIds(context: Context): List<Long> =
        (SafeStore.readStringValue(context, KEY_CREDIT_IDS) as? SafeStore.ReadResult.Present)
            ?.value?.split(',')?.mapNotNull { it.trim().toLongOrNull() } ?: emptyList()

    /* ------------------------------------------------------------------ reads */

    sealed class Read<out T> {
        data class Present<T>(val value: T) : Read<T>()
        object Absent : Read<Nothing>()
        object Invalid : Read<Nothing>()
        object Unreadable : Read<Nothing>()
    }

    fun readCompletion(context: Context): Read<Completion> {
        try {
            val p = SafeStore.prefs(context) ?: return Read.Unreadable
            if (!p.contains(KEY_DONE_ID)) return Read.Absent
            val id = p.getLong(KEY_DONE_ID, 0L).takeIf { it > 0L } ?: return Read.Invalid
            val ms = p.getLong(KEY_DONE_MS, 0L).takeIf { it > 0L } ?: return Read.Invalid
            val cls = runCatching { HealthClass.valueOf(p.getString(KEY_DONE_CLASS, "") ?: "") }
                .getOrDefault(HealthClass.WARNING)
            return Read.Present(
                Completion(
                    id = id,
                    completedMs = ms,
                    source = p.getString(KEY_DONE_SOURCE, "") ?: "",
                    kind = p.getString(KEY_DONE_KIND, "") ?: "",
                    action = p.getString(KEY_DONE_ACTION, "") ?: "",
                    title = p.getString(KEY_DONE_TITLE, "") ?: "",
                    body = p.getString(KEY_DONE_BODY, "") ?: "",
                    line = p.getString(KEY_DONE_LINE, "") ?: "",
                    healthClass = cls,
                    credited = p.getBoolean(KEY_DONE_CREDIT, false)
                )
            )
        } catch (cce: ClassCastException) {
            return Read.Invalid
        } catch (t: Throwable) {
            return Read.Unreadable
        }
    }

    fun readStart(context: Context): Read<StartMarker> {
        try {
            val p = SafeStore.prefs(context) ?: return Read.Unreadable
            if (!p.contains(KEY_START_ID)) return Read.Absent
            val id = p.getLong(KEY_START_ID, 0L).takeIf { it > 0L } ?: return Read.Invalid
            val ms = p.getLong(KEY_START_MS, 0L)
            return Read.Present(StartMarker(id, ms))
        } catch (cce: ClassCastException) {
            return Read.Invalid
        } catch (t: Throwable) {
            return Read.Unreadable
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
        val legacyInvalid: Boolean
    )

    /** ONE dashboard read of the journal; never re-probes. */
    fun state(context: Context): State {
        val done = readCompletion(context)
        val start = readStart(context)
        val doneState = when (done) {
            is Read.Present -> EventLog.FieldState.PRESENT
            Read.Absent -> EventLog.FieldState.ABSENT
            Read.Invalid -> EventLog.FieldState.INVALID
            Read.Unreadable -> EventLog.FieldState.UNREADABLE
        }
        val startState = when (start) {
            is Read.Present -> EventLog.FieldState.PRESENT
            Read.Absent -> EventLog.FieldState.ABSENT
            Read.Invalid -> EventLog.FieldState.INVALID
            Read.Unreadable -> EventLog.FieldState.UNREADABLE
        }
        val completed = (done as? Read.Present)?.value
        val marker = (start as? Read.Present)?.value
        val inFlight = inFlightId
        val interrupted = marker != null &&
            (completed == null || marker.id > completed.id) &&
            marker.id != inFlight
        val legacy = when (val r = SafeStore.readStringValue(context, KEY_LEGACY_COUNT)) {
            is SafeStore.ReadResult.Present -> r.value.toIntOrNull()?.takeIf { it > 0 }
            else -> null
        }
        val legacyInvalid = SafeStore.readStringValue(context, KEY_LEGACY_COUNT) is SafeStore.ReadResult.Present &&
            legacy == null
        return State(completed, doneState, marker, startState, interrupted, inFlight > 0, legacy, legacyInvalid)
    }

    /* ------------------------------------------------------------------ throttling */

    /**
     * Record the line when the class CHANGED, when the pass is not quiet-healthy, or when the
     * healthy streak has run longer than the throttle. Elapsed time is monotonic; a reset
     * (reboot) reads as "long enough".
     */
    fun shouldLog(context: Context, cls: HealthClass): Boolean {
        if (cls != HealthClass.HEALTHY) return true
        val last = when (val r = SafeStore.readStringValue(context, KEY_LAST_HEALTH)) {
            is SafeStore.ReadResult.Present -> runCatching { HealthClass.valueOf(r.value) }.getOrNull()
            else -> null
        }
        if (last != HealthClass.HEALTHY) return true
        val lastMono = when (val r = SafeStore.readLongValue(context, KEY_LAST_LOG_MONO)) {
            is SafeStore.ReadResult.Present -> r.value
            else -> return true
        }
        val now = Monotonic.now()
        return now < lastMono || now - lastMono >= OK_LOG_THROTTLE_MS
    }

    /* ------------------------------------------------------------------ alert state */

    fun alertStateId(context: Context): Long = readLongOr(context, KEY_ALERT_STATE_ID, 0L)

    fun alertPostedId(context: Context): Long = readLongOr(context, KEY_ALERT_POSTED_ID, 0L)

    fun markPosted(context: Context, id: Long) {
        try {
            if (alertPostedId(context) > id) return
            val prefs = SafeStore.prefs(context) ?: return
            prefs.edit(commit = true) { putLong(KEY_ALERT_POSTED_ID, id) }
        } catch (t: Throwable) {
            Log.w(TAG, "posted marker failed", t)
        }
    }

    /** Recovery: an intended alert that was never posted. */
    fun pendingAlert(context: Context): Completion? {
        val done = readCompletion(context)
        val c = (done as? Read.Present)?.value ?: return null
        return if (c.id > alertPostedId(context)) c else null
    }
}
