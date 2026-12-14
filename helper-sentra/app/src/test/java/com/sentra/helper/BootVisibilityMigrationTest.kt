package com.sentra.helper

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-05 upgrade migration on the path that actually runs after an APK replacement: the boot /
 * MY_PACKAGE_REPLACED receiver. It must restore a hidden launcher entry with
 *  - the old icon already gone from the launcher,
 *  - notifications fully off (no notification service at all),
 *  - no watchdog service able to start,
 *  - and no development tooling involved.
 *
 * The visibility restore happens FIRST, so a failing pass cannot swallow it.
 */
class BootVisibilityMigrationTest {

    private fun hiddenInstall() = android.content.Context().apply {
        packageManager.componentState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        // Old-world state: no ongoing notification, no reachable notification service.
        notifications = null
    }

    @Test
    fun `upgrade restores a hidden entry without notifications or watchdog`() {
        val c = hiddenInstall()

        BootReceiver().bootstrap(c, "android.intent.action.MY_PACKAGE_REPLACED")

        assertEquals(
            "the alias must be visible again",
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            c.packageManager.componentState
        )
        assertTrue(
            "exactly one visibility write, before anything else",
            1 == c.packageManager.componentWrites.size
        )
    }

    @Test
    fun `a second upgrade boot writes nothing`() {
        val c = hiddenInstall()
        BootReceiver().bootstrap(c, "android.intent.action.BOOT_COMPLETED")
        BootReceiver().bootstrap(c, "android.intent.action.BOOT_COMPLETED")
        assertEquals(1, c.packageManager.componentWrites.size)
    }

    @Test
    fun `a clean install boots without any visibility write`() {
        val c = android.content.Context()
        BootReceiver().bootstrap(c, "android.intent.action.BOOT_COMPLETED")
        assertEquals(0, c.packageManager.componentWrites.size)
    }

    @Test
    fun `visibility is restored even when the platform notification manager throws`() {
        val c = hiddenInstall()
        c.notificationServiceThrows = true
        BootReceiver().bootstrap(c, "android.intent.action.MY_PACKAGE_REPLACED")
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            c.packageManager.componentState
        )
    }
}
