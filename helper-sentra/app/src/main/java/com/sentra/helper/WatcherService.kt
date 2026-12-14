package com.sentra.helper

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat

/**
 * Instant-detection watchdog.
 *
 * The 15-minute job is the safety net; this is the *reaction time*. Two things make Pinardin's
 * kill visible within a second instead of fifteen minutes:
 *
 *  1. a ContentObserver on the three Settings.Secure rows Vivo rewrites when it disables the
 *     service (`ENABLED_ACCESSIBILITY_SERVICES`, `accessibility_enabled`,
 *     `enabled_notification_listeners`) — this is the dependable stand-in for the nonexistent
 *     "ACCESSIBILITY_STATE_CHANGED" broadcast (there is no such public intent; only
 *     AccessibilityManager's in-process listener exists, so we register that too);
 *  2. dynamic broadcast receivers copied from Pinardin's own KidService: SCREEN_ON/OFF,
 *     USER_PRESENT (unlock = the moment OriginOS tends to finish its clean-up pass) and
 *     PACKAGE_REMOVED/ADDED/CHANGED with `package` scheme.
 *
 * Because Android 8+ does not deliver SCREEN_ON/OFF to manifest receivers reliably, those are
 * registered while this service is alive — and the service is deliberately a foreground service
 * so the Vivo cleaner cannot silently reap it during the vulnerable window (2 minutes after
 * every boot, extended while the screen is being used).
 */
class WatcherService : Service() {

    private lateinit var handler: Handler
    private val checkRunnable = Runnable { safeCheck("watcher") }
    private val stopRunnable = Runnable { stopSelf() }

    private val registered = mutableListOf<BroadcastReceiver>()
    private var settingsObserver: ContentObserver? = null
    private var a11yListener: AccessibilityManager.AccessibilityStateChangeListener? = null

    override fun onCreate() {
        super.onCreate()
        handler = Handler(Looper.getMainLooper())
        // r55/P0-05: the watchdog start is a start path too — a hidden entry is restored here,
        // before the notification (which may be muted or denied) is even attempted.
        SelfHide.ensureVisible(this)
        Notifier.ensureChannels(this)
        try {
            startForeground(Notifier.ONGOING_ID, Notifier.ongoing(this, Enforcer.tier(this).label))
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground failed", t)
        }

        armStop(STOP_AFTER_BOOT_MS)
        registerReceivers()
        registerSettingsObserver()
        registerA11yListener()
        // P0-04/M10: settle an interrupted check / unposted alert before the first new pass —
        // on the journal queue, so onCreate and the pass runnable never block on journal I/O.
        Remediation.recoverAsync(this)
        scheduleCheck("service-start")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        scheduleCheck("service-command")
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        try {
            registered.forEach { unregisterReceiver(it) }
        } catch (t: Throwable) {
            Log.w(TAG, "unregisterReceiver failed", t)
        }
        registered.clear()
        settingsObserver?.let {
            try {
                contentResolver.unregisterContentObserver(it)
            } catch (t: Throwable) {
                Log.w(TAG, "unregisterContentObserver failed", t)
            }
        }
        settingsObserver = null
        a11yListener?.let {
            try {
                getSystemService(AccessibilityManager::class.java)?.removeAccessibilityStateChangeListener(it)
            } catch (t: Throwable) {
                Log.w(TAG, "remove a11y listener failed", t)
            }
        }
        a11yListener = null
        handler.removeCallbacks(checkRunnable)
        handler.removeCallbacks(stopRunnable)
        super.onDestroy()
    }

    // ------------------------------------------------------------------ wiring

