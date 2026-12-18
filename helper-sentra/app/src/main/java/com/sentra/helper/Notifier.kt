package com.sentra.helper

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.annotation.ChecksSdkIntAtLeast
import androidx.core.app.NotificationCompat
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
     * r59-B (F11): the production handoff record — the id, text AND notification object that
     * actually crossed to the platform. Tests assert THIS against the frozen stored report; they
     * no longer supply the id or payload through a hook.
     */
    data class PostedAlert(
        val id: Int,
        val title: String,
        val text: String,
        val openSettings: Boolean,
        val notification: Notification
    )
    @Volatile
    var lastPosted: PostedAlert? = null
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
     * r57-B (D12) → r58-B (E10): the observable PLATFORM HANDOFF. The hook sits exactly where
     * the notify call sits — at the END, after the eligibility checks (manager, allow-state,
     * POST_NOTIFICATIONS) and after the decoration was attempted. A hook can therefore no
     * longer "accept" a post that the real path would have refused, and the FAILED/UNCONFIRMED
     * mapping is still exercised around it. Null in production.
     */
    @Volatile
    internal var postHook: ((Context, Int, Notification, String, String) -> Delivery)? = null

    /**
     * r59-B (F11): decoration seam. Null = the real NotificationCompat builder. A seam returning
     * null (or throwing) is a DECORATION failure and yields UNCONFIRMED before [postHook].
     */
    @Volatile
    internal var decorateForTests: ((Context, String, String, Boolean) -> Notification?)? = null

    /**
     * r58-B (E10): the SDK level the POST_NOTIFICATIONS guard must assume. The mockable JVM
     * jar reports SDK_INT 0, so the runtime-permission branch would otherwise never run in a
     * fixture. Null = the real [android.os.Build.VERSION.SDK_INT].
     */
    @Volatile
    internal var sdkIntForTests: Int? = null

    fun resetPublicationForTests() {
        lastAttemptedAlert = null
        lastPosted = null
        cancelAttempts = 0
        onEntry = null
        entryGate = null
        postHook = null
        decorateForTests = null
        sdkIntForTests = null
    }

    @ChecksSdkIntAtLeast(api = 33)
    private fun requiresNotificationPermission(): Boolean =
        (sdkIntForTests ?: android.os.Build.VERSION.SDK_INT) >= 33

    /**
     * Whether this app may post at all: the runtime guard is explicit because
     * POST_NOTIFICATIONS is revocable on 33+ (a bare notify() would be a no-op we recorded as
     * accepted). Extracted so the fixture can drive it at a chosen SDK level.
     */
    internal fun postPermissionGranted(context: Context): Boolean {
        if (!requiresNotificationPermission()) return true
        return context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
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
    // POST_NOTIFICATIONS is checked above via postPermissionGranted(); lint cannot follow the
    // helper, and the SDK-int seam keeps that check testable off-device.
    /**
     * r61-B (H6): the handoff fence. The latch [onEntry]/[entryGate] still runs BEFORE the
     * fence so a paused publisher is observable, but the fence callback serializes ordering
     * revalidation → platform handoff → acknowledgement. A fence returning null means the
     * claim was superseded before handoff: nothing reaches the platform.
     */
    @SuppressLint("MissingPermission")
    fun alert(context: Context, title: String, text: String, openSettings: Boolean = true): Delivery =
        alertFenced(context, title, text, openSettings, null) ?: Delivery.FAILED

    @SuppressLint("MissingPermission")
    internal fun alertFenced(
        context: Context,
        title: String,
        text: String,
        openSettings: Boolean,
        fence: ((() -> Delivery) -> Delivery?)?
    ): Delivery? {
        // r56-B (RM10) test seams: entry inspection + optional pause before any platform work.
        onEntry?.invoke()
        entryGate?.await()
        val handoff = { deliverAlert(context, title, text, openSettings) }
        return if (fence == null) handoff() else fence(handoff)
    }

    @SuppressLint("MissingPermission")
    private fun deliverAlert(context: Context, title: String, text: String, openSettings: Boolean): Delivery {
        lastAttemptedAlert = title to text
        try {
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
            // The manager is already in hand — ask IT (that is all the compat wrapper does), so
            // the check stays real on device and exercisable by the fixture.
            val allowed = try {
                nm.areNotificationsEnabled()
            } catch (t: Throwable) {
                // An unreadable probe must not swallow the alert: fall through to the post.
                Log.w(TAG, "notification allow-state unreadable", t)
                true
            }
            if (!allowed) {
                Log.i(TAG, "notifications disabled — alert only logged")
                return Delivery.FAILED
            }
            // explicit revocable-permission check (POST_NOTIFICATIONS is runtime on 33+)
            if (!postPermissionGranted(context)) {
                Log.i(TAG, "POST_NOTIFICATIONS not granted — alert only logged")
                return Delivery.FAILED
            }
            // Decoration is ATTEMPTED before ANY acceptance seam, so a decoration failure is
            // an honest UNCONFIRMED and no hook can accept a notification that was never built.
            val decorator = decorateForTests
            val decorated = try {
                if (decorator != null) decorator(context, title, text, openSettings)
                else buildAlert(context, title, text, openSettings)
            } catch (t: Throwable) {
                Log.w(TAG, "alert could not be decorated", t)
                // r60-B (G12): NO blank-notification substitute. A decoration that failed (or
                // returned nothing) is UNCONFIRMED — the platform must never receive an empty
                // object that only LOOKS like a delivered alert.
                null
            }
            val n = decorated ?: return Delivery.UNCONFIRMED
            // The acceptance seam sees the PRODUCTION-selected id and real Notification.
            val hook = postHook
            if (hook != null) {
                val decided = try {
                    hook(context, ALERT_ID, n, title, text)
                } catch (t: Throwable) {
                    Log.w(TAG, "alert handoff refused", t)
                    return Delivery.UNCONFIRMED
                }
                if (decided != Delivery.ACCEPTED) return decided
            }
            nm.notify(ALERT_ID, n)
            lastPosted = PostedAlert(ALERT_ID, title, text, openSettings, n)
            return Delivery.ACCEPTED
        } catch (t: Throwable) {
            // The call may or may not have reached the platform: never claim it was posted.
            Log.w(TAG, "alert failed", t)
            return Delivery.UNCONFIRMED
        }
    }

    /** The decoration chain, in its own function so the handoff can follow it. */
    private fun buildAlert(
        context: Context, title: String, text: String, openSettings: Boolean
    ): Notification? {
        val intent = if (openSettings) Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(context, MainActivity::class.java).apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
        }
        val pi = PendingIntent.getActivity(
            context, 1, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // r60-B (G12): exactly the decorated object, or null. The old `blankNotification()`
        // fallback made a builder failure indistinguishable from a delivered alert.
        return NotificationCompat.Builder(context, CHANNEL_ALERTS)
            .setSmallIcon(android.R.drawable.stat_sys_warning)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .build()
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
                // The manager is in hand; cancel through it directly (the compat wrapper only
                // forwards to the same call, and this keeps the platform handoff observable).
                nm.cancel(ALERT_ID)
                Delivery.ACCEPTED
            }
        } catch (t: Throwable) {
            Log.w(TAG, "cancel failed", t)
            Delivery.UNCONFIRMED
        }
    }
}