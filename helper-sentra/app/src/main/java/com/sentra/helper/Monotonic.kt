package com.sentra.helper

import android.os.SystemClock

/**
 * P0-04: the elapsed-time source for in-process debounce/throttle decisions.
 *
 * Wall time is only ever used for parent-facing timestamps; ordering and "has a minute passed"
 * use a monotonic clock, so a device clock jump (or an NTP correction) neither re-opens nor
 * jams the debounce. [source] is a seam for JVM tests (the SDK stub is a constant 0 there).
 */
object Monotonic {

    @Volatile
    var source: () -> Long = { SystemClock.elapsedRealtime() }

    fun now(): Long = try {
        source()
    } catch (t: Throwable) {
        0L
    }
}