    private fun registerReceivers() {
        // Same filter Pinardin's KidService installs — proven there to catch the OEM's attack
        // surface (unlock, package churn, shutdown) plus its own package replacement.
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        addReceiver(screenFilter) {
            // user is looking at the phone → the check is most likely to be *correctable* now
            if (it?.action == Intent.ACTION_SCREEN_ON) armStop(STOP_AFTER_SCREEN_MS)
            val source = when (it?.action) {
                Intent.ACTION_USER_PRESENT -> "broadcast:user_present"
                Intent.ACTION_SCREEN_ON -> "broadcast:screen_on"
                else -> "broadcast:screen_off"
            }
            scheduleCheck(source)
        }

        val packageFilter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addAction(Intent.ACTION_PACKAGE_RESTARTED)
            addDataScheme("package")
        }
        addReceiver(packageFilter) { intent ->
            val pkg = intent?.data?.schemeSpecificPart
            if (pkg == Pinardin.PACKAGE || pkg == Self.PACKAGE) {
                scheduleCheck("broadcast:package:$pkg:${intent?.action?.substringAfterLast('_')}")
            }
        }
    }

    private fun addReceiver(filter: IntentFilter, onReceive: (Intent?) -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                try {
                    onReceive(intent)
                } catch (t: Throwable) {
                    Log.w(TAG, "receiver failed", t)
                }
            }
        }
        try {
            ContextCompat.registerReceiver(
                this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED
            )
            registered += receiver
        } catch (t: Throwable) {
            Log.w(TAG, "registerReceiver failed", t)
        }
    }

    private fun registerSettingsObserver() {
        try {
            val observer = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    scheduleCheck("observer:${uri?.lastPathSegment ?: "settings"}")
                }
            }
            val cr = contentResolver
            cr.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES),
                false, observer
            )
            cr.registerContentObserver(
                Settings.Secure.getUriFor(Settings.Secure.ACCESSIBILITY_ENABLED),
                false, observer
            )
            cr.registerContentObserver(
                Settings.Secure.getUriFor(Enforcer.SECURE_KEY_NOTIFICATION_LISTENERS),
                false, observer
            )
            settingsObserver = observer
        } catch (t: Throwable) {
            Log.w(TAG, "settings observer failed", t)
        }
    }

    private fun registerA11yListener() {
        try {
            val am = getSystemService(AccessibilityManager::class.java) ?: return
            val listener = AccessibilityManager.AccessibilityStateChangeListener {
                scheduleCheck("a11y_state_changed")
            }
            am.addAccessibilityStateChangeListener(listener)
            a11yListener = listener
        } catch (t: Throwable) {
            Log.w(TAG, "a11y listener failed", t)
        }
    }

    // ------------------------------------------------------------------ timing

    private fun scheduleCheck(source: String) {
        handler.removeCallbacks(checkRunnable)
        handler.postDelayed(checkRunnable, DEBOUNCE_MS)
        Log.d(TAG, "check scheduled: $source")
    }

    /** (Re)arm the self-stop so the service lives ≥2 min after boot / screen-on. */
    private fun armStop(delayMs: Long) {
        handler.removeCallbacks(stopRunnable)
        handler.postDelayed(stopRunnable, delayMs)
    }

    /** Main-looper safe: enqueues the pass instead of waiting for it (M10).
     *  r56-B (RM9a): ordinary service requests are NON-forced — the funnel's debounce coalesces
     *  the callback bursts, exactly like every other background trigger. */
    private fun safeCheck(source: String) {
        try {
            Remediation.request(this, source, force = false) { }
        } catch (t: Throwable) {
            Log.w(TAG, "check failed", t)
            EventLog.push(this, RingLog.line(System.currentTimeMillis(), source, "ERROR", t.javaClass.simpleName))
        }
    }

    companion object {
        private const val TAG = "SentraWatcher"

        /** Coalesce the burst of callbacks a single settings write produces. */
        private const val DEBOUNCE_MS = 700L

        /** Foreground window right after boot — the interval Vivo's cleaner attacks in. */
        const val STOP_AFTER_BOOT_MS = 120_000L

        /** Keep watching for another window after the screen lights up. */
        const val STOP_AFTER_SCREEN_MS = 120_000L

        /** Start from any context that may start a foreground service (boot, app launch). */
        fun start(context: Context) {
            try {
                ContextCompat.startForegroundService(context, Intent(context, WatcherService::class.java))
            } catch (t: Throwable) {
                // background-start restrictions: not fatal, the jobs still cover us
                Log.w(TAG, "startForegroundService refused (${t.javaClass.simpleName})")
            }
        }
    }
}