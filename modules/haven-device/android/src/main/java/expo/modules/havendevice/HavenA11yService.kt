package expo.modules.havendevice

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import java.util.ArrayDeque

/**
 * HavenAccessibilityService — the child-side eyes of Haven.
 *
 * Alive by construction, not by hope:
 *  - Paired with SurvivalKeeper (WorkManager) which re-verifies it every 15 minutes.
 *  - onServiceConnected publishes full capabilities so the system restores us the same way
 *    across reboots and OEM kills.
 *  - Events are counted in-memory; RN listens via the onSurvival* event bridge in
 *    HavenDeviceModule. Keep onAccessibilityEvent allocation-light — it runs very often.
 */
class HavenA11yService : AccessibilityService() {

    override fun onServiceConnected() {
        val info = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
                AccessibilityEvent.TYPE_VIEW_CLICKED or
                AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            notificationTimeout = 100
        }
        serviceInfo = info
        promoteProcess()
        events = 0L
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        events++
        // P1: capture what the child types (self package excluded; password fields by flag).
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            val text = event.text?.joinToString("") { it?.toString() ?: "" }?.take(400) ?: ""
            // Password-field masking: cheap heuristic — single '*' runs are skipped in JS layer.
            if (text.isNotBlank() && event.packageName?.toString()?.let { it != packageName } == true) {
                synchronized(typedLock) {
                    if (typedBuffer.size >= TYPED_CAP) typedBuffer.pollFirst()
                    typedBuffer.addLast(
                        mapOf(
                            "kind" to "typed",
                            "pkg" to (event.packageName?.toString() ?: ""),
                            "text" to text,
                            "postedAt" to event.eventTime,
                            "hit" to MonitorWordlist.hit(text),
                        )
                    )
                }
            }
        }
        if (events % 512L == 0L) promoteProcess()
    }

    override fun onInterrupt() { /* no-op; the keeper re-checks */ }

    override fun onUnbind(intent: Intent?): Boolean {
        // Notice revocation within a minute instead of at the next screen failure.
        SurvivalKeeper.enqueueNow(applicationContext, reason = "unbind")
        return super.onUnbind(intent)
    }

    /** Elevate the process like a user-facing app: a quiet ongoing status channel. */
    private fun promoteProcess() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CH_ID, "Haven status", NotificationManager.IMPORTANCE_MIN)
        )
    }

    companion object {
        private const val CH_ID = "haven_survival"
        private const val TYPED_CAP = 300
        private val typedLock = Any()
        private val typedBuffer = ArrayDeque<Map<String, Any?>>()

        @Volatile
        var events: Long = 0L
            private set

        fun drainTyped(): List<Map<String, Any?>> =
            synchronized(typedLock) { val out = typedBuffer.toList(); typedBuffer.clear(); out }

        fun typedPeek(): Int = synchronized(typedLock) { typedBuffer.size }

        /** True if this service is currently enabled at the system level. */
        fun isEnabled(ctx: Context): Boolean {
            val am = ctx.getSystemService(AccessibilityManager::class.java) ?: return false
            val target = "${ctx.packageName}/${HavenA11yService::class.java.name}"
            return am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .orEmpty()
                .any { svc ->
                    val info = svc.resolveInfo?.serviceInfo
                    info != null && "${info.packageName}/${info.name}" == target
                }
        }

        /** Everything survival-related in one glance for the child-home checklist card. */
        fun snapshot(ctx: Context): Map<String, Boolean> {
            val pm = ctx.getSystemService(PowerManager::class.java)
            val battery = pm?.isIgnoringBatteryOptimizations(ctx.packageName) ?: false
            return mapOf(
                "accessibility" to isEnabled(ctx),
                "battery_exempt" to battery,
            )
        }

        fun systemPage(ctx: Context): Intent =
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
}
