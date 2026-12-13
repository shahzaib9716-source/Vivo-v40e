package com.sentra.helper

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log

/**
 * Online/offline watcher feeding the connection-keeper.
 *
 * HONESTY MODEL (per review round 1):
 *  - Four distinct states, UNKNOWN included; probe failures classify to UNKNOWN, never to
 *    OFFLINE (a failed probe is not proof of no internet).
 *  - The FIRST recorded sample only establishes a BASELINE — it is never announced as a
 *    transition, so no spurious revival kick fires on a fresh install or prefs wipe.
 *  - The revival kick fires on a REAL transition into VALIDATED; whether Pinardin's own server
 *    session then reconnects is a SEPARATE dimension we cannot observe — never claimed here.
 */
object NetState {

    private const val TAG = "SentraNetState"
    private const val KEY_BASELINE_SET = "net_baseline_set"
    private const val KEY_WAS_ONLINE = "net_was_online"
    private const val KEY_LAST_CHANGE = "net_last_change_ms"

    enum class State { UNKNOWN, OFFLINE, UNVALIDATED, VALIDATED }

    fun classify(context: Context): State {
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
                ?: return State.UNKNOWN
            val network = cm.activeNetwork ?: return State.OFFLINE
            val caps = cm.getNetworkCapabilities(network) ?: return State.UNKNOWN
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return State.OFFLINE
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) State.VALIDATED
            else State.UNVALIDATED
        } catch (t: Throwable) {
            Log.w(TAG, "classify failed", t)
            State.UNKNOWN
        }
    }

    fun isOnline(context: Context): Boolean = classify(context) == State.VALIDATED

    /**
     * Records the current classification. HONEST TRANSITIONS ONLY:
     *  - The first sample silently establishes the baseline (no transition is invented).
     *  - A real transition requires an AFFIRMATIVE old state AND an AFFIRMATIVE new state that
     *    differ (VALIDATED ↔ OFFLINE/UNVALIDATED). UNKNOWN never bridges into a transition:
     *    VALIDATED→UNKNOWN→VALIDATED records NOTHING (an unreadable probe is not an outage),
     *    and an UNKNOWN→VALIDATED start only confirms the baseline was not yet online.
     * @return "came-online" | "went-offline" | null.
     */
    fun tick(context: Context): String? {
        val state = classify(context)
        // UNKNOWN can never be a transition endpoint: it says nothing, so it records nothing.
        if (state == State.UNKNOWN) return null

        val nowOnline = state == State.VALIDATED
        val baselineSet = SafeStore.getBoolean(context, KEY_BASELINE_SET, false)
        if (!baselineSet) {
            // Establish the baseline silently. lastChange stays 0: its contract is
            // "epoch ms of the last REAL transition", and a first observation is not one.
            SafeStore.putBoolean(context, KEY_BASELINE_SET, true)
            SafeStore.putBoolean(context, KEY_WAS_ONLINE, nowOnline)
            return null
        }
        val wasAffirmedOnline = SafeStore.getBoolean(context, KEY_WAS_ONLINE, nowOnline)
        SafeStore.putBoolean(context, KEY_WAS_ONLINE, nowOnline)
        if (nowOnline != wasAffirmedOnline) {
            SafeStore.putLong(context, KEY_LAST_CHANGE, System.currentTimeMillis())
            return if (nowOnline) "came-online" else "went-offline"
        }
        return null
    }

    /** Epoch ms of the last real flip (0 = never flipped while we watched). */
    fun lastChange(context: Context): Long = SafeStore.getLong(context, KEY_LAST_CHANGE, 0L)
}
