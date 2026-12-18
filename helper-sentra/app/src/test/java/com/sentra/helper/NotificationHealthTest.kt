package com.sentra.helper

import android.app.NotificationManager
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-05: alert delivery must be reported as DISTINCT states inside the dashboard — permission
 * denied, notifications globally disabled, channel muted/blocked, posting failure, unknown
 * delivery — and never collapsed into one vague "notifications may be off".
 *
 * State derivation is pure so it can be asserted on the JVM; the platform reads are only the
 * four inputs.
 */
class NotificationHealthTest {

    @Test
    fun `every state has its own wording`() {
        val lines = NotificationHealth.State.values().map { NotificationHealth.line(it) }
        assertEquals("all states distinct", lines.size, lines.toSet().size)
        lines.forEach { assertTrue("non-empty wording", it.isNotBlank()) }
    }

    @Test
    fun `states are labelled distinctly`() {
        val labels = NotificationHealth.State.values().map { NotificationHealth.label(it) }
        assertEquals(labels.size, labels.toSet().size)
    }

    @Test
    fun `permission denial wins over every other cause`() {
        assertEquals(
            NotificationHealth.State.PERMISSION_DENIED,
            NotificationHealth.classify(
                permissionGranted = false,
                globallyEnabled = false,
                channelBlocked = true,
                delivery = PassJournal.DeliveryState.FAILED
            )
        )
    }

    @Test
    fun `globally disabled wins over channel and delivery`() {
        assertEquals(
            NotificationHealth.State.GLOBALLY_DISABLED,
            NotificationHealth.classify(
                permissionGranted = true,
                globallyEnabled = false,
                channelBlocked = true,
                delivery = PassJournal.DeliveryState.FAILED
            )
        )
    }

    @Test
    fun `a blocked channel is its own state`() {
        assertEquals(
            NotificationHealth.State.CHANNEL_BLOCKED,
            NotificationHealth.classify(
                permissionGranted = true,
                globallyEnabled = true,
                channelBlocked = true,
                delivery = PassJournal.DeliveryState.ACCEPTED
            )
        )
    }

    @Test
    fun `a failed post is reported as a failed post, not as a settings problem`() {
        val state = NotificationHealth.classify(true, true, false, PassJournal.DeliveryState.FAILED)
        assertEquals(NotificationHealth.State.POST_FAILED, state)
        assertNotEquals(NotificationHealth.State.UNKNOWN_DELIVERY, state)
    }

    @Test
    fun `an unconfirmed post is unknown delivery`() {
        assertEquals(
            NotificationHealth.State.UNKNOWN_DELIVERY,
            NotificationHealth.classify(true, true, false, PassJournal.DeliveryState.UNCONFIRMED)
        )
    }

    @Test
    fun `an attempted but unconfirmed post is unknown delivery`() {
        assertEquals(
            NotificationHealth.State.UNKNOWN_DELIVERY,
            NotificationHealth.classify(true, true, false, PassJournal.DeliveryState.ATTEMPTED)
        )
    }

    @Test
    fun `no alert yet is unknown delivery, never OK`() {
        assertEquals(
            NotificationHealth.State.UNKNOWN_DELIVERY,
            NotificationHealth.classify(true, true, false, PassJournal.DeliveryState.NONE)
        )
    }

    @Test
    fun `an accepted post is OK but still says accepted is not proof`() {
        val state = NotificationHealth.classify(true, true, false, PassJournal.DeliveryState.ACCEPTED)
        assertEquals(NotificationHealth.State.OK, state)
        val line = NotificationHealth.line(state)
        assertTrue("accepted must not claim the parent saw it", line.contains("not proof"))
    }

    @Test
    fun `an unreadable notification service is unknown delivery, not OK`() {
        val c = android.content.Context()
        c.deniedPermissions = emptySet()
        c.notificationServiceThrows = true
        assertEquals(NotificationHealth.State.UNKNOWN_DELIVERY, NotificationHealth.snapshot(c).state)
    }

    @Test
    fun `denied POST_NOTIFICATIONS is detected through the permission probe`() {
        val c = android.content.Context()
        c.deniedPermissions = setOf(android.Manifest.permission.POST_NOTIFICATIONS)
        atSdk(33) {
            assertEquals(NotificationHealth.State.PERMISSION_DENIED, NotificationHealth.snapshot(c).state)
        }
    }

