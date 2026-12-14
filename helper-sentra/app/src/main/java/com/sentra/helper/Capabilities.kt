package com.sentra.helper

/**
 * Plain-language explanation of the helper for a non-technical parent (r55 / P0-05).
 *
 * Three jobs: say WHO the app is (a companion, not Pinardin itself), WHICH sensitive powers it
 * holds and how they were granted, and WHAT it honestly cannot do — no permanent uptime, only
 * the short watchdog windows and the 15-minute heartbeat. Removal is described as an authorized
 * act of the device owner, never as "one tap".
 *
 * Kept free of child content: it describes switches and limits, never activity.
 */
object Capabilities {

    const val IDENTITY =
        "What this app is: Pinardin Helper looks after the Pinardin child app on this phone. " +
            "It is a small companion app for this family device — separate from Pinardin itself, " +
            "and it never changes Pinardin's data, pairing or login."

    const val POWERS_HEADER =
        "What it may do on this phone. Each power below is granted once, on purpose, with a " +
            "computer over USB — that setup is a small ceremony, not a single tap:"

    val POWERS = listOf(
        "• Device owner (granted once over USB): switch Pinardin's accessibility service and notification access back " +
            "on when the phone turns them off, and stop Pinardin being uninstalled by accident.",
        "• Read Android's accessibility and notification-access switches, so it can tell " +
            "whether Pinardin really is on.",
        "• Send you an alert when it had to repair something, plus a quiet \"watchdog running\" " +
            "notification while it checks.",
        "• Bring Pinardin back to the screen and open the Vivo battery / auto-start pages for you."
    )

    const val LIMITS_HEADER = "What it cannot do — please expect these:"

    val LIMITS = listOf(
        "• It cannot run all the time. Android and Vivo stop background apps, so it only gets " +
            "short windows (about two minutes after boot or unlock) plus a check roughly every " +
            "fifteen minutes — a repair can therefore be up to fifteen minutes late.",
        "• It cannot make internet appear when the phone has no signal, and it cannot start an " +
            "app you have force-stopped until something wakes it up again.",
        "• It cannot see what your child does inside Pinardin — only Android's on/off switches.",
        "• It cannot defend the phone while it is switched off or out of battery."
    )

    const val RECOVERY =
        "Only you can end this, and only on purpose: remove device-owner first (the command " +
            "below, or the system's own device-admin screen), then uninstall. A factory reset " +
            "also clears it. Nothing else can quietly remove the helper."

    /** Everything above, for tests that assert the whole block at once. */
    fun text(): String = buildString {
        appendLine(IDENTITY)
        appendLine(POWERS_HEADER)
        POWERS.forEach { appendLine(it) }
        appendLine(LIMITS_HEADER)
        LIMITS.forEach { appendLine(it) }
        appendLine(RECOVERY)
    }

    fun powerLines(): List<String> = listOf(POWERS_HEADER) + POWERS

    fun limitLines(): List<String> = listOf(LIMITS_HEADER) + LIMITS
}
