package com.sentra.helper

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.core.content.edit

/**
 * Every persistent preference of this app goes through here. Vivo's cleaner force-stops the
 * HELPER too, and a half-written prefs file / an I/O failure in the middle of enforcement must
 * never take the watchdog down with it — so *every* read/write is wrapped: the app degrades to
 * defaults instead of crashing the heartbeat.
 */
object SafeStore {

    private const val TAG = "SentraSafeStore"
    /** The shared legacy store: every pre-journal reader and unrelated writer lives here. */
    internal const val FILE = "sentra_guard"

    /**
     * r57-A (D1): the journal's ISOLATED persistence boundary. The journal blob used to share
     * [FILE] with unrelated writers; Android's SharedPreferences commit MEMORY first, so an
     * unrelated commit could flush a REJECTED journal blob to disk and a cold reload then
     * counted a completion the journal had refused. The journal now owns this file: only a
     * journal transaction can write (and only a successful one can persist) its blob.
     */
    internal const val JOURNAL_FILE = "sentra_journal"

    fun prefs(context: Context): SharedPreferences? = prefs(context, FILE)

    fun prefs(context: Context, file: String): SharedPreferences? = try {
        context.applicationContext.getSharedPreferences(file, Context.MODE_PRIVATE)
    } catch (t: Throwable) {
        Log.w(TAG, "prefs unavailable, running with defaults", t)
        null
    }

    fun getString(context: Context, key: String, fallback: String = ""): String = try {
        prefs(context)?.getString(key, fallback) ?: fallback
    } catch (t: Throwable) {
        Log.w(TAG, "get($key) failed", t)
        fallback
    }

    // ---------------------------------------------------------------- r47 structured reads
    //
    // The `\u0000MISSING` sentinel could not tell "never written" from "read failed", so a
    // transient failure looked like a fresh install and turned 17 into 1. These three cases are
    // now a first-class result: callers MUST branch on it instead of probing a sentinel and
    // then re-reading with a fallback getter.
    sealed class ReadResult<out T> {
        data class Present<T>(val value: T) : ReadResult<T>()
        /**
         * r49: the value was READABLE but cannot be interpreted (e.g. a legacy text timestamp
         * that is not numeric). Distinct from [Unreadable] — the storage is fine, the content
         * is not. Dashboard renders it as INVALID, never as 'storage unreadable'.
         */
        data class Malformed<T>(val raw: String) : ReadResult<T>()
        object Absent : ReadResult<Nothing>()
        object Unreadable : ReadResult<Nothing>()
    }

    /**
     * r61-C (H9): one immutable snapshot of raw preference values, decoded by stored type.
     * A present key may have a null raw value; it stays in the snapshot so decoding reports
     * Unreadable instead of collapsing to Absent.
     */
    internal class PrefSnapshot(private val values: Map<String, Any?>) {
        fun contains(key: String): Boolean = values.containsKey(key)
        fun string(key: String): ReadResult<String> = decode(key) { v ->
            when (v) {
                is String -> ReadResult.Present(v)
                else -> ReadResult.Unreadable
            }
        }
        fun long(key: String): ReadResult<Long> = decode(key) { v ->
            when (v) {
                is Long -> ReadResult.Present(v)
                is String -> v.toLongOrNull()?.let { ReadResult.Present(it) }
                    ?: ReadResult.Malformed(v)
                else -> ReadResult.Unreadable
            }
        }
        @Suppress("USELESS_ELVIS")
        fun int(key: String): ReadResult<Int> = decode(key) { v ->
            when (v) {
                is Int -> ReadResult.Present(v)
                is Long -> if (v in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
                    ReadResult.Present(v.toInt())
                } else ReadResult.Malformed(v.toString())
                is String -> {
                    val l = v.toLongOrNull()
                    when {
                        l == null -> ReadResult.Malformed(v)
                        l in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() ->
                            ReadResult.Present(l.toInt())
                        else -> ReadResult.Malformed(v)
                    }
                }
                else -> ReadResult.Unreadable
            }
        }
        fun boolean(key: String): ReadResult<Boolean> = decode(key) { v ->
            when (v) {
                is Boolean -> ReadResult.Present(v)
                is Int -> when (v) {
                    1 -> ReadResult.Present(true)
                    0 -> ReadResult.Present(false)
                    else -> ReadResult.Malformed(v.toString())
                }
                is Long -> when (v) {
                    1L -> ReadResult.Present(true)
                    0L -> ReadResult.Present(false)
                    else -> ReadResult.Malformed(v.toString())
                }
                is String -> when (v) {
                    "1", "true" -> ReadResult.Present(true)
                    "0", "false" -> ReadResult.Present(false)
                    else -> ReadResult.Malformed(v)
                }
                else -> ReadResult.Unreadable
            }
        }
        private fun <T> decode(key: String, onValue: (Any) -> ReadResult<T>): ReadResult<T> {
            if (!values.containsKey(key)) return ReadResult.Absent
            val v = values[key] ?: return ReadResult.Unreadable
            return try {
                onValue(v)
            } catch (_: Throwable) {
                ReadResult.Unreadable
            }
        }
    }

