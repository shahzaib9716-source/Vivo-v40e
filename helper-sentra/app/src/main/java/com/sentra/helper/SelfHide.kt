package com.sentra.helper

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.util.Log

/**
 * Post-setup stealth (owner mandate): once the helper is enforcing on its own (device-owner
 * active, Pinardin defended), its LAUNCHER ICON disappears — like the Pinardin child app, the
 * helper hides in plain sight while its services keep running.
 *
 * Mechanics: the MAIN/LAUNCHER intent-filter lives on an ACTIVITY-ALIAS, not on MainActivity
 * itself. Disabling an alias removes the icon from every launcher without touching MainActivity
 * (an explicit intent, or the watchdog notification's tap-through, still opens it — that is the
 * deliberate escape hatch). Component state persists across reboots and app updates.
 *
 * Escape hatches, in order:
 *  1. tap the quiet ongoing watchdog notification (opens MainActivity);
 *  2. open MainActivity from the launcher-recents history while the process lives;
 *  3. adb: `pm shell pm enable com.sentra.helper/.LauncherAlias` (owner-tier recovery).
 */
object SelfHide {

    private const val TAG = "SentraSelfHide"
    const val ALIAS_CLASS = "com.sentra.helper.LauncherAlias"
    private const val KEY_AUTO_HID = "auto_hide_done"

    fun alias(context: Context) = ComponentName(context, ALIAS_CLASS)

    fun isHidden(context: Context): Boolean = try {
        context.packageManager.getComponentEnabledSetting(alias(context)) ==
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
    } catch (t: Throwable) {
        false
    }

    /** Removes the launcher icon. Idempotent. */
    fun hide(context: Context): Boolean = try {
        context.packageManager.setComponentEnabledSetting(
            alias(context),
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP
        )
        EventLog.push(context, RingLog.line(System.currentTimeMillis(), "self-hide", "OK", "launcher icon hidden"))
        true
    } catch (t: Throwable) {
        Log.w(TAG, "hide failed", t)
        false
    }

    /** Restores the launcher icon (recovery path). Idempotent. */
    fun unhide(context: Context): Boolean = try {
        context.packageManager.setComponentEnabledSetting(
            alias(context),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP
        )
        EventLog.push(context, RingLog.line(System.currentTimeMillis(), "self-hide", "OK", "launcher icon restored"))
        true
    } catch (t: Throwable) {
        Log.w(TAG, "unhide failed", t)
        false
    }

    /**
     * One-time auto-hide, called after a repair pass proved the helper is self-sufficient
     * (device-owner tier + Pinardin actually defended). Runs once ever; flipping the
     * preference (future parent-toggle work) can re-arm it.
     */
    fun autoHideAfterSetup(context: Context): Boolean {
        if (SafeStore.getBoolean(context, KEY_AUTO_HID, false)) return false
        if (!Enforcer.isDeviceOwner(context)) return false
        if (!SafeStore.putBoolean(context, KEY_AUTO_HID, true)) return false
        return hide(context)
    }

    /** Re-armable variant for the owner's future show/hide toggle. */
    fun setHiddenPreference(context: Context, hidden: Boolean): Boolean =
        SafeStore.putBoolean(context, KEY_AUTO_HID, hidden)
}
