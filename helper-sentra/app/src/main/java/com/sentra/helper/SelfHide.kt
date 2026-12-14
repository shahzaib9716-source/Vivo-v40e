package com.sentra.helper

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log

/**
 * Launcher visibility (r55 / P0-05, owner override).
 *
 * The brief used to say "hide after setup", but the owner was confused by a missing, unnamed
 * icon: the helper now stays VISIBLE for good. The MAIN/LAUNCHER filter still lives on an
 * ACTIVITY-ALIAS rather than on [MainActivity], because that is the one component whose state
 * the old builds disabled — so what remains of the concealment is a MIGRATION, not a feature.
 *
 * [ensureVisible] is deliberately:
 *  - idempotent — it writes only when the alias really is disabled, so a clean install and an
 *    already visible install are untouched;
 *  - dependency-free — no notification, no foreground service, no adb: the component state is
 *    read straight from PackageManager, and the icon drawable is never resolved;
 *  - reachable from the process start paths (activity open, boot / package-replaced receiver,
 *    watchdog start), never only from a privileged tier.
 *
 * Unreadable state is the one case where it writes anyway: DEFAULT and ENABLED look identical
 * to the launcher, so enabling cannot make a visible install worse, while not writing would
 * leave a possibly hidden one hidden.
 */
object SelfHide {

    private const val TAG = "SentraVisibility"
    const val ALIAS_CLASS = "com.sentra.helper.LauncherAlias"

    /** Launcher entry state as far as the platform reports it. */
    enum class Entry { VISIBLE, DISABLED, UNKNOWN }

    fun alias(context: Context) = ComponentName(context, ALIAS_CLASS)

    private fun isDisabledState(state: Int): Boolean = state ==
        PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
        state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
        state == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED

    fun entryState(context: Context): Entry = try {
        if (isDisabledState(context.packageManager.getComponentEnabledSetting(alias(context))))
            Entry.DISABLED else Entry.VISIBLE
    } catch (t: Throwable) {
        Log.w(TAG, "component state unreadable", t)
        Entry.UNKNOWN
    }

    fun isHidden(context: Context): Boolean = entryState(context) == Entry.DISABLED

    /**
     * Upgrade migration + defensive heal: makes sure the ONE launcher entry is enabled.
     * Returns true when the alias is (now) visible — false only when the platform refused.
     */
    fun ensureVisible(context: Context): Boolean {
        val state = try {
            context.packageManager.getComponentEnabledSetting(alias(context))
        } catch (t: Throwable) {
            Log.w(TAG, "component state unreadable — enabling anyway", t)
            null
        }
        if (state != null && !isDisabledState(state)) return true
        return try {
            context.packageManager.setComponentEnabledSetting(
                alias(context),
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                PackageManager.DONT_KILL_APP
            )
            EventLog.push(
                context,
                RingLog.line(System.currentTimeMillis(), "visibility", "OK", "launcher entry restored")
            )
            true
        } catch (t: Throwable) {
            Log.w(TAG, "launcher entry could not be restored", t)
            false
        }
    }
}