    internal fun readPrefSnapshot(context: Context, file: String): ReadResult<PrefSnapshot> = try {
        val p = prefs(context, file) ?: return ReadResult.Unreadable
        val raw = p.all
        val values = HashMap<String, Any?>(raw.size)
        for ((k, v) in raw) values[k] = v
        ReadResult.Present(PrefSnapshot(values))
    } catch (t: Throwable) {
        Log.w(TAG, "snapshot failed", t)
        ReadResult.Unreadable
    }

    /** Reads a String preference, distinguishing absent / present / unreadable. */
    fun readStringValue(context: Context, key: String): ReadResult<String> =
        readStringValue(context, FILE, key)

    fun readStringValue(context: Context, file: String, key: String): ReadResult<String> =
        when (val snap = readPrefSnapshot(context, file)) {
            is ReadResult.Present -> snap.value.string(key)
            else -> ReadResult.Unreadable
        }

    /**
     * Reads a Long preference. Two failure shapes stay DISTINCT: a value that reads as text an
     * older build wrote, but does not parse, is [ReadResult.Malformed]; a storage/probe fault
     * (or a nonexistent prefs store) is [ReadResult.Unreadable].
     *
     * r61-C (H9): the raw value is observed ONCE from one snapshot and decoded by its stored
     * type — a representation fallback never repeats a presence probe or reinterprets an
     * observed-present member as absent.
     */
    fun readLongValue(context: Context, key: String): ReadResult<Long> =
        readLongValue(context, FILE, key)
    fun readLongValue(context: Context, file: String, key: String): ReadResult<Long> =
        when (val snap = readPrefSnapshot(context, file)) {
            is ReadResult.Present -> snap.value.long(key)
            else -> ReadResult.Unreadable
        }

    /**
     * r58-A (E4): an Int-typed preference read, with the same type-mismatch honesty as
     * [readLongValue] — historical numeric evidence (delivery attempts) written by older
     * builds must be read as Int instead of falling into the ""-defaulting String fallback.
     */
    fun readIntValue(context: Context, key: String): ReadResult<Int> =
        readIntValue(context, FILE, key)

    fun readIntValue(context: Context, file: String, key: String): ReadResult<Int> =
        when (val snap = readPrefSnapshot(context, file)) {
            is ReadResult.Present -> snap.value.int(key)
            else -> ReadResult.Unreadable
        }

    fun putString(context: Context, key: String, value: String?): Boolean = try {
        val store = prefs(context) ?: return false.also { Log.w(TAG, "put($key): prefs unavailable") }
        store.edit { putString(key, value) }
        true
    } catch (t: Throwable) {
        Log.w(TAG, "put($key) failed", t)
        false
    }

    fun getLong(context: Context, key: String, fallback: Long = 0L): Long = try {
        prefs(context)?.getLong(key, fallback) ?: fallback
    } catch (t: Throwable) {
        // value may have been written as a String by an older build — fall back to parse
        val asText = getString(context, key, "")
        asText.toLongOrNull() ?: fallback
    }

    /** r44b: key-present probe (false = never written OR storage unusable). */
    fun contains(context: Context, key: String): Boolean = contains(context, FILE, key)

    fun contains(context: Context, file: String, key: String): Boolean = try {
        prefs(context, file)?.contains(key) ?: false
    } catch (t: Throwable) {
        Log.w(TAG, "contains($key) failed", t)
        false
    }

    fun putLong(context: Context, key: String, value: Long): Boolean = try {
        val store = prefs(context) ?: return false.also { Log.w(TAG, "putLong($key): prefs unavailable") }
        store.edit { putLong(key, value) }
        true
    } catch (t: Throwable) {
        Log.w(TAG, "putLong($key) failed", t)
        false
    }

    /**
     * r59-A (F4): a TYPED boolean read. The old completion reader called [getBoolean], which
     * collapses absent, malformed and unreadable into one defaulting Boolean — so a storage
     * fault turned into "not credited" and an unparseable value was silently believed.
     */
    fun readBooleanValue(context: Context, key: String): ReadResult<Boolean> =
        readBooleanValue(context, SafeStore.FILE, key)

    fun readBooleanValue(context: Context, file: String, key: String): ReadResult<Boolean> =
        when (val snap = readPrefSnapshot(context, file)) {
            is ReadResult.Present -> snap.value.boolean(key)
            else -> ReadResult.Unreadable
        }

    fun getBoolean(context: Context, key: String, fallback: Boolean = false): Boolean = try {
        prefs(context)?.getBoolean(key, fallback) ?: fallback
    } catch (t: Throwable) {
        getString(context, key, if (fallback) "1" else "0") == "1"
    }

    fun putBoolean(context: Context, key: String, value: Boolean): Boolean = try {
        val store = prefs(context) ?: return false.also { Log.w(TAG, "putBoolean($key): prefs unavailable") }
        store.edit { putBoolean(key, value) }
        true
    } catch (t: Throwable) {
        Log.w(TAG, "putBoolean($key) failed", t)
        false
    }

    /**
     * Synchronous write — used for the enforcement log ONLY, because the helper may be
     * force-stopped the instant after a remediation fires and `apply()` would lose the entry.
     */
    fun putStringBlocking(context: Context, key: String, value: String?): Boolean = try {
        val store = prefs(context) ?: return false
        // The KTX edit block returns Unit. This caller needs the actual commit result.
        val committed = store.edit().putString(key, value).commit()
        if (!committed) Log.w(TAG, "commit($key) rejected")
        committed
    } catch (t: Throwable) {
        Log.w(TAG, "commit($key) failed", t)
        false
    }
}

/**
 * Last-[RingLog.CAP] enforcement events, persisted defensively through [SafeStore].
 * One place to answer "did it fire, when, and on whose trigger?" after the fact.
 */
object EventLog {

    internal const val KEY = "enforcement_log"
    internal const val KEY_LAST = "enforcement_last_run_ms"
    internal const val KEY_FIX_COUNT = "enforcement_fix_count"

    /** P0-04: the id whose credit is already durable — the idempotency guard for credit. */
    internal const val KEY_CREDIT_ID = "pass_credit_id"

    fun list(context: Context): List<String> = when (val r = SafeStore.readStringValue(context, KEY)) {
        is SafeStore.ReadResult.Present -> RingLog.decode(r.value)
        else -> emptyList()
    }

    /** r44/A5 (audit): distinct unreadable-storage probe for the dashboard's honest display. */
    fun historyReadable(context: Context): Boolean =
        SafeStore.readStringValue(context, KEY) != SafeStore.ReadResult.Unreadable

    /**
     * ONE dashboard snapshot: every field is read exactly ONCE, through the structured read
     * result, and the rendering consumes only this. Nothing here re-probes with a fallback
     * getter, so a second read can no longer disagree with the first.
     *
     * r48 (review 47 item 2): absence had been collapsed into validity — an ABSENT metadata key
     * rendered as a confident 0 / "never", which claimed a fresh install for a store whose
     * first increment or first timestamp write had merely failed. Each field now carries its own
     * [FieldState], and only a store where ALL THREE keys are genuinely readable-absent is a
     * fresh install:
     *  - [freshInstall] — all three reads returned Absent (readable, nothing stored);
     *  - fixCount — Present+valid → value, Absent+fresh → 0, otherwise null;
     *  - lastRunMs — Present+positive → stamp, Absent+fresh → 0L ("never"), otherwise null.
     * A null therefore means "unknown" and renders as 'unavailable' with the reason of the
     * field's own state — never as 0 or never.
     */
    data class Dashboard(
        val history: List<String>,
        val historyState: FieldState,
        val fixCount: Int?,
        val countState: FieldState,
        val lastRunMs: Long?,
        val lastState: FieldState
    ) {
        /** Convenience for callers that only need "can the log be trusted for display". */
        val historyReadable: Boolean get() = historyState != FieldState.UNREADABLE
        val freshInstall: Boolean
            get() = historyState == FieldState.ABSENT &&
                countState == FieldState.ABSENT && lastState == FieldState.ABSENT
    }

    /** Per-field outcome of a structured read (INVALID = readable but unusable). */
    enum class FieldState { PRESENT, ABSENT, INVALID, UNREADABLE }

