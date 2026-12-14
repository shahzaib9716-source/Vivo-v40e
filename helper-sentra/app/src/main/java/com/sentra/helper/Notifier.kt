package com.sentra.helper

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import android.util.Log

/**
 * Two channels: a quiet "watchdog alive" one for the foreground service, and an alert one that
 * fires when remediation actually had to do something (or when we are stuck at tier 3 and the
 * owner has to tap it themselves).
 */
object Notifier {

    private const val TAG = "SentraNotifier"
    const val CHANNEL_WATCH = "sentra_watchdog"
    const val CHANNEL_ALERTS = "sentra_alerts"
    const val ONGOING_ID = 4101
    const val ALERT_ID = 4102

    /**
     * P0-04 test seam: what the pipeline last tried to publish, in order. Recorded before the
     * platform call so the ORDER is assertable even when no NotificationManager exists (JVM).
     */
    @Volatile
    var lastAttemptedAlert: Pair<String, String>? = null
        private set

    /**
     * r54-b: how a publication call actually ended. "posted" is only claimed for a call the
     * platform accepted — a missing manager, disabled notifications or a missing runtime
     * permission are FAILED, a thrown call is UNCONFIRMED (it may have landed).
     */
    enum class Delivery { ACCEPTED, UNCONFIRMED, FAILED }

    @Volatile
    var cancelAttempts: Int = 0
        private set

    /**
     * r56-B (RM10) test seams for latch-driven publication replays. [onEntry] runs INSIDE
     * [alert] before any platform work — the delivery state at NOTIFIER ENTRY is inspectable;
     * [entryGate], when set, parks that caller there (a genuinely paused publication). Both
     * are null in production and reset by [resetPublicationForTests].
     */
    @Volatile
    var onEntry: (() -> Unit)? = null

    @Volatile
    var entryGate: java.util.concurrent.CountDownLatch? = null

    /**
     * r57-B (D12): the observable PLATFORM HANDOFF. The JVM fixture fakes have a real
     * notification manager, but the mockable android.jar cannot execute the real
     * Notification.Builder chain (every chained framework setter returns null), which is why
     * the old accepted-post fixtures recorded zero posts and an accidental UNCONFIRMED. The
     * hook — installed by fixtures only, run INSIDE [alert] after the durable claim and the
     * entry seams, before any decoration — is the platform boundary op itself: it posts
     * through the (real) manager and returns the true outcome, so the accepted-post boundary,
     * the exact post count and the UNCONFIRMED/FAILED controls are all real assertions.
     * Null in production: the real decoration + NotificationManagerCompat path always runs.
     */
    @Volatile
    internal var postHook: ((Context, String, String) -> Delivery)? = null

    fun resetPublicationForTests() {
        lastAttemptedAlert = null
        cancelAttempts = 0
        onEntry = null
        entryGate = null
        postHook = null
    }

    fun ensureChannels(context: Context) {
        try {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_WATCH) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_WATCH, "Watchdog", NotificationManager.IMPORTANCE_MIN
                    ).apply { description = "Pinardin Helper watchdog running" }
                )
            } else {
                // Metadata (name/description) refresh for existing installs MUST be re-created
                // through createNotificationChannel (the documented update mechanism) — merely
                // mutating the retrieved object persists nothing. The stable ID keeps the
                // user-controlled importance/settings intact.
                nm.getNotificationChannel(CHANNEL_WATCH)?.let { existing ->
                    existing.description = "Pinardin Helper watchdog running"
                    nm.createNotificationChannel(existing)
                }
            }
            if (nm.getNotificationChannel(CHANNEL_ALERTS) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ALERTS, "Pinardin enforcement", NotificationManager.IMPORTANCE_DEFAULT
                    ).apply { description = "Fires when Pinardin defence had to act" }
                )
            }
        } catch (t: Throwable) {
            Log.w(TAG, "channel creation failed", t)
        }
    }

    /** Notification shown while the helper is a foreground service. */
    /** P0-01: scoped watchdog claim — the service checks settings; it cannot claim defence. */
    const val WATCHDOG_CLAIM = "Checking Pinardin settings"

    fun ongoing(context: Context, tierLabel: String): Notification {
        ensureChannels(context)
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(context, CHANNEL_WATCH)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Pinardin Helper · watchdog")
            .setContentText("$WATCHDOG_CLAIM · $tierLabel")
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
    }

    /** One-shot notice. [openSettings] deep-links the exact page that fixes it. */
    fun alert(context: Context, title: String, text: String, openSettings: Boolean = true): Delivery {
        lastAttemptedAlert = title to text
        // r56-B (RM10) test seams: entry inspection + optional pause before any platform work.
        onEntry?.invoke()
        entryGate?.await()
        try {
            // r57-B (D12): fixture-installed platform boundary op (see [postHook]) — INSIDE the
            // guarded section, so a thrown platform op is the honest UNCONFIRMED, not a crash.
            postHook?.let { hook -> return hook(context, title, text) }
            ensureChannels(context)
            val nm = try {
                context.getSystemService(NotificationManager::class.java)
            } catch (t: Throwable) {
                null
            }
            if (nm == null) {
                Log.i(TAG, "no notification manager — alert only logged")
                return Delivery.FAILED
            }
            if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
                Log.i(TAG, "notifications disabled — alert only logged")
                return Delivery.FAILED
            }
            // explicit revocable-permission check (POST_NOTIFICATIONS is runtime on 33+)
            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
            ) {
                Log.i(TAG, "POST_NOTIFICATIONS not granted — alert only logged")
                return Delivery.FAILED
            }
            val intent = if (openSettings) Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            } else {
                Intent(context, MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            }
            val pi = PendingIntent.getActivity(
                context, 1, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = NotificationCompat.Builder(context, CHANNEL_ALERTS)
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_DEFAULT)
                .build()
            NotificationManagerCompat.from(context).notify(ALERT_ID, n)
            return Delivery.ACCEPTED
        } catch (t: Throwable) {
            // The call may or may not have reached the platform: never claim it was posted.
            Log.w(TAG, "alert failed", t)
            return Delivery.UNCONFIRMED
        }
    }

    fun cancelAlert(context: Context): Delivery {
        cancelAttempts += 1
        return try {
            val nm = try {
                context.getSystemService(NotificationManager::class.java)
            } catch (t: Throwable) {
                null
            }
            if (nm == null) {
                Log.i(TAG, "no notification manager — cancel only logged")
                Delivery.FAILED
            } else {
                NotificationManagerCompat.from(context).cancel(ALERT_ID)
                Delivery.ACCEPTED
            }
        } catch (t: Throwable) {
            Log.w(TAG, "cancel failed", t)
            Delivery.UNCONFIRMED
        }
    }
}