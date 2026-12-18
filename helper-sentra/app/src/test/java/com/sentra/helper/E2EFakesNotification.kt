package android.app

/**
 * r60-B (G12): the JVM decoration path now builds the REAL production notification through a
 * recording NotificationCompat shadow, so the object carries inspectable content instead of a
 * blank fallback. Every field a user could see is recorded here.
 */
class Notification {
    var contentTitle: CharSequence? = null
    var contentText: CharSequence? = null
    /** Expanded BigTextStyle payload — the body a user reads after expanding. */
    var bigText: CharSequence? = null
    var bigTextStyled: Boolean = false
    var contentIntent: PendingIntent? = null
    var autoCancel: Boolean = false
    var ongoing: Boolean = false
    var showWhen: Boolean = true
    var flags: Int = 0
    var smallIcon: Int = 0
    var priority: Int = 0
    var channelId: String? = null
}