    fun snapshot(context: Context): Dashboard {
        val historyRead = SafeStore.readStringValue(context, KEY)
        val countRead = SafeStore.readStringValue(context, KEY_FIX_COUNT)
        val lastRead = SafeStore.readLongValue(context, KEY_LAST)

        // r49 (review 48 item 2): DECODE FIRST — a readable encoding that decodes to no usable
        // entry is malformed (INVALID), not a present history. The old code latched PRESENT on
        // any readable String, so the INVALID branch was unreachable for history.
        val decodedHistory = (historyRead as? SafeStore.ReadResult.Present)?.let { RingLog.decode(it.value) }
            ?: emptyList()
        val historyState = when (historyRead) {
            is SafeStore.ReadResult.Present ->
                if (decodedHistory.isEmpty()) FieldState.INVALID else FieldState.PRESENT
            SafeStore.ReadResult.Absent -> FieldState.ABSENT
            else -> FieldState.UNREADABLE
        }
        val countValue = (countRead as? SafeStore.ReadResult.Present)?.value?.toIntOrNull()
            ?.takeIf { it >= 0 }
        val countState = when {
            countRead is SafeStore.ReadResult.Present ->
                if (countValue != null) FieldState.PRESENT else FieldState.INVALID
            countRead == SafeStore.ReadResult.Absent -> FieldState.ABSENT
            else -> FieldState.UNREADABLE
        }
        val lastValue = (lastRead as? SafeStore.ReadResult.Present)?.value?.takeIf { it > 0L }
        val lastState = when {
            lastRead is SafeStore.ReadResult.Present ->
                if (lastValue != null) FieldState.PRESENT else FieldState.INVALID
            // r49: readable-but-unparseable legacy text is INVALID; only a real getter failure
            // stays UNREADABLE (readLongValue maps those two cases separately now).
            lastRead is SafeStore.ReadResult.Malformed -> FieldState.INVALID
            lastRead == SafeStore.ReadResult.Absent -> FieldState.ABSENT
            else -> FieldState.UNREADABLE
        }
        val fresh = historyState == FieldState.ABSENT &&
            countState == FieldState.ABSENT && lastState == FieldState.ABSENT

        return Dashboard(
            // r50: the decoded list computed above is REUSED — no second decode of the same key.
            history = decodedHistory,
            historyState = historyState,
            fixCount = when {
                countState == FieldState.PRESENT -> countValue
                countState == FieldState.ABSENT && fresh -> 0
                else -> null
            },
            countState = countState,
            lastRunMs = when {
                lastState == FieldState.PRESENT -> lastValue
                lastState == FieldState.ABSENT && fresh -> 0L
                else -> null
            },
            lastState = lastState
        )
    }

    /**
     * Appends one entry. If the PRIOR history could not be read, nothing is written at all:
     * committing `[new]` over an unread entry would DESTROY the earlier history (r48/review 47
     * item 1 — the old code wrote anyway and only signalled it through an empty return that no
     * caller checked). The return value still mirrors reality: an empty list means "the prior
     * content is unproven and unmodified"; never "nothing".
     */
    fun push(context: Context, entry: String): List<String> {
        // r54: the ring lives in the journal blob now, so the line is committed together with
        // the rest of the state and a rejected commit leaves the previous history untouched.
        return PassJournal.appendHistory(context, entry)
    }

    /**
     * Legacy seed writers (used by the replay fixtures). The journal owns these two keys now and
     * rewrites them in every commit; nothing in the live path calls these.
     */
    fun noteRunStart(context: Context, nowMs: Long) {
        SafeStore.putLong(context, KEY_LAST, nowMs)
    }

    fun lastRun(context: Context): Long = SafeStore.getLong(context, KEY_LAST, 0L)

    /**
     * Increments the fix counter, conservatively:
     *  - READABLE valid non-negative prior → +1 (Int.MAX_VALUE refuses the wrap: stays MAX),
     *  - READABLE absent key → 1 (genuine fresh install),
     *  - UNREADABLE or INVALID prior (wrong type, malformed, negative) → 0 and NO write, so a
     *    one-shot storage fault can never turn a stored 17 into 1.
     */
    fun bumpFixCount(context: Context): Int {
        val prior = when (val read = SafeStore.readStringValue(context, KEY_FIX_COUNT)) {
            is SafeStore.ReadResult.Present ->
                read.value.toIntOrNull()?.takeIf { it >= 0 } ?: return 0
            SafeStore.ReadResult.Absent -> 0
            SafeStore.ReadResult.Unreadable -> return 0
            is SafeStore.ReadResult.Malformed -> return 0
        }
        if (prior == Int.MAX_VALUE) return prior
        val next = prior + 1
        val saved = SafeStore.putString(context, KEY_FIX_COUNT, next.toString())
        return if (saved) next else prior
    }

    /** r44b: count readable? distinguishing genuine 0 from an unreadable counter. */
    fun fixCountReadable(context: Context): Boolean =
        SafeStore.readStringValue(context, KEY_FIX_COUNT) != SafeStore.ReadResult.Unreadable

    fun fixCount(context: Context): Int =
        when (val read = SafeStore.readStringValue(context, KEY_FIX_COUNT)) {
            is SafeStore.ReadResult.Present -> read.value.toIntOrNull() ?: 0
            else -> 0
        }

    /** r44b: last-run readable? for the dashboard's honest 'unavailable' rendering. */
    fun lastRunReadable(context: Context): Boolean =
        SafeStore.readLongValue(context, KEY_LAST) != SafeStore.ReadResult.Unreadable
}