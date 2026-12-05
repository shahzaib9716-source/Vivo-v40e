package com.haven.installer

/**
 * Intent extras shared by the installer components.
 *
 * The download URL and its expected SHA-256 (64 hex characters) are delivered
 * to [MainInstallerActivity] as intent extras; nothing is hard-coded here so a
 * launcher can configure the installer per release.
 */
object InstallContract {
    const val EXTRA_APK_URL = "com.haven.installer.extra.APK_URL"
    const val EXTRA_APK_SHA256 = "com.haven.installer.extra.APK_SHA256"
    const val EXTRA_CHILD_PACKAGE = "com.haven.installer.extra.CHILD_PACKAGE"

    const val DEFAULT_CHILD_PACKAGE = "com.haven.familysafety.child"

    /** Pairing handoff keys appended to the child app's launch intent. */
    const val EXTRA_PAIRING_CODE = "code"
    const val EXTRA_PAIRING_SESSION = "session"
}