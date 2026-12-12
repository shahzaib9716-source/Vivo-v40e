package com.sentra.helper

/**
 * Three defensive tiers the helper runs on, from strongest to weakest:
 *
 *  1. DEVICE_OWNER     — `adb shell dpm set-device-owner com.sentra.helper/.DeviceOwnerReceiver`.
 *                        Silent writes to Settings.Secure + device-policy powers.
 *  2. SECURE_SETTINGS  — `adb shell pm grant com.sentra.helper android.permission.WRITE_SECURE_SETTINGS`.
 *                        Still a silent, one-line, one-tap setup (no accounts wiped, no owner
 *                        ceremony) — everything except the device-policy extras works.
 *  3. NOTIFY_ONLY      — no ADB at all: detect the kill, notify the owner, deep-link the exact
 *                        settings page, keep the heartbeat logs.
 */
enum class Tier(val label: String) {
    DEVICE_OWNER("Tier 1 · device-owner"),
    SECURE_SETTINGS("Tier 2 · WRITE_SECURE_SETTINGS"),
    NOTIFY_ONLY("Tier 3 · notify-only");

    /** True when this tier may write to Settings.Secure on its own. */
    val canWriteSecure: Boolean get() = this != NOTIFY_ONLY

    /** True when this tier may drive device-policy calls (uninstall block, admin re-activate). */
    val isDeviceOwner: Boolean get() = this == DEVICE_OWNER
}

/** Pure precedence logic so it can be unit-tested on the JVM without any Android class. */
object TierPolicy {
    fun pick(ownsDevice: Boolean, canWriteSecure: Boolean): Tier = when {
        ownsDevice -> Tier.DEVICE_OWNER
        canWriteSecure -> Tier.SECURE_SETTINGS
        else -> Tier.NOTIFY_ONLY
    }

    /** The one-liner shown in the UI that upgrades *this* helper to the given tier. */
    fun grantCommandFor(next: Tier): String? = when (next) {
        Tier.DEVICE_OWNER ->
            "adb shell dpm set-device-owner ${Self.PACKAGE}/${Self.ADMIN_CLASS}"
        Tier.SECURE_SETTINGS ->
            "adb shell pm grant ${Self.PACKAGE} android.permission.WRITE_SECURE_SETTINGS"
        else -> null
    }
}