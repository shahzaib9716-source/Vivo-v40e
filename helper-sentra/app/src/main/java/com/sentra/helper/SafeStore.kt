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

    fun list(context: Context): List<String> =
        RingLog.decode(SafeStore.getString(context, KEY, ""))

    /** r44/A5 (audit): distinct unreadable-storage probe for the dashboard's honest display. */
    fun historyReadable(context: Context): Boolean =
        SafeStore.getString(context, KEY, "\u0000MISSING") != "\u0000MISSING"

    fun push(context: Context, entry: String): List<String> {
        val next = RingLog.append(list(context), entry)
        SafeStore.putStringBlocking(context, KEY, RingLog.encode(next))
        return next
    }

    fun noteRunStart(context: Context, nowMs: Long) {
        SafeStore.putLong(context, KEY_LAST, nowMs)
    }

    fun lastRun(context: Context): Long = SafeStore.getLong(context, KEY_LAST, 0L)

    fun bumpFixCount(context: Context): Int {
        val next = fixCount(context) + 1
        SafeStore.putString(context, KEY_FIX_COUNT, next.toString())
        return next
    }

    fun fixCount(context: Context): Int =
        SafeStore.getString(context, KEY_FIX_COUNT, "0").toIntOrNull() ?: 0
}