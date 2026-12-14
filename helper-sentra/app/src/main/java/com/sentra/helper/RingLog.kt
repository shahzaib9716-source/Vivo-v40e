package com.sentra.helper

/**
 * Tiny immutable ring buffer for the "last N enforcement events" shown in the UI and used to
 * debug *when* Vivo killed Pinardin. Pure Kotlin — unit-tested.
 */
object RingLog {

    /** Entries kept on screen / on disk. */
    const val CAP = 10

    /** Prepend [entry], drop the oldest beyond [cap]. Newest first. */
    fun append(existing: List<String>, entry: String, cap: Int = CAP): List<String> =
        (listOf(entry) + existing.filter { it.isNotEmpty() }).take(cap.coerceAtLeast(0))

    /** Encode/decode for SharedPreferences. */
    fun encode(entries: List<String>): String = entries.joinToString(UNIT_SEPARATOR)

    fun decode(raw: String?): List<String> = raw.orEmpty().split(UNIT_SEPARATOR).filter { it.isNotEmpty() }

    private const val UNIT_SEPARATOR = "\u0001"

    /** "12-12 14:03:07" style stamp without dragging in java.time formatting quirks on old JVMs. */
    fun stamp(nowMs: Long): String = stampOf(java.util.TimeZone.getDefault(), nowMs)

    fun stampOf(tz: java.util.TimeZone, nowMs: Long): String {
        val cal = java.util.Calendar.getInstance(tz).apply { timeInMillis = nowMs }
        return "%02d-%02d %02d:%02d:%02d".format(
            cal.get(java.util.Calendar.MONTH) + 1,
            cal.get(java.util.Calendar.DAY_OF_MONTH),
            cal.get(java.util.Calendar.HOUR_OF_DAY),
            cal.get(java.util.Calendar.MINUTE),
            cal.get(java.util.Calendar.SECOND)
        )
    }

    /**
     * One log line: "<stamp> · #<pass> · <source> · <what happened>" (+ optional detail).
     *
     * P0-04: a pass-carrying line names its pass, so a line in the ring log can be tied back to
     * the completion record, its counter credit and its alert. Lines that do not belong to one
     * pass (boot, self-hide, watchdog) leave [passId] null and keep the old shape.
     */
    fun line(nowMs: Long, source: String, what: String, detail: String? = null, passId: Long? = null): String {
        val head = if (passId != null && passId > 0L) "$source · #$passId" else source
        val base = "${stamp(nowMs)} · $head · $what"
        return if (detail.isNullOrBlank()) base else "$base — $detail"
    }
}