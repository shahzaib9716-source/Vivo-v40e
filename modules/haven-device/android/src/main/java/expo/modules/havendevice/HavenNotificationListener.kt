package expo.modules.havendevice

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.app.NotificationChannel
import android.app.NotificationManager
import android.service.notification.StatusBarNotification
import android.util.Base64
import java.util.ArrayDeque

/**
 * HavenNotificationListener — mirrors the child's notifications the way the parent's
 * notification screen shows them (Pinardin's "Child's received notifications").
 *
 * Buffer-only by design: nothing leaves the device until HavenDeviceModule.drainMonitoring()
 * is pulled by the JS layer, which batches it into Firestore under the family the device is
 * linked to. Caps keep memory flat no matter how chatty the phone is.
 */
class HavenNotificationListener : NotificationListenerService() {

    override fun onListenerConnected() {
        active = this
        promoteProcess()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null || sbn.packageName == packageName) return
        val extras = sbn.notification?.extras ?: return
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.take(120) ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.take(400) ?: ""
        if (title.isBlank() && text.isBlank()) return
        // Conversation-level content (bundled chat notifications) rides in EXTRA_BIG_TEXT.
        val big = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.take(400) ?: ""
        val body = (if (big.length > text.length) big else text)
        synchronized(lock) {
            if (buffer.size >= CAP) buffer.pollFirst()
            buffer.addLast(
                mapOf(
                    "kind" to "notif",
                    "pkg" to sbn.packageName,
                    "title" to title,
                    "text" to body,
                    "postedAt" to sbn.postTime,
                    "hit" to MonitorWordlist.hit("$title $body"),
                )
            )
        }
    }

    override fun onDestroy() {
        if (active === this) active = null
        super.onDestroy()
    }

    companion object {
        private const val CAP = 200
        private val lock = Any()
        private val buffer = ArrayDeque<Map<String, Any?>>()
        @Volatile private var active: HavenNotificationListener? = null

        /** Connected and live (settings shows it enabled does not mean it is rebound yet). */
        fun isConnected(): Boolean = active != null

        fun drain(): List<Map<String, Any?>> =
            synchronized(lock) { val out = buffer.toList(); buffer.clear(); out }

        fun peekCount(): Int = synchronized(lock) { buffer.size }
    }

    private fun promoteProcess() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel("haven_mirror", "Haven status", NotificationManager.IMPORTANCE_MIN)
        )
    }
}

/**
 * The watched-words list the two collectors match against. Set from JS
 * (configureMonitor(words)) — the same list the parent manages in settings; empty list means
 * collect-only, no highlighting.
 */
object MonitorWordlist {
    private val lock = Any()
    private var terms: List<String> = emptyList()

    fun set(raw: Iterable<String>) = synchronized(lock) {
        terms = raw.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.take(60)
    }

    fun hit(text: String): Boolean = synchronized(lock) {
        if (terms.isEmpty()) return false
        val hay = text.lowercase()
        terms.any { hay.contains(it) }
    }

    fun size(): Int = synchronized(lock) { terms.size }
}

/** Base64 helper shared with the typed-text buffer for compact prefs (future persistence). */
internal fun ByteArray.b64(): String = Base64.encodeToString(this, Base64.NO_WRAP)
