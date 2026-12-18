package androidx.core.app

import android.app.Notification
import android.app.PendingIntent
import android.content.Context

/**
 * r60-B (G12): a RECORDING NotificationCompat shadow. Production's own builder chain runs
 * unchanged against it on the JVM, so the exact Notification handed to the platform carries
 * the title, body, expanded text, tap destination and flags the production setters chose.
 * Mutating any one of those setters (wrong title, wrong body, dropped style) now fails tests.
 */
object NotificationCompat {
    const val PRIORITY_MIN: Int = -2
    const val PRIORITY_DEFAULT: Int = 0

    /** Mirrors the real hierarchy: Builder.setStyle takes the Style BASE type. */
    open class Style

    class BigTextStyle : Style() {
        internal var text: CharSequence? = null
        fun bigText(text: CharSequence?): BigTextStyle {
            this.text = text
            return this
        }
    }

    class Builder(context: Context, val channelId: String) {
        private val n = Notification()
        private var style: Style? = null

        init {
            n.channelId = channelId
        }

        fun setSmallIcon(icon: Int): Builder { n.smallIcon = icon; return this }
        fun setContentTitle(title: CharSequence?): Builder { n.contentTitle = title; return this }
        fun setContentText(text: CharSequence?): Builder { n.contentText = text; return this }
        fun setStyle(style: Style?): Builder { this.style = style as? BigTextStyle; return this }
        fun setContentIntent(pi: PendingIntent?): Builder { n.contentIntent = pi; return this }
        fun setAutoCancel(autoCancel: Boolean): Builder { n.autoCancel = autoCancel; return this }
        fun setOngoing(ongoing: Boolean): Builder { n.ongoing = ongoing; return this }
        fun setShowWhen(showWhen: Boolean): Builder { n.showWhen = showWhen; return this }
        fun setPriority(priority: Int): Builder { n.priority = priority; return this }

        fun build(): Notification {
            (style as? BigTextStyle)?.let {
                n.bigText = it.text
                n.bigTextStyled = true
            }
            return n
        }
    }
}
