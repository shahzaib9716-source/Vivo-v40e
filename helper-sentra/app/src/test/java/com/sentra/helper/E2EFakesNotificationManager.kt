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

    /**
     * r58-B (E10): every platform op in order, with its identity ("notify:4102" / "cancel:4102")
     * — a fixture can assert WHICH notification was attempted, and that a refused pass attempted
     * none, instead of only counting calls.
     */
    val ops: MutableList<String> = java.util.Collections.synchronizedList(ArrayList<String>())

    /** r58-B (E10): the ids posted and the payload each post carried (identity + content). */
    val postedIds: MutableList<Int> = java.util.Collections.synchronizedList(ArrayList<Int>())
    val postedPayloads: MutableList<Notification?> =
        java.util.Collections.synchronizedList(ArrayList<Notification?>())

    /** The notification object currently visible in the shared slot (null = cancelled). */
    @Volatile
    var current: Notification? = null

    fun areNotificationsEnabled(): Boolean = enabled

    fun getNotificationChannel(id: String): NotificationChannel? =
        alertImportance?.let { NotificationChannel(id, "channel", it) }

    fun createNotificationChannel(channel: NotificationChannel) {}

    fun notify(id: Int, notification: Notification?) {
        posted++
        ops += "notify:$id"
        postedIds += id
        postedPayloads += notification
        current = notification
    }

    fun cancel(id: Int) {
        cancelled++
        ops += "cancel:$id"
        current = null
    }

    companion object {
        const val IMPORTANCE_NONE = 0
        const val IMPORTANCE_MIN = 1
        const val IMPORTANCE_LOW = 2
        const val IMPORTANCE_DEFAULT = 3
        const val IMPORTANCE_HIGH = 4
    }
}