    @Test
    fun `granted permission with notifications off reads globally disabled`() {
        val c = android.content.Context()
        c.deniedPermissions = emptySet()
        c.notifications = android.app.NotificationManager().apply { enabled = false }
        assertEquals(NotificationHealth.State.GLOBALLY_DISABLED, NotificationHealth.snapshot(c).state)
    }

    @Test
    fun `a muted alerts channel is reported as blocked`() {
        val c = android.content.Context()
        c.deniedPermissions = emptySet()
        c.notifications = android.app.NotificationManager().apply {
            alertImportance = android.app.NotificationManager.IMPORTANCE_NONE
        }
        assertEquals(NotificationHealth.State.CHANNEL_BLOCKED, NotificationHealth.snapshot(c).state)
    }

    @Test
    fun `a missing channel is not a blocked channel`() {
        val c = android.content.Context()
        c.deniedPermissions = emptySet()
        c.notifications = android.app.NotificationManager().apply { alertImportance = null }
        assertEquals(NotificationHealth.State.UNKNOWN_DELIVERY, NotificationHealth.snapshot(c).state)
    }

    @Test
    fun `notification wording never carries child content`() {
        for (state in NotificationHealth.State.values()) {
            val line = NotificationHealth.line(state).lowercase()
            assertFalse(line, line.contains("pinaguardian"))
            assertFalse(line, line.contains("screenshot"))
        }
    }

    private fun atSdk(sdk: Int, test: () -> Unit) {
        val previous = Notifier.sdkIntForTests
        try {
            Notifier.sdkIntForTests = sdk
            test()
        } finally {
            Notifier.sdkIntForTests = previous
        }
    }

    private val accepted = PassJournal.Delivery(7L, PassJournal.DeliveryState.ACCEPTED, 1)

    @Test
    fun `before Android 13 the dashboard never queries the notification permission`() {
        for (sdk in listOf(26, 32)) atSdk(sdk) {
            var reads = 0
            val c = object : Context() {
                override fun checkSelfPermission(permission: String): Int {
                    reads++
                    return -1
                }
            }
            val manager = NotificationManager().apply { alertImportance = 3 }
            c.notifications = manager
            assertTrue(Notifier.postPermissionGranted(c))
            assertEquals(NotificationHealth.State.OK, NotificationHealth.snapshot(c, accepted).state)
            manager.enabled = false
            assertEquals(NotificationHealth.State.GLOBALLY_DISABLED, NotificationHealth.snapshot(c, accepted).state)
            assertEquals("API $sdk should not query POST_NOTIFICATIONS", 0, reads)
        }
    }

    @Test
    fun `an unreadable runtime permission cannot turn a past acceptance into OK`() {
        for (sdk in listOf(33, 35, 37)) atSdk(sdk) {
            val c = object : Context() {
                override fun checkSelfPermission(permission: String): Int = throw SecurityException("unavailable")
            }
            val manager = NotificationManager().apply { alertImportance = 3 }
            c.notifications = manager
            val state = NotificationHealth.snapshot(c, accepted).state
            assertEquals("PERMISSION UNKNOWN", NotificationHealth.label(state))
            assertFalse(NotificationHealth.needsSettings(state))
            assertFalse(NotificationHealth.line(state).contains("OK"))
            manager.enabled = false
            assertEquals(NotificationHealth.State.GLOBALLY_DISABLED, NotificationHealth.snapshot(c, accepted).state)
            manager.enabled = true
            manager.alertImportance = NotificationManager.IMPORTANCE_NONE
            assertEquals(NotificationHealth.State.CHANNEL_BLOCKED, NotificationHealth.snapshot(c, accepted).state)
        }
    }

    @Test
    fun `a current denial outranks prior acceptance and a later grant clears the denial`() {
        for (sdk in listOf(33, 35, 37)) atSdk(sdk) {
            val c = Context().apply {
                notifications = NotificationManager().apply { alertImportance = 3 }
                deniedPermissions = setOf(android.Manifest.permission.POST_NOTIFICATIONS)
            }
            assertFalse(Notifier.postPermissionGranted(c))
            assertEquals(NotificationHealth.State.PERMISSION_DENIED, NotificationHealth.snapshot(c, accepted).state)
            c.deniedPermissions = emptySet()
            assertTrue(Notifier.postPermissionGranted(c))
            assertEquals(NotificationHealth.State.OK, NotificationHealth.snapshot(c, accepted).state)
        }
    }
}
