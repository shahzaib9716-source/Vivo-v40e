package android.app

/**
 * r59-B (F11): the mockable JVM jar cannot construct a framework Notification, so the unit
 * suite provides the object the decoration fallback returns. On device the real Notification
 * is built by NotificationCompat and passed to the platform unchanged.
 */
class Notification {
    var contentTitle: CharSequence? = null
    var contentText: CharSequence? = null
    var flags: Int = 0
    var smallIcon: Int = 0
    var priority: Int = 0
    var channelId: String? = null
}
