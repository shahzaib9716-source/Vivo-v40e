package com.sentra.helper

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log

/**
 * Online/offline watcher feeding the connection-keeper.
 *
 * Classifies the device's own default network honestly (OFFLINE / UNVALIDATED / VALIDATED —
 * Android itself decides "validated", we never fake it), remembers the last classification in
 * SafeStore, and answers the one question the keeper revolves around:
 * "did the internet JUST come back after being away?"
 *
 * When it did, the helper kicks the Pinardin child back to life (Reviver.launchChild) so the
 * child app's own networking code re-establishes its server link immediately instead of
 * whenever its internal retry timer wakes up — the owner's core "offline resilience" ask.
 */
object NetState {

    private const val TAG = "SentraNetState"
    private const val KEY_WAS_ONLINE = "net_was_online"
    private const val KEY_LAST_CHANGE = "net_last_change_ms"

    enum class State { OFFLINE, UNVALIDATED, VALIDATED }

    fun classify(context: Context): State {
        return try {
            val cm = context.getSystemService(ConnectivityManager::class.java)
                ?: return State.OFFLINE
            val network = cm.activeNetwork ?: return State.OFFLINE
            val caps = cm.getNetworkCapabilities(network) ?: return State.OFFLINE
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return State.OFFLINE
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) State.VALIDATED
            else State.UNVALIDATED
        } catch (t: Throwable) {
            Log.w(TAG, "classify failed", t)
            State.OFFLINE
        }
    }

    /**
     * Records the current classification and reports a state TRANSITION when one happened.
     * @return "went-offline", "came-online", or null when nothing changed.
     */
    fun tick(context: Context): String? {
        val state = classify(context)
        val nowOnline = state == State.VALIDATED
        val wasOnline = SafeStore.getBoolean(context, KEY_WAS_ONLINE, true)
        SafeStore.putBoolean(context, KEY_WAS_ONLINE, nowOnline)
        if (nowOnline != wasOnline) {
            SafeStore.putLong(context, KEY_LAST_CHANGE, System.currentTimeMillis())
            return if (nowOnline) "came-online" else "went-offline"
        }
        return null
    }

    /** Epoch ms of the last online/offline flip (0 = never flipped while we watched). */
    fun lastChange(context: Context): Long = SafeStore.getLong(context, KEY_LAST_CHANGE, 0L)

    /** True right now if the device has validated internet. */
    fun isOnline(context: Context): Boolean = classify(context) == State.VALIDATED
}
