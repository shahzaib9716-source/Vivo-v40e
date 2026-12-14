package android.app

/**
 * Notification service double. The SDK class has no public constructor and cannot be subclassed,
 * so this source shadow stands in for it on the unit-test classpath.
 */
class NotificationManager {
    /** Notifications allowed for the app at the OS level. */
    var enabled: Boolean = true
    /** Importance of the ALERTS channel; null = the channel does not exist (yet). */
    var alertImportance: Int? = null
    /** Posts/cancels actually handed to the platform. */
    var posted: Int = 0
    var cancelled: Int = 0

    fun areNotificationsEnabled(): Boolean = enabled

    fun getNotificationChannel(id: String): NotificationChannel? =
        alertImportance?.let { NotificationChannel(id, "channel", it) }

    fun createNotificationChannel(channel: NotificationChannel) {}

    fun notify(id: Int, notification: Notification?) { posted++ }

    fun cancel(id: Int) { cancelled++ }

    companion object {
        const val IMPORTANCE_NONE = 0
        const val IMPORTANCE_MIN = 1
        const val IMPORTANCE_LOW = 2
        const val IMPORTANCE_DEFAULT = 3
        const val IMPORTANCE_HIGH = 4
    }
}
