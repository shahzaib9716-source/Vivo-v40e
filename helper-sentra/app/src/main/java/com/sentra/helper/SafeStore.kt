package com.sentra.helper

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.util.Log

/**
 * Every persistent preference of this app goes through here. Vivo's cleaner force-stops the
 * HELPER too, and a half-written prefs file / an I/O failure in the middle of enforcement must
 * never take the watchdog down with it — so *every* read/write is wrapped: the app degrades to
 * defaults instead of crashing the heartbeat.
 */
@SuppressLint("ApplySharedPref")
object SafeStore {

    private const val TAG = "SentraSafeStore"
    private const val FILE = "sentra_guard"

    fun prefs(context: Context): SharedPreferences? = try {
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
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
        object Absent : ReadResult<Nothing>()
        object Unreadable : ReadResult<Nothing>()
    }

    /** Reads a String preference, distinguishing absent / present / unreadable. */
    fun readStringValue(context: Context, key: String): ReadResult<String> = try {
        val p = prefs(context) ?: return ReadResult.Unreadable
        if (!p.contains(key)) ReadResult.Absent
        else p.getString(key, null)?.let { ReadResult.Present(it) } ?: ReadResult.Absent
    } catch (t: Throwable) {
        Log.w(TAG, "readString($key) failed", t)
        ReadResult.Unreadable
    }

    /**
     * Reads a Long preference. A value stored as text by an older build is parsed; a
     * wrong-typed or unparseable value is [ReadResult.Unreadable] (never a silent default).
     */
    fun readLongValue(context: Context, key: String): ReadResult<Long> = try {
        val p = prefs(context) ?: return ReadResult.Unreadable
        if (!p.contains(key)) ReadResult.Absent
        else ReadResult.Present(p.getLong(key, 0L))
    } catch (t: Throwable) {
        when (val asText = readStringValue(context, key)) {
            is ReadResult.Present -> asText.value.toLongOrNull()?.let { ReadResult.Present(it) }
                ?: ReadResult.Unreadable
            ReadResult.Unreadable -> ReadResult.Unreadable
            ReadResult.Absent -> ReadResult.Absent
        }
    }

    fun putString(context: Context, key: String, value: String?): Boolean = try {
        val editor = prefs(context)?.edit() ?: return false.also { Log.w(TAG, "put($key): prefs unavailable") }
        editor.putString(key, value).apply()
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
    fun contains(context: Context, key: String): Boolean = try {
        prefs(context)?.contains(key) ?: false
    } catch (t: Throwable) {
        Log.w(TAG, "contains($key) failed", t)
        false
    }

    fun putLong(context: Context, key: String, value: Long): Boolean = try {
        val editor = prefs(context)?.edit() ?: return false.also { Log.w(TAG, "putLong($key): prefs unavailable") }
        editor.putLong(key, value).apply()
        true
    } catch (t: Throwable) {
        Log.w(TAG, "putLong($key) failed", t)
        false
    }

    fun getBoolean(context: Context, key: String, fallback: Boolean = false): Boolean = try {
        prefs(context)?.getBoolean(key, fallback) ?: fallback
    } catch (t: Throwable) {
        getString(context, key, if (fallback) "1" else "0") == "1"
    }

    fun putBoolean(context: Context, key: String, value: Boolean): Boolean = try {
        val editor = prefs(context)?.edit() ?: return false.also { Log.w(TAG, "putBoolean($key): prefs unavailable") }
        editor.putBoolean(key, value).apply()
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
        prefs(context)?.edit()?.putString(key, value)?.commit() ?: false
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

    private const val KEY = "enforcement_log"
    private const val KEY_LAST = "enforcement_last_run_ms"
    private const val KEY_FIX_COUNT = "enforcement_fix_count"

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
     *  - history: Present → decoded, Absent → empty (genuine fresh install), Unreadable → empty
     *    with [Dashboard.historyReadable] = false.
     *  - fixCount / lastRunMs: null = the value is unavailable or invalid (unreadable, wrong
     *    type, malformed, negative counter, timestamp <= 0); 0 for fixCount / 0L for lastRunMs
     *    when the key is genuinely ABSENT (readable "never").
     */
    data class Dashboard(
        val history: List<String>,
        val historyReadable: Boolean,
        val fixCount: Int?,
        val lastRunMs: Long?
    )

    fun snapshot(context: Context): Dashboard {
        val historyRead = SafeStore.readStringValue(context, KEY)
        val countRead = SafeStore.readStringValue(context, KEY_FIX_COUNT)
        val lastRead = SafeStore.readLongValue(context, KEY_LAST)
        return Dashboard(
            history = (historyRead as? SafeStore.ReadResult.Present)?.let { RingLog.decode(it.value) }
                ?: emptyList(),
            historyReadable = historyRead != SafeStore.ReadResult.Unreadable,
            fixCount = when (countRead) {
                is SafeStore.ReadResult.Present -> countRead.value.toIntOrNull()?.takeIf { it >= 0 }
                SafeStore.ReadResult.Absent -> 0
                SafeStore.ReadResult.Unreadable -> null
            },
            lastRunMs = when (lastRead) {
                is SafeStore.ReadResult.Present -> lastRead.value.takeIf { it > 0L }
                SafeStore.ReadResult.Absent -> 0L
                SafeStore.ReadResult.Unreadable -> null
            }
        )
    }

    /**
     * Appends one entry. If the PRIOR history could not be read, the new entry is still
     * committed (a pass may be force-stopped right after), but the call returns an EMPTY list:
     * the caller must not believe the earlier history survived a read that failed. An empty
     * return therefore means "durable, but the prior content is unproven", never "nothing".
     */
    fun push(context: Context, entry: String): List<String> {
        val prior = SafeStore.readStringValue(context, KEY)
        val priorList = (prior as? SafeStore.ReadResult.Present)?.let { RingLog.decode(it.value) }
            ?: emptyList()
        val next = RingLog.append(priorList, entry)
        // r44b (audit replay): a rejected commit must NOT be returned as if it persisted —
        // the caller (and every assertion about durable history) relies on the return value
        // mirroring reality.
        val saved = SafeStore.putStringBlocking(context, KEY, RingLog.encode(next))
        return when {
            !saved -> priorList                    // rejected: the old history is what remains
            prior == SafeStore.ReadResult.Unreadable -> emptyList()
            else -> next
        }
    }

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