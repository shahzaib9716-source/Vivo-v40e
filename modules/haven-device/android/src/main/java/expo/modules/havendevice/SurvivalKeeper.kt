package expo.modules.havendevice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.BackoffPolicy
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit

/**
 * SurvivalKeeper — the "immortal heart" of the child side.
 *
 * Every 15 minutes (and immediately after boot / app update / a11y unbind) this verifies the
 * three pillars and fixes what it can on its own:
 *   1. Accessibility service enabled  → if off, emit event the UI turns into the amber fix-card.
 *   2. Battery exemption              → informational; UI prompts when missing.
 *   3. Keeper liveness itself         → WorkManager guarantees; we just record the heartbeat.
 *
 * Results go through HavenDeviceModule's event bus so the child-home checklist reacts live,
 * and (Phase 2) into Firestore `live/status.survival` for the parent dashboard.
 */
object SurvivalKeeper {

    private const val PERIODIC = "haven_survival_periodic"
    private const val NOW = "haven_survival_now"

    fun ensureScheduled(ctx: Context) {
        val wm = WorkManager.getInstance(ctx)
        wm.enqueueUniquePeriodicWork(
            PERIODIC,
            ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<SurvivalWorker>(15, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 1, TimeUnit.MINUTES)
                .build(),
        )
    }

    fun enqueueNow(ctx: Context, reason: String) {
        WorkManager.getInstance(ctx).enqueueUniqueWork(
            "$NOW:$reason",
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<SurvivalWorker>()
                .setInputData(androidx.work.Data.Builder().putString("reason", reason).build())
                .build(),
        )
    }
}

class SurvivalWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        val app = applicationContext
        //pillar 3: keep ourselves scheduled even if someone cleared WorkManager.
        SurvivalKeeper.ensureScheduled(app)

        val status = HavenA11yService.snapshot(app)
        val lostA11y = status["accessibility"] != true

        // Logcat breadcrumb + (P2) Firestore survival_report. Cheap local truth first.
        // Static bridge (set in OnCreate) so workers can talk to JS without holding a module ref.
        if (lostA11y) {
            HavenDeviceModule.emitter?.invoke(
                "onSurvivalLost",
                mapOf("reason" to (inputData.getString("reason") ?: "periodic"))
            )
        } else {
            HavenDeviceModule.emitter?.invoke("onSurvivalOk", null)
        }
        return Result.success()
    }
}

/** Fires on BOOT_COMPLETED and MY_PACKAGE_REPLACED so a reboot never leaves Haven blind. */
class HavenSelfCheckReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.LOCKED_BOOT_COMPLETED" -> {
                SurvivalKeeper.ensureScheduled(context)
                SurvivalKeeper.enqueueNow(context, reason = intent.action.orEmpty())
            }
        }
    }
}
