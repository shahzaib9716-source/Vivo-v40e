package com.sentra.helper

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.provider.Settings
import android.view.accessibility.AccessibilityManager

/** Pinardin child's accessibility service component (from reverse-engineered manifest). */
object Pinardin {
    const val PACKAGE = "com.pinaidea.pinaguardian.child"
    const val SERVICE_FLAT =
        "com.pinaidea.pinaguardian.child/com.pinaidea.pinaguardian.child.accessibility.Accessibility"
    const val SERVICE_CLASS = "com.pinaidea.pinaguardian.child.accessibility.Accessibility"
}

class DeviceOwnerReceiver : DeviceAdminReceiver()

/** Utility that treats device-owner status as a licence to enforce Pinardin's accessibility. */
object Enforcer {
    fun isDeviceOwner(ctx: Context): Boolean {
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java) ?: return false
        return dpm.isDeviceOwnerApp(ctx.packageName)
    }

    /** Current flat component string of *all* enabled accessibility services (may hold others). */
    fun enabledServices(ctx: Context): String =
        Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()

    fun isPinardinEnabled(ctx: Context): Boolean =
        enabledServices(ctx).split(':').any { it.equals(Pinardin.SERVICE_FLAT, true) }

    /**
     * Adds Pinardin to enabled accessibility services while PRESERVING any services the user
     * enabled themselves (Ledger: replaced-set bug was the classic mistake of naive helpers).
     * Works only while the app is device-owner (implicitly holds WRITE_SECURE_SETTINGS).
     */
    fun enforce(ctx: Context): Boolean {
        if (!isDeviceOwner(ctx)) return false
        val am = ctx.getSystemService(AccessibilityManager::class.java) ?: return false
        val userServices = am.getEnabledAccessibilityServiceList(
            AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        ).orEmpty()
            .mapNotNull { it.resolveInfo?.serviceInfo }
            .map { "${it.packageName}/${it.name}" }
            .toMutableSet()
        userServices += Pinardin.SERVICE_FLAT
        return Settings.Secure.putString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            userServices.joinToString(":")
        )
    }

    /** Pinardin must never be optimised away: check helper visible to settings; DO can whitelist. */
    fun batteryWhitelisted(ctx: Context, pkg: String = Pinardin.PACKAGE): Boolean {
        val dpm = ctx.getSystemService(DevicePolicyManager::class.java) ?: return false
        return dpm.isUninstallBlocked(ComponentName(ctx, DeviceOwnerReceiver::class.java), pkg)
    }
}
