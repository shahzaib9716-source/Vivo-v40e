package com.sentra.helper

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager

/** Device-owner receiver; enrolment is the one-time `adb shell dpm set-device-owner …` ceremony. */
class DeviceOwnerReceiver : DeviceAdminReceiver()

/** Result of one repair pass — three mutually exclusive evidence levels, one verdict. */
data class EnforceOutcome(
    val tier: Tier,
    val changed: List<String>,
    val blocked: List<String>,
    val healthyAtStart: Boolean,
    /** TRUE only when changed is non-empty AND the post-pass health read verified it. */
    val verified: Boolean = false,
    /** TRUE when the post-pass health probe itself failed (verification impossible). */
    val postCheckUnknown: Boolean = false
) {
    /** Submitted writes that the post-pass evidence could NOT back. */
    val unverifiedChanges: List<String>
        get() = if (verified) emptyList() else changed

    /** The ONE verdict every surface (toast, boot log, notification, counter) must consume. */
    val verdict: String
        get() = when {
            verified && changed.isNotEmpty() -> "RESTORED_VERIFIED"
            changed.isNotEmpty() -> "SUBMITTED_UNVERIFIED"
            postCheckUnknown -> "STATUS_UNKNOWN"
            else -> "NOTHING_TO_VERIFY"
        }
}

/** Snapshot of every Pinardin piece the helper is responsible for. */
data class Health(
    val a11yServiceOn: Boolean,
    val a11yMasterOn: Boolean,
    val notifListenerOn: Boolean,
    val adminActive: Boolean,
    val serviceComponentReachable: Boolean,
    val batteryIgnored: Boolean
) {
    val criticalHealthy: Boolean get() = a11yServiceOn && a11yMasterOn && serviceComponentReachable
    val fullyHealthy: Boolean get() = criticalHealthy && notifListenerOn && adminActive
}

/**
 * Tier-aware enforcement engine.
 *
 * Tier 1 (device-owner) and tier 2 (granted WRITE_SECURE_SETTINGS) both write quietly — tier 2
 * exists because granting one normal permission over adb is far easier for an owner than the
 * no-accounts device-owner ceremony, and permission is *all* a Settings.Secure write needs.
 * Tier 3 cannot write anything: it observes, logs and notifies.
 *
 * Every write is merged, never replaced (see [A11yLedger]), and every call is guarded so a
 * SecurityException demotes gracefully instead of killing the watchdog thread.
 */
object Enforcer {

    private const val TAG = "SentraEnforcer"

    /**
     * Settings.Secure key holding the enabled notification listeners. The SDK deliberately does
     * NOT expose it as a constant (`Settings.Secure.NOTIFICATION_LISTENERS` is @hide), so the
     * documented string is pinned here — the observers must look at the exact same row.
     */
    const val SECURE_KEY_NOTIFICATION_LISTENERS = "enabled_notification_listeners"

    fun isDeviceOwner(context: Context): Boolean = try {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        dpm.isDeviceOwnerApp(context.packageName)
    } catch (t: Throwable) {
        false
    }

    /**
     * Runtime detection of the tier-2 privilege: `adb shell pm grant com.sentra.helper
     * android.permission.WRITE_SECURE_SETTINGS`. Returns true only while we really hold it —
     * a revoked grant demotes us to notify-only on the very next pass.
     */
    fun hasWriteSecureSettings(context: Context): Boolean = try {
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    fun tier(context: Context): Tier =
        TierPolicy.pick(isDeviceOwner(context), hasWriteSecureSettings(context))

    // ------------------------------------------------------------------ probes

    fun enabledServicesFlat(context: Context): String = try {
        Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
    } catch (t: Throwable) {
        Log.w(TAG, "read ENABLED_ACCESSIBILITY_SERVICES failed", t)
        ""
    }

    /**
     * Live list from AccessibilityManager (what the OS *thinks* is on) merged into the write:
     * Vivo's two views of truth have been observed to disagree, and the ledger must hold both.
     */
    fun observedServices(context: Context): List<String> = try {
        val am = context.getSystemService(AccessibilityManager::class.java)
        am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .orEmpty()
            .mapNotNull { it.resolveInfo?.serviceInfo }
            .map { "${it.packageName}/${it.name}" }
    } catch (t: Throwable) {
        emptyList()
    }

    fun isPinardinEnabled(context: Context): Boolean =
        A11yLedger.contains(enabledServicesFlat(context), Pinardin.SERVICE_FLAT)

    fun isMasterAccessibilityOn(context: Context): Boolean = try {
        Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.ACCESSIBILITY_ENABLED,
            1
        ) == 1
    } catch (t: Throwable) {
        true // unknown ≠ broken
    }

    fun enabledListenersFlat(context: Context): String = try {
        Settings.Secure.getString(
            context.contentResolver,
            SECURE_KEY_NOTIFICATION_LISTENERS
        ).orEmpty()
    } catch (t: Throwable) {
        ""
    }

    fun isNotificationListenerOn(context: Context): Boolean =
        A11yLedger.contains(enabledListenersFlat(context), Pinardin.NOTIF_LISTENER_FLAT)

    fun isPinardinAdminActive(context: Context): Boolean = try {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        dpm.isAdminActive(ComponentName(Pinardin.PACKAGE, Pinardin.ADMIN_CLASS))
    } catch (t: Throwable) {
        false
    }

    /** The child app really is on this device (package visibility is declared in the manifest). */
    fun isChildInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(Pinardin.PACKAGE, 0)
        true
    } catch (t: Throwable) {
        false
    }

    /**
     * True when a11y still *can* be enabled: a component force-disabled by the OEM (or by a
     * cleaner's "optimisation") cannot bind as a service and silently looks "enabled" in
     * Settings. Report-only — CHANGE_COMPONENT_ENABLED_STATE is signature-level.
     */
    fun isPinardinServiceComponentEnabled(context: Context): Boolean {
        if (!isChildInstalled(context)) return false
        return try {
            val state = context.packageManager.getComponentEnabledSetting(
                ComponentName(Pinardin.PACKAGE, Pinardin.SERVICE_CLASS)
            )
            state == PackageManager.COMPONENT_ENABLED_STATE_ENABLED ||
                state == PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
        } catch (t: Throwable) {
            // cannot ask from this tier → never fabricate a defect we cannot prove
            true
        }
    }

    fun isBatteryIgnored(context: Context, pkg: String = Pinardin.PACKAGE): Boolean = try {
        val pm = context.getSystemService(PowerManager::class.java)
        pm?.isIgnoringBatteryOptimizations(pkg) ?: false
    } catch (t: Throwable) {
        false
    }

    fun health(context: Context): Health = Health(
        a11yServiceOn = isPinardinEnabled(context),
        a11yMasterOn = isMasterAccessibilityOn(context),
        notifListenerOn = isNotificationListenerOn(context),
        adminActive = isPinardinAdminActive(context),
        serviceComponentReachable = isPinardinServiceComponentEnabled(context),
        batteryIgnored = isBatteryIgnored(context)
    )

    /** TRUE when a repair pass is worth running (pre-check so observers never thrash Settings). */
    fun needsRepair(context: Context): Boolean {
        val h = health(context)
        return !h.a11yServiceOn || !h.a11yMasterOn || !h.notifListenerOn
    }

    // ------------------------------------------------------------- enforcement

    /**
     * Repair everything this tier may repair. Never throws; every step reports into
     * [EnforceOutcome.changed] (fixed) or [EnforceOutcome.blocked] (tier too low / OS refused).
     */
    fun enforce(context: Context, before: Health): EnforceOutcome {
        val tier = tier(context)
        val changed = mutableListOf<String>()
        val blocked = mutableListOf<String>()

        if (tier.canWriteSecure) {
            // 1 — global accessibility master switch back ON (Vivo flips it too).
            //     putInt only SUBMITS; the post-pass health read in Remediation decides whether
            //     anything counts as a verified repair — a blind write is never evidence.
            if (!before.a11yMasterOn) {
                putInt("accessibility master", Settings.Secure.ACCESSIBILITY_ENABLED, 1,
                    context, changed, blocked, tier)
            }

            // 2 — Pinardin's service into the enabled-ledger, everybody else preserved.
            //     A CLEAN SETTINGS WRITE IS SUBMISSION, NOT EVIDENCE: the entry enters `changed`
            //     only when the immediate re-read proves the OS honoured it. If the re-read itself
            //     fails, the entry is demoted (removed) and a verification-unknown is recorded —
            //     Remediation's post-pass then decides the verdict with full knowledge.
            if (!before.a11yServiceOn) {
                val merged = A11yLedger.mergeFlat(
                    enabledServicesFlat(context),
                    observedServices(context),
                    Pinardin.SERVICE_FLAT
                )
                if (putString("a11y service", Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, merged,
                        context, changed, blocked, tier)
                ) {
                    var readBack: Boolean? = try {
                        isPinardinEnabled(context)
                    } catch (t: Throwable) {
                        Log.w(TAG, "service readback failed", t)
                        null
                    }
                    when (readBack) {
                        true -> changed += "a11y service verified on (re-read)"
                        false -> {
                            blocked += "service write not honoured by the OS"
                            changed.removeAll { it.startsWith("a11y service") }
                        }
                        null -> blocked += "service write submitted; readback failed (verification unknown)"
                    }
                }
            }

            // 3 — notification listener re-grant (Pinardin's mirroring of the child's messages).
            //     Same contract as (2): submission ≠ evidence; the re-read decides.
            if (!before.notifListenerOn) {
                val merged = A11yLedger.mergeFlat(
                    enabledListenersFlat(context), emptyList(), Pinardin.NOTIF_LISTENER_FLAT
                )
                if (putString("notification listener", SECURE_KEY_NOTIFICATION_LISTENERS, merged,
                        context, changed, blocked, tier)
                ) {
                    var readBack: Boolean? = try {
                        isNotificationListenerOn(context)
                    } catch (t: Throwable) {
                        Log.w(TAG, "listener readback failed", t)
                        null
                    }
                    when (readBack) {
                        true -> changed += "notification listener verified on (re-read)"
                        false -> {
                            blocked += "listener write not honoured by the OS"
                            changed.removeAll { it.startsWith("notification listener") }
                        }
                        null -> blocked += "listener write submitted; readback failed (verification unknown)"
                    }
                }
            }
            } else {
            val missing = mutableListOf<String>()
            if (!before.a11yServiceOn) missing += "a11y service"
            if (!before.a11yMasterOn) missing += "a11y master switch"
            if (!before.notifListenerOn) missing += "notification listener"
            if (missing.isNotEmpty()) {
                blocked += "tier 3 cannot write — owner must tap: ${missing.joinToString(", ")}"
            }
        }

        // 4 — component/package knocked out: device-owner un-hide + un-suspend (REAL levers,
        //     post-condition verified). Component-level ENABLED-state writes need a signature
        //     permission — reported honestly, never faked.
        if (!before.serviceComponentReachable || !before.criticalHealthy) {
            val revival = Reviver.reviveChildPackage(context)
            changed += revival.confirmed
            blocked += revival.refused
            blocked += revival.failed
            if (revival.confirmed.isEmpty() && revival.refused.isEmpty() && revival.failed.isEmpty() &&
                !isChildInstalled(context)) {
                blocked += "child app not installed"
            }
            if (!before.serviceComponentReachable && !isPinardinServiceComponentEnabled(context)) {
                blocked += "component disabled at the PackageManager level — needs a manual Enable on the app's details page"
            }
        }

        return EnforceOutcome(tier, changed, blocked, before.criticalHealthy)
    }

    /** Probes the real state behind the DO hardening (shown as a status row, never assumed). */
    fun isUninstallBlocked(context: Context, pkg: String): Boolean = try {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        dpm.isUninstallBlocked(ComponentName(context, DeviceOwnerReceiver::class.java), pkg)
    } catch (t: Throwable) {
        false
    }

    /** Tier-1 only: keep the child app (and this helper) from being uninstalled. */
    fun hardenIfDeviceOwner(context: Context): List<String> {
        if (!isDeviceOwner(context)) return emptyList()
        val done = mutableListOf<String>()
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return done
        val admin = ComponentName(context, DeviceOwnerReceiver::class.java)
        for (pkg in listOf(Pinardin.PACKAGE, context.packageName)) {
            try {
                dpm.setUninstallBlocked(admin, pkg, true)
                done += "uninstall blocked for $pkg"
            } catch (t: Throwable) {
                Log.w(TAG, "setUninstallBlocked($pkg) refused", t)
            }
        }
        return done
    }

    /**
     * Device-admin state note.
     *
     * Honest limitation: the public DevicePolicyManager API exposes `isAdminActive` /
     * `removeActiveAdmin` but **no** way for a *third party* to re-activate somebody else's admin
     * (there is no public `setActiveAdmin`/`addActiveAdmin` in the SDK — verified against
     * android-37.2), and writing it needs the signature-only CHANGE_COMPONENT_ENABLED_STATE for
     * the component. So this reports the state truthfully and points at the only userland path
     that do work: Pinardin's own app re-registers its admin when it launches.
     */
    fun adminNote(context: Context): String? {
        if (isPinardinAdminActive(context)) return null
        val listed = try {
            context.getSystemService(DevicePolicyManager::class.java)?.activeAdmins
                ?.any { it.packageName == Pinardin.PACKAGE } == true
        } catch (t: Throwable) {
            false
        }
        return if (listed) "device-admin listed but not active — launch the child app"
        else "device-admin not registered — launch the child app to re-register"
    }

    // ------------------------------------------------------------------ helpers

    private fun putInt(
        what: String, key: String, value: Int, context: Context,
        changed: MutableList<String>, blocked: MutableList<String>, tier: Tier
    ): Boolean = try {
        val ok = Settings.Secure.putInt(context.contentResolver, key, value)
        if (ok) changed += "$what rewritten (${tier.label})" else blocked += "$what write rejected"
        ok
    } catch (se: SecurityException) {
        blocked += "$what denied (${se.javaClass.simpleName})"
        false
    } catch (t: Throwable) {
        blocked += "$what failed (${t.javaClass.simpleName})"
        false
    }

    private fun putString(
        what: String, key: String, value: String, context: Context,
        changed: MutableList<String>, blocked: MutableList<String>, tier: Tier
    ): Boolean = try {
        val ok = Settings.Secure.putString(context.contentResolver, key, value)
        if (ok) changed += "$what rewritten (${tier.label})" else blocked += "$what write rejected"
        ok
    } catch (se: SecurityException) {
        blocked += "$what denied (${se.javaClass.simpleName})"
        false
    } catch (t: Throwable) {
        blocked += "$what failed (${t.javaClass.simpleName})"
        false
    }
}