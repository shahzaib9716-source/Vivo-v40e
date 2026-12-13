package com.sentra.helper

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log

/**
 * Auto-revival levers (owner mandate: the helper acts like the owner — it revives Pinardin by
 * itself, "again and again", without waiting for a human tap).
 *
 * REAL device-owner levers (verified against android-37.2's android.jar, DPM has NO
 * setApplicationEnabledSetting):
 *  1. DPM.setApplicationHidden(admin, pkg, false) — un-hides a package Vivo/cleaners HIDE
 *     (this is exactly how an installed app's icon vanishes).
 *  2. DPM.setPackagesSuspended(admin, {pkg}, false) — un-suspends a suspended package
 *     (suspended = launcher greyed out, jobs and push frozen).
 *  3. Normal launch intent — the revived app's onCreate re-registers its own device admin and
 *     reconnects its own socket.
 *
 * Package/component ENABLED-state writes need CHANGE_COMPONENT_ENABLED_STATE
 * (signature|privileged) — genuinely outside our reach, so a component-level disable is still
 * reported honestly instead of faked. Where every lever fails the outcome records WHY.
 */
object Reviver {

    private const val TAG = "SentraReviver"

    private fun admin(context: Context) = ComponentName(context, DeviceOwnerReceiver::class.java)

    /**
     * Device-owner revival of the child package (un-hide + un-suspend). Returns a
     * human-readable result line, or null when nothing needed doing / no lever applies.
     * Never throws; safe on every repair pass.
     */
    fun reviveChildPackage(context: Context): String? {
        if (!Enforcer.isDeviceOwner(context)) return null
        if (!Enforcer.isChildInstalled(context)) return null
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return null
        val admin = admin(context)
        val notes = mutableListOf<String>()

        try {
            if (dpm.isApplicationHidden(admin, Pinardin.PACKAGE)) {
                if (dpm.setApplicationHidden(admin, Pinardin.PACKAGE, false)) {
                    notes += "child app un-hidden (device-owner)"
                } else {
                    notes += "un-hide refused by the OS"
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "setApplicationHidden failed", t)
            notes += "un-hide failed (${t.javaClass.simpleName})"
        }

        try {
            if (dpm.isPackageSuspended(admin, Pinardin.PACKAGE)) {
                val back = dpm.setPackagesSuspended(admin, arrayOf(Pinardin.PACKAGE), false)
                if (back.contentEquals(arrayOf(Pinardin.PACKAGE)) || back.isEmpty()) {
                    notes += "child app un-suspended (device-owner)"
                } else {
                    notes += "un-suspend refused for ${back.joinToString(",")}"
                }
            }
        } catch (t: Throwable) {
            // NameNotFoundException here means "not installed for this user" — already covered.
            Log.w(TAG, "setPackagesSuspended failed", t)
            notes += "un-suspend failed (${t.javaClass.simpleName})"
        }

        return notes.distinct().takeIf { it.isNotEmpty() }?.joinToString("; ")
    }

    /**
     * Bring the child app alive with a normal launch so IT re-registers its own admin and
     * reconnects its own socket. Callers decide when a launch is warranted (we auto-launch only
     * after a repair actually changed something). Returns a result line or null when Android
     * exposes no entry (launcher-hidden installs often report none).
     */
    fun launchChild(context: Context): String? = try {
        val intent = context.packageManager.getLaunchIntentForPackage(Pinardin.PACKAGE)
        if (intent == null) {
            null
        } else {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            "child app relaunched"
        }
    } catch (t: Throwable) {
        Log.w(TAG, "launchChild failed", t)
        "child app relaunch failed (${t.javaClass.simpleName})"
    }
}
