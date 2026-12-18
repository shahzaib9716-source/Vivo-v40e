package com.sentra.helper

import android.app.Notification
import android.app.NotificationManager
import android.content.Intent
import android.provider.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * r60-B (review 57 G12): the decorated CONTENT is verified on the exact object the recording
 * manager receives, with the production-selected id. The blank-notification fallback is gone,
 * and each content mutation (wrong title, wrong body, dropped expanded text, empty object,
 * throwing decoration) is shown to be caught rather than silently accepted.
 */
class R60BNotificationContentTest : R60AHarness() {

    private fun manager(c: android.content.Context): NotificationManager =
        NotificationManager().also {
            c.grantedPermissions = c.grantedPermissions + "android.permission.POST_NOTIFICATIONS"
            c.notifications = it
        }

    /** The content contract, checked on the REAL object at the platform boundary. */
    private fun assertContent(
        n: Notification, title: String, body: String, openSettings: Boolean
    ) {
        assertEquals("title on the posted object", title, n.contentTitle)
        assertEquals("body on the posted object", body, n.contentText)
        assertEquals("expanded body on the posted object", body, n.bigText)
        assertTrue("the expanded style is really applied", n.bigTextStyled)
        assertTrue("an alert auto-cancels", n.autoCancel)
        assertEquals("the production alert channel", Notifier.CHANNEL_ALERTS, n.channelId)
        val destination = n.contentIntent?.intent
        assertNotNull("a tap destination is attached", destination)
        if (openSettings) {
            assertEquals("the tap opens the settings page that fixes the problem",
                Settings.ACTION_ACCESSIBILITY_SETTINGS, destination!!.action)
        } else {
            assertEquals("the tap returns to the activity",
                MainActivity::class.java, destination!!.targetClass)
        }
    }

    @Test
    fun `g12 - title, body, expanded text and destination ride the posted object`() {
        val c = ctx()
        val nm = manager(c)
        Notifier.sdkIntForTests = 33
        assertEquals(Notifier.Delivery.ACCEPTED,
            Notifier.alert(c, "Pinardin exact title", "exact body text", openSettings = true))
        assertEquals(listOf(Notifier.ALERT_ID), nm.postedIds)
        assertContent(nm.postedPayloads.single()!!, "Pinardin exact title", "exact body text", true)
        // The same object is the one the production handoff recorded.
        assertEquals(nm.postedPayloads.single(), Notifier.lastPosted!!.notification)

        assertEquals(Notifier.Delivery.ACCEPTED,
            Notifier.alert(c, "second title", "second body", openSettings = false))
        assertContent(nm.postedPayloads.last()!!, "second title", "second body", false)
    }

    @Test
    fun `g12 - wrong content, an empty object and a throwing decoration are all caught`() {
        val c = ctx()
        val nm = manager(c)
        Notifier.sdkIntForTests = 33
        // A verifier at the acceptance seam, exactly like the recording-manager assertions:
        // it ACCEPTS only content that satisfies the whole contract.
        Notifier.postHook = { _, selectedId, n, title, text ->
            val correct = runCatching { assertContent(n, title, text, true) }.isSuccess
            if (selectedId == Notifier.ALERT_ID && correct) Notifier.Delivery.ACCEPTED
            else Notifier.Delivery.UNCONFIRMED
        }
        assertEquals("the unmutated production decoration passes the same verifier",
            Notifier.Delivery.ACCEPTED, Notifier.alert(c, "real title", "real body", true))

        Notifier.decorateForTests = { _, _, _, _ ->
            Notification().apply {                       // mutation: title/body swapped
                contentTitle = "real body"; contentText = "real title"; bigText = "real title"
            }
        }
        assertEquals("swapped title/body is detected by the content assertions",
            Notifier.Delivery.UNCONFIRMED, Notifier.alert(c, "real title", "real body", true))

        Notifier.decorateForTests = { _, _, _, _ -> Notification() }   // mutation: empty object
        assertEquals("an empty notification cannot pass as a delivered alert",
            Notifier.Delivery.UNCONFIRMED, Notifier.alert(c, "real title", "real body", true))

        Notifier.decorateForTests = { _, _, _, _ -> error("decoration exploded") }
        assertEquals(Notifier.Delivery.UNCONFIRMED, Notifier.alert(c, "real title", "real body", true))
        assertEquals("none of the rejected objects reached the platform",
            listOf(Notifier.ALERT_ID), nm.postedIds)
    }

    @Test
    fun `g12 - a decoration failure posts nothing at all`() {
        val c = ctx()
        val nm = manager(c)
        Notifier.sdkIntForTests = 33
        Notifier.decorateForTests = { _, _, _, _ -> null }
        assertEquals(Notifier.Delivery.UNCONFIRMED, Notifier.alert(c, "t", "b", false))
        assertEquals(0, nm.posted)
        assertNull(Notifier.lastPosted)
    }
}
