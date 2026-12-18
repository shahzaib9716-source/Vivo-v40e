package com.sentra.helper

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * r59-B (F12): the manual-completion UI effect gate. A submitted callback carries the exact
 * render stamp it was issued for; it may show its Toast and request a repaint ONLY while the
 * console lives AND that render is still the current generation. Destruction between submission
 * and main-thread delivery therefore produces neither effect.
 */
internal object ManualCompletion {
    fun deliver(
        workers: MainActivity.ConsoleWorkers,
        stamp: MainActivity.ConsoleWorkers.Stamp,
        message: String,
        showToast: (String) -> Unit,
        rerender: () -> Unit
    ): Boolean = workers.deliverIfCurrent(stamp) {
        showToast(message)
        rerender()
    }
}

/**
 * Status console for the helper. Answers, without guesswork:
 *   - which of the three tiers we are running on (and the exact adb line that upgrades it),
 *   - the live state of every Pinardin piece the helper defends,
 *   - which Vivo OEM screens actually resolve on THIS model,
 *   - the last [RingLog.CAP] enforcement events and who triggered them.
 */
class MainActivity : Activity() {

    private lateinit var root: LinearLayout
    /**
     * P0-04/m12 test seam: the notes produced by the LAST render, in order. Rebuilt per render
     * (an immutable snapshot) — it used to be one growing list that doubled on every repaint.
     */
    private var notes: List<String> = emptyList()
    val lastRenderedNotes: List<String> get() = notes
    /** The list the CURRENT render collects into (published to [lastRenderedNotes] at its end). */
    private var renderNotes: MutableList<String> = ArrayList()
    private val pad by lazy { (18 * resources.displayMetrics.density).toInt() }

    /**
     * r56-B (RM8): the COMPLETE immutable model of ONE render. Built on a worker thread — the
     * UI thread performs no health, journal or delivery reads at all (those used to block on
     * the journal lock under contention, and the durability/delivery/in-flight facts were
     * sampled at different instants). The UI thread only draws [ConsoleModel] fields.
     */
    internal data class ConsoleModel(
        val tier: Tier,
        val entry: SelfHide.Entry,
        val notifState: NotificationHealth.State,
        val health: Health,
        val uninstallBlockedTri: Boolean?,
        /** One locked journal snapshot: completion, history, count, stamp, delivery. */
        val dash: PassJournal.Dashboard,
        /** A matching completion exists in the journal — "recorded" may be claimed. */
        val recorded: Boolean,
        /**
         * r58-B (E9): the durability classification, carried through the model untouched. It is
         * fixed at build time from the ONE observation ([PassJournal.Dashboard.unsaved]);
         * rendering only formats it and never re-reads a lock of its own.
         */
        val tail: ConsoleDurability.Tail,
        /** Resolved OEM screens, in order; null target = not resolved by this check. */
        val screens: List<Pair<OemScreen, OemTarget?>>
    ) {
        /** Warning notes for the displayed pass — the ONE implementation, in [ConsoleDurability]. */
        val warnLines: List<String> get() = tail.warnLines(dash)
    }

    /**
     * r57-B (D10): the durability reconcile the MODEL builds from — pass-scoped resolution
     * against ONE journal observation, exposed pure so the scoping rules are testable
     * without an activity, a looper or the framework.
     */
    object ConsoleDurability {
        /** Decompose [dash]'s delivery against its own completion (see [ConsoleModel]). */
        fun of(dash: PassJournal.Dashboard): Tail {
            // r61-D (H11): chronology is decided ONLY between two actual positive identities in
            // the SAME snapshot. An unavailable identity is neutral, never check #0 and never
            // ordered against another pass.
            val deliveryId = dash.delivery.id
            val completedId = dash.completed?.id ?: 0L
            val bothPositive = deliveryId > 0L && completedId > 0L
            return Tail(
                deliveryPendingMatching = dash.delivery.pending &&
                    bothPositive && deliveryId == completedId,
                deliveryPendingNewer = dash.delivery.pending && deliveryId > 0L &&
                    (completedId <= 0L || deliveryId > completedId),
                deliveryOlder = dash.delivery.pending &&
                    bothPositive && deliveryId < completedId,
                // r59-B (F9): no duplicate tail flag — the dashboard's own matching-evidence fact is
                // authoritative and is read directly by warnLines.
                unsaved = dash.unsaved,
                durabilityUnconfirmed = dash.durabilityUnconfirmed
            )
        }

        /** The pass-scoped durability decomposition of ONE journal observation. */
        data class Tail(
            val deliveryPendingMatching: Boolean,
            val deliveryPendingNewer: Boolean,
            val deliveryOlder: Boolean,
            val unsaved: Boolean,
            val durabilityUnconfirmed: Boolean = false
        ) {
            /**
             * The warning notes for THIS decomposition — each fact its own line, so a pending
             * delivery never swallows the unsaved warning and vice versa. "recorded" is only
             * claimed on MATCHING completion evidence from the same observation; an unsaved
             * pass is named explicitly, and a store with no completion at all says so instead
             * of pointing at a nonexistent older check.
             */
            fun warnLines(dash: PassJournal.Dashboard): List<String> = buildList {
                val stateTxt = dash.delivery.state.name.lowercase()
                if (deliveryPendingMatching) {
                    add("⚠ Notification not confirmed ($stateTxt) — the result is still recorded.")
                } else if (deliveryPendingNewer) {
                    // r60-B (G10): verdict by the delivery pass's OWN classified evidence, never
                    // by ordering or by the absence of a completion payload in the display slot.
                    when (dash.deliveryEvidence) {
                        PassJournal.DeliveryEvidence.CONFIRMED_COMPLETION ->
                            add("⚠ Notification not confirmed ($stateTxt) — the result is still recorded.")
                        PassJournal.DeliveryEvidence.FINALIZED_WITHOUT_PAYLOAD ->
                            add("⚠ Notification not confirmed ($stateTxt) · check #${dash.delivery.id} " +
                                "IS on record (finalized); its report text is unavailable.")
                        PassJournal.DeliveryEvidence.UNREADABLE ->
                            add("⚠ Notification not confirmed ($stateTxt) · the durable record of check " +
                                "#${dash.delivery.id} could not be read.")
                        else ->
                            add("⚠ Notification not confirmed ($stateTxt) · Result not saved — check #" +
                                "${dash.delivery.id} never recorded its result.")
                    }
                } else if (deliveryOlder) {
                    // r59-B (F9): derive "recorded" from the delivery pass's OWN durable
                    // evidence, never from the absence of an unsaved mark. A superseded recorded
                    // completion gets neutral wording (its text is no longer shown).
                    val verdict = when (dash.deliveryEvidence) {
                        PassJournal.DeliveryEvidence.CONFIRMED_COMPLETION ->
                            "its result was recorded; its completion is no longer the one shown"
                        PassJournal.DeliveryEvidence.FINALIZED_WITHOUT_PAYLOAD ->
                            "its result IS on record (finalized); its report text is unavailable"
                        PassJournal.DeliveryEvidence.UNREADABLE ->
                            "its durable record could not be read"
                        else -> if (dash.unsavedPassId == dash.delivery.id) {
                            "its result is NOT recorded (that check never saved)"
                        } else {
                            "its result is NOT recorded (no durable completion for that check)"
                        }
                    }
                    add("⚠ Notification not confirmed ($stateTxt) for the EARLIER check #" +
                        "${dash.delivery.id} — $verdict.")
                } else if (dash.delivery.pending || dash.deliveryDiagnostic != null) {
                    // r61-D (H11): pending live claims and separated historical diagnostics
                    // with no comparable positive identity get neutral wording — never #0.
                    val diagnosticState = dash.deliveryDiagnostic?.state?.name?.lowercase()
                    add("⚠ Notification not confirmed (${diagnosticState ?: stateTxt}) — " +
                        "the check identity is unavailable.")
                }
                if (durabilityUnconfirmed) {
                    val subject = if (dash.unsavedPassId > 0L)
                        "check #${dash.unsavedPassId}" else "the last check"
                    add("⚠ Result durability unconfirmed (storage durability barrier failed) — " +
                        "$subject may or may not have persisted; storage did not confirm it.")
                } else if (unsaved) {
                    // No sentinel in the UI: -1 means "no durable identity", rendered as words.
                    val subject = if (dash.unsavedPassId > 0L)
                        "check #${dash.unsavedPassId}" else "the last check"
                    val completedId = dash.completed?.id ?: 0L
                    val chronology = when {
                        completedId <= 0L || dash.unsavedPassId <= 0L ->
                            "a completed check is shown below."
                        completedId > dash.unsavedPassId ->
                            "a newer completed check is shown below."
                        completedId < dash.unsavedPassId ->
                            "the last completed check below is older."
                        else ->
                            "a completed check is shown below."
                    }
                    add(
                        if (dash.completed == null) {
                            "⚠ Result not saved (storage unavailable) — $subject has no durable " +
                                "record and no completed check is on record."
                        } else {
                            "⚠ Result not saved (storage unavailable) — $subject is not recorded; " +
                                chronology
                        }
                    )
                }
            }
        }
    }

    /**
     * r57-B (lifecycle): ONE console worker PER ACTIVITY INSTANCE, created lazily and shut
     * down on [onDestroy]. Each recreated activity used to leak its executor thread (11 live
     * workers were observed) because `by lazy` on the single instance pinned the first
     * activity's queue forever. Callbacks submitted after destroy are counted and discarded —
     * a stale render never touches a dead activity.
     */
    internal class ConsoleWorkers(private val name: String) {
        private val lock = Any()
        private var executor: ExecutorService? = null
        /** r58-B (E11): the shutting-down executor stays observable until it terminates. */
        private var draining: ExecutorService? = null
        /** r58-B (E11): life counter — a callback from an older life is stale by definition. */
        private var epoch = 0
        /** r59-B (F12): per-render generation inside one life; older renders are stale too. */
        private var renderEpoch = 0

        /** r59-B (F12): one immutable guard token (life + render generation). */
        data class Stamp(val life: Int, val render: Int)
        /** Test/inspection counters: created executors, still-live ones, discarded callbacks. */
        var executorsCreated = 0
            private set
        var staleCallbacksDiscarded = java.util.concurrent.atomic.AtomicInteger(0)
            private set

        val liveExecutors: Int
            get() = synchronized(lock) { if (executor != null) 1 else 0 }

        val destroyed: Boolean
            get() = synchronized(lock) { shutdown }

        private var shutdown = false

        /** The life this caller is rendering for; pair with [isCurrent] before applying. */
        fun generation(): Int = synchronized(lock) { epoch }

        /** True while the console still lives AND [gen] is the current life. */
        fun isCurrent(gen: Int): Boolean = synchronized(lock) { !shutdown && gen == epoch }

        /** Begin a render: advances the render generation and returns its guard token. */
        fun newRender(): Stamp = synchronized(lock) {
            if (!shutdown) renderEpoch++
            Stamp(epoch, renderEpoch)
        }

        /** True only while the console lives AND [stamp] is the CURRENT render generation. */
        fun isCurrent(stamp: Stamp): Boolean = synchronized(lock) {
            !shutdown && stamp.life == epoch && stamp.render == renderEpoch
        }

        /** Run [effect] only for a current render; stale effects are counted and dropped. */
        fun deliverIfCurrent(stamp: Stamp, effect: () -> Unit): Boolean = synchronized(lock) {
            if (!shutdown && stamp.life == epoch && stamp.render == renderEpoch) {
                // Check and final effect are one lifetime generation decision: destroy() cannot
                // slip between the guard and the Toast/view application.
                effect()
                true
            } else {
                staleCallbacksDiscarded.incrementAndGet()
                false
            }
        }

        /** Submits [block]; false when the console is already destroyed (callback discarded). */
        fun post(block: () -> Unit): Boolean {
            val gen: Int
            val exec = synchronized(lock) {
                if (shutdown) {
                    staleCallbacksDiscarded.incrementAndGet()
                    return false
                }
                gen = epoch
                (executor ?: Executors.newSingleThreadExecutor { r ->
                    Thread(r, name).apply { isDaemon = true }
                }.also {
                    executor = it
                    executorsCreated++
                })
            }
            return try {
                // r58-B (E11): even a queued callback re-checks its life at RUN time — destroy
                // may have happened while it sat in the queue.
                exec.execute {
                    if (!isCurrent(gen)) {
                        staleCallbacksDiscarded.incrementAndGet()
                        return@execute
                    }
                    try {
                        block()
                    } catch (interrupted: InterruptedException) {
                        // shutdownNow interrupts a wait during destroy. A live worker's
                        // unexpected interruption must still reach its error handler.
                        if (isCurrent(gen)) throw interrupted
                        Thread.currentThread().interrupt()
                    }
                }
                true
            } catch (t: java.util.concurrent.RejectedExecutionException) {
                staleCallbacksDiscarded.incrementAndGet()
                false
            }
        }

        /** Cancel interruptible work and discard callbacks waiting in the queue. */
        fun destroy() {
            val exec: ExecutorService?
            synchronized(lock) {
                if (shutdown) return
                shutdown = true
                epoch++
                renderEpoch++
                exec = executor
                draining = executor
                executor = null
            }
            // Queued (never-started) callbacks are dropped AND counted — they are stale now.
            exec?.shutdownNow()?.forEach { staleCallbacksDiscarded.incrementAndGet() }
        }

        /**
         * Test seam: bounded wait until the worker thread actually terminated. Reads the
         * DRAINING executor too — destroy used to null it, so the assert was vacuous and a
         * blocked worker looked dead while it was still running.
         */
        fun awaitTerminationForTests(timeoutMs: Long = 10_000L): Boolean {
            val exec = synchronized(lock) {
                executor ?: draining ?: return true
            }
            return try {
                exec.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)
            } catch (t: InterruptedException) {
                Thread.currentThread().interrupt()
                false
            }
        }
    }

    /**
     * r57-B (lifecycle): this instance's OWN console worker — created on first render, shut
     * down in [onDestroy]. Never shared across activity instances, so a recreated console no
     * longer leaks its predecessor's executor thread.
     */
    private val workers = ConsoleWorkers("sentra-console")

    /** RM8 test seam: the name of the thread that built the LAST view model. */
    @JvmField
    internal var lastModelBuiltBy: String? = null

    override fun onDestroy() {
        super.onDestroy()
        // r57-B (lifecycle): the model builder stops with the activity. Pending renders are
        // dropped and later (stale) ones are discarded — they would touch a dead `root`.
        workers.destroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // r55/P0-05: the ONE launcher entry is repaired before anything else in the process —
        // opening the dashboard must work even if notifications, the watchdog and adb are all
        // gone, and an install hidden by an older build gets its icon back.
        SelfHide.ensureVisible(this)
        Notifier.ensureChannels(this)
        requestNotificationPermissionIfNeeded()
        // P0-04/M10: recovery runs on the journal queue — the main thread does not commit.
        // The screen renders immediately; a recovered alert lands as a notification.
        Remediation.recoverAsync(this)
        EnforcementJob.schedule(this)
        EnforcementWorker.schedule(this)
        render()
    }

    /**
     * r56-B (RM8): render schedules the read-only model build on the worker. With a main
     * looper (real device) the caller returns at once and the finished model is posted back to
     * the UI thread. Without one (JVM tests, no looper) the model is STILL built on the worker
     * — render only blocks for the deterministic apply, exactly as before semantically.
     */
    private fun render() {
        val main = try {
            Looper.getMainLooper()
        } catch (t: Throwable) {
            null
        }
        if (main == null) {
            val applied = java.util.concurrent.CountDownLatch(1)
            val stamp = workers.newRender()
            val queued = workers.post {
                try {
                    if (workers.isCurrent(stamp)) {
                        applyModel(buildModel(), stamp)
                    } else {
                        workers.staleCallbacksDiscarded.incrementAndGet()
                    }
                } finally {
                    applied.countDown()
                }
            }
            if (!queued) applied.countDown()       // destroyed mid-render: nothing to apply
            try {
                applied.await()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        } else {
            // r59-B (F12): each render carries BOTH its life and its render generation. A
            // callback already at the main looper when the activity dies OR when a newer render
            // supersedes this one is discarded instead of drawing a stale view tree.
            val stamp = workers.newRender()
            workers.post {
                if (!workers.isCurrent(stamp)) {
                    workers.staleCallbacksDiscarded.incrementAndGet()
                    return@post
                }
                val model = buildModel()
                Handler(main).post {
                    if (workers.isCurrent(stamp)) {
                        applyModel(model, stamp)
                    } else {
                        workers.staleCallbacksDiscarded.incrementAndGet()
                    }
                }
            }
        }
    }

    /** Read-only snapshot of everything the screen shows — the ONLY place that reads state. */
    private fun buildModel(): ConsoleModel {
        lastModelBuiltBy = Thread.currentThread().name
        val tier = Enforcer.tier(this)
        val health = Enforcer.healthObserveOnly(this)
        // P0-04/M10: ONE immutable journal snapshot (taken under the journal lock, with the
        // in-flight id sampled inside the SAME observation). Every rendered fact — completion,
        // history, count, stamp AND the delivery — comes from THIS object.
        val dash = PassJournal.dashboard(this)
        // r57-B (D10): notification health is classified from the SNAPSHOT'S OWN delivery —
        // never from a second journal read that a pass landing in between could have flipped.
        val notif = NotificationHealth.snapshot(this, dash.delivery)
        // RM8 → r57-B (D10) → r58-B (E9): the durability flag is pass-scoped and reconciled
        // AGAINST THIS OBSERVATION, atomically — `dash` already carries the mark sampled under
        // the journal session's protocol, so a concurrent pass can neither lose its own fresh
        // mark nor inherit a cleared one.
        val tail = ConsoleDurability.of(dash)
        val screens = OemScreens.forDevice(Build.BRAND, Build.MANUFACTURER)
            .map { it to OemLauncher.bestTarget(this, it) }
        return ConsoleModel(
            tier = tier,
            entry = SelfHide.entryState(this),
            notifState = notif.state,
            health = health,
            uninstallBlockedTri = if (tier.isDeviceOwner) {
                Enforcer.isUninstallBlockedTri(this, Pinardin.PACKAGE)
            } else null,
            dash = dash,
            recorded = dash.completionState == EventLog.FieldState.PRESENT,
            tail = tail,
            screens = screens
        )
    }

    private fun manualMessage(result: Remediation.PassResult): String = when (result) {
        // A distinct SKIPPED result now means debounced; interrupted / failed /
        // completed all carry their own words.
        Remediation.PassResult.Skipped ->
            "Skipped (another repair ran just now) — try again in a second"
        is Remediation.PassResult.Interrupted ->
            "Check still running — result will appear below"
        is Remediation.PassResult.Failed ->
            "Check failed: ${result.reason}" +
                (result.report?.takeIf { !it.saved }?.let { " · result not saved" } ?: "")
        // r15: render OUR OWN PASS's frozen report — the result returned to us.
        is Remediation.PassResult.Completed -> toastFor(result.report)
        // r60-B (G11): an unreadable durable record is not a completed pass and not a verdict.
        is Remediation.PassResult.Unavailable ->
            "Check result unavailable: ${result.reason} · storage could not be read"
    }

    private fun applyModel(m: ConsoleModel, stamp: ConsoleWorkers.Stamp) {
        // m12: every note of THIS render lands in one local list, published atomically at the
        // end. A second render can no longer append to (and duplicate) the previous one.
        val out = ArrayList<String>()
        renderNotes = out
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            setBackgroundColor(0xFF0B1220.toInt())
        }

        addTitle("Pinardin Helper")
        addBanner(m.tier)

        // r55/P0-05: a non-technical parent must be able to read what this is, what it may do
        // and what it honestly cannot do, before any switch state.
        addSection("What this app is")
        addNote(Capabilities.IDENTITY)
        addSection("What it may do")
        addNote(Capabilities.POWERS_HEADER)
        Capabilities.POWERS.forEach { addNote(it) }
        addSection("What it cannot do")
        Capabilities.LIMITS.forEach { addNote(it) }
        addSection("Removing it again")
        addNote(Capabilities.RECOVERY)
        addCopyButton("Copy the remove-device-owner command", TierPolicy.removeOwnerCommand())

        addSection("Launcher entry")
        // r55: exactly one entry, always visible — no hide/show control to misread any more.
        when (m.entry) {
            SelfHide.Entry.VISIBLE -> addNote(
                "Launcher entry: visible — this icon always stays in your app list. " +
                    "(Older versions hid it; it is restored automatically.)"
            )
            SelfHide.Entry.DISABLED -> addNote(
                "Launcher entry: HIDDEN — this install was hidden by an older version. Every " +
                    "start tries to enable it again; open the app list and tap Refresh to retry."
            )
            SelfHide.Entry.UNKNOWN -> addNote(
                "Launcher entry: UNKNOWN — Android did not report the component state. The start " +
                    "of the app keeps trying to enable the icon."
            )
        }

        // r55/P0-05: notification health as DISTINCT states — a muted channel is a different
        // fix than a denied permission, so they never collapse into "notifications may be off".
        addNote(NotificationHealth.line(m.notifState))
        if (NotificationHealth.needsSettings(m.notifState)) {
            addButton("Open this app's notification settings") {
                try {
                    startActivity(
                        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } catch (t: Throwable) {
                    OemLauncher.launchGeneric(this, OemScreens.VIVO_AUTOSTART.id)
                }
            }
        }

        val health = m.health
        addStatusTri("Pinardin accessibility service ON", health.serviceTriState, critical = true)
        addStatusTri("Accessibility master switch ON", health.masterTriState, critical = true)
        addStatusTri("Notification listener granted", health.listenerTriState)
        addStatusTri("Pinardin device-admin active", health.adminTriState)
        addStatusTri("Service component enabled",
            when (health.componentTriState) {
                Enforcer.Tri.YES -> true
                Enforcer.Tri.NO -> false
                // r42: DEFAULT/read-failed = state unconfirmed, not "read unavailable".
                else -> null
            })
        addStatusTri("Battery optimisation ignored", health.batteryIgnoredTri)
        if (health.observationUnknown) {
            // Unknown evidence gets its OWN visual state — never a green checkmark.
            addNote("⚠ Unverified reads: ${health.unknownObservationFields.joinToString(", ")}")
        }
        // r29/r32: suspension evidence rendered with the SAME classification Reporter uses —
        // present-tense only on affirmative NO; open-without-live-NO = unconfirmed; the
        // probe is never null in production (returns READ_FAILED), so that's rendered too.
        if (health.packageSuspensionTri == Enforcer.Tri.NO) {
            addNote("🚫 Child app SUSPENDED (observed) — repairs may not reach it")
        } else if (health.suspensionEpisode != "CLEAR" ||
            health.packageSuspensionTri == Enforcer.Tri.READ_FAILED) {
            addNote("⚠ Child app suspension state UNCONFIRMED (last probe unavailable)")
        }
        if (m.tier.isDeviceOwner) {
            // Rendering is STRICTLY observational (per review): the uninstall-hardening pass
            // runs inside Remediation, never while drawing this screen. Here we only LOOK.
            // r42: tri-state — DPM unavailable renders '?' not a false ✗.
            addStatusTri("Child app uninstall blocked", m.uninstallBlockedTri)
            addNote("Hardening is applied automatically by the background repair passes.")
        }

        addSection("Defense")
        if (!m.tier.canWriteSecure) {
            addNote(
                "Tier 3 only — silent repair becomes possible with any one of these one-tap grants:\n" +
                    "\n  ${TierPolicy.grantCommandFor(Tier.SECURE_SETTINGS)}\n\n  " +
                    TierPolicy.grantCommandFor(Tier.DEVICE_OWNER)
            )
            addCopyButton(
                "Copy the WRITE_SECURE_SETTINGS grant (recommended)",
                TierPolicy.grantCommandFor(Tier.SECURE_SETTINGS).orEmpty()
            )
        }
        addButton("Repair Pinardin NOW") {
            // P0-04: off the UI thread — the pass and its publication run on the ordered queue,
            // the result comes back on the main thread.
            Toast.makeText(this, "Repair started", Toast.LENGTH_SHORT).show()
            Remediation.request(this, "manual", force = true) { result ->
                ManualCompletion.deliver(
                    workers = workers,
                    stamp = stamp,
                    message = manualMessage(result),
                    showToast = { msg ->
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                    },
                    rerender = { render() }
                )
            }
        }
        addButton("Start 2-minute watchdog (foreground)") {
            WatcherService.start(this)
            Toast.makeText(this, "Watchdog start attempted", Toast.LENGTH_SHORT).show()
        }
        addButton("Open accessibility settings") { OemLauncher.launchAccessibility(this) }
        addButton("Open notification-access settings") { OemLauncher.launchNotificationListener(this) }
        if (!health.adminActive) {
            addButton("Open child app") {
                try {
                    val intent = packageManager.getLaunchIntentForPackage(Pinardin.PACKAGE)
                    if (intent != null) {
                        intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(intent)
                    } else {
                        OemLauncher.launchGeneric(this, OemScreens.VIVO_AUTOSTART.id)
                    }
                } catch (t: Throwable) {
                    OemLauncher.launchGeneric(this, OemScreens.VIVO_AUTOSTART.id)
                }
            }
        }

        addSection("OEM screens that resolve on ${Build.MODEL}")
        var anyResolved = false
        for ((screen, target) in m.screens) {
            if (target != null) {
                anyResolved = true
                addStatus("${screen.title} → ${target.flat}", true)
                addButton("Open ${screen.title}") { OemLauncher.launchScreen(this, screen) }
            } else {
                // r42: a resolution miss is not a ROM-wide fact.
                addStatus("${screen.title} → not resolved by this check", false)
            }
        }
        if (!anyResolved) {
            addNote("No OEM component resolved by this check — try the generic fallback below (may or may not open on this ROM).")
            addButton("Open app details (fallback)") {
                OemLauncher.launchGeneric(this, OemScreens.VIVO_AUTOSTART.id)
            }
        }
        addButton("Open battery optimisation screen") { OemLauncher.launchBattery(this) }

        addSection("Result")
        // r56-B (RM8) → r57-B (D10): the ENTIRE result narrative comes from the ONE immutable
        // model, pass scoped. Older-delivery and newer-unsaved facts render INDEPENDENTLY
        // (each scoped to its own pass id) — a pending delivery can no longer swallow the
        // unsaved warning, deny a recorded older completion, or glue two passes together.
        val dash = m.dash
        when {
            dash.inFlight -> addNote("Check in progress …")
            dash.startState == EventLog.FieldState.UNREADABLE ->
                addNote("⚠ Check state unavailable (storage unreadable) — a saved result, if any, is shown below.")
            dash.interrupted -> addNote(
                "⚠ Last check INTERRUPTED (started ${dash.start?.let { PassJournal.stampOrUnknown(it.startedMs) } ?: "time unknown"})" +
                    " — no saved result for it. The completed check below is historical."
            )
            dash.startState == EventLog.FieldState.INVALID ->
                addNote("⚠ Check start record malformed — an unfinished check cannot be ruled out.")
        }
        m.warnLines.forEach { addNote(it) }
        when {
            dash.completed != null -> addNote(
                "Last ${if (dash.interrupted) "historical" else "completed"} check: ${dash.completed.line}"
            )
            dash.completionState == EventLog.FieldState.UNREADABLE ->
                addNote("Last completed check unavailable (storage unreadable).")
            dash.completionState == EventLog.FieldState.INVALID ->
                addNote("Last completed check unavailable (record malformed).")
        }
        if (dash.legacyCount != null) {
            addNote("${dash.legacyCount} of the counted fixes predate the audit credit rule (provenance unverified).")
        }
        if (dash.legacyInvalid) addNote("Legacy fix count unreadable (record malformed).")

        addSection("Enforcement log (last ${RingLog.CAP})")
        // r47 (review 46): ONE snapshot, read once, rendered only from its validated fields.
        // Nothing below re-probes with a fallback getter, so two reads can no longer disagree
        // (a failed 2nd counter read used to print 0; a failed 1st history read used to print
        // "No passes recorded yet"). Unknown NEVER renders as healthy/0/never.
        val snap = dash
        // The empty-log note must not claim a fresh install unless ALL THREE keys were
        // readable-absent: a rejected first commit leaves the log key absent while the count
        // and timestamp are live (r48/review 47 item 2, case iii).
        if (snap.history.isNotEmpty()) {
            snap.history.forEach { addLogLine(it) }
        } else when {
            snap.freshInstall -> addNote("No passes recorded yet.")
            snap.historyState == EventLog.FieldState.INVALID ->
                addNote("Enforcement log unavailable (record malformed) — previous passes cannot be displayed.")
            snap.historyState == EventLog.FieldState.ABSENT ->
                addNote("Enforcement log unavailable (record incomplete) — previous passes cannot be displayed.")
            else ->
                addNote("Enforcement log unavailable (storage unreadable) — previous passes cannot be displayed.")
        }
        // An unreadable HISTORY masks BOTH metadata fields: the count/timestamp cannot be
        // presented as a dashboard of a history that is itself lost.
        val metadataLost = snap.historyState == EventLog.FieldState.UNREADABLE
        fun unavailableFor(state: EventLog.FieldState): String = when (state) {
            EventLog.FieldState.UNREADABLE -> "unavailable (storage unreadable)"
            else -> "unavailable (record incomplete)"
        }
        // A lost history masks both fields: their own reasons are unknowable behind it, so the
        // masking cause (storage) is what the row states.
        val countText = if (metadataLost) "unavailable (storage unreadable)"
            else snap.fixCount?.toString() ?: unavailableFor(snap.countState)
        val lastText = if (metadataLost) "unavailable (storage unreadable)"
            else when {
                snap.lastRunMs == null -> unavailableFor(snap.lastState)
                // 0 is the genuine "never ran" value; only a fresh install yields it.
                snap.lastRunMs == 0L -> "never"
                else -> RingLog.stamp(snap.lastRunMs)
            }
        addNote("Manual/automatic fixes so far: $countText · last pass: $lastText")

        addButton("Refresh") { render() }

        notes = out.toList()
        val scroll = ScrollView(this).apply { addView(root) }
        setContentView(scroll)
    }

    /**
     * M11: the manual toast speaks for THIS pass only. A quiet pass is a neutral "Check done" —
     * never "No changes recorded", which claimed continuity the pass cannot prove — plus its
     * frozen attribution fact and the unsaved caveat when the record did not persist.
     */
    private fun toastFor(report: Reporter.PassReport): String {
        val caveat = if (report.saved) "" else " · result not saved"
        if (report.action != Reporter.Action.CANCEL_AND_QUIET) {
            return report.title.substringAfter("Pinardin ") + caveat
        }
        val fact = report.facts.firstOrNull { it.type == Reporter.ClaimType.CONFIGURATION }?.text
        return buildString {
            append("Check done")
            if (!fact.isNullOrBlank()) append(" · ").append(fact)
            append(caveat)
        }
    }

    // ------------------------------------------------------------------ widgets

    private fun addBanner(tier: Tier) {
        val tv = TextView(this)
        tv.text = getString(R.string.current_tier, tier.label)
        tv.textSize = 17f
        tv.setTextColor(-1)
        tv.setBackgroundColor(
            when (tier) {
                Tier.DEVICE_OWNER -> 0xFF14532D.toInt()
                Tier.SECURE_SETTINGS -> 0xFF1E3A5F.toInt()
                Tier.NOTIFY_ONLY -> 0xFF7F1D1D.toInt()
            }
        )
        tv.setPadding(pad / 2, pad / 3, pad / 2, pad / 3)
        root.addView(tv)
    }

    private fun addTitle(text: String) {
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 22f
        tv.setTextColor(-1)
        tv.setPadding(0, pad / 2, 0, pad / 2)
        root.addView(tv)
    }

    private fun addSection(text: String) {
        renderNotes += "§ $text"
        val tv = TextView(this)
        tv.text = text.uppercase()
        tv.textSize = 13f
        tv.setTextColor(0xFF64748B.toInt())
        tv.setPadding(0, pad, 0, pad / 3)
        root.addView(tv)
    }

    /** Boolean convenience wrapper over the tri-state renderer. */
    private fun addStatus(text: String, ok: Boolean, critical: Boolean = false) =
        addStatusTri(text, ok, critical)

    /** r41: tri-state status row — null (unreadable) renders '?' UNKNOWN, never a ✗. */
    private fun addStatusTri(text: String, tri: Boolean?, critical: Boolean = false) {
        val tv = TextView(this)
        tv.text = when (tri) {
            true -> "✓  $text"
            false -> "✗  $text"
            null -> "?  $text (state unconfirmed)"
        }
        tv.textSize = 15f
        tv.setTextColor(
            when {
                tri == true -> 0xFF4ADE80.toInt()
                tri == false && critical -> 0xFFFCA5A5.toInt()
                tri == false -> 0xFFFDE68A.toInt()
                else -> 0xFF94A3B8.toInt() // neutral slate for unknown
            }
        )
        tv.setPadding(0, pad / 4, 0, pad / 4)
        root.addView(tv)
    }

    private fun addNote(text: String) {
        renderNotes += text
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 13f
        tv.setTextColor(0xFFCBD5E1.toInt())
        tv.setPadding(0, pad / 3, 0, pad / 3)
        root.addView(tv)
    }

    private fun addLogLine(text: String) {
        renderNotes += text
        val tv = TextView(this)
        tv.text = text
        tv.textSize = 11f
        tv.typeface = Typeface.MONOSPACE
        tv.setTextColor(0xFF94A3B8.toInt())
        tv.setPadding(0, 2, 0, 2)
        root.addView(tv)
    }

    private fun addButton(text: String, onTap: () -> Unit) {
        val b = Button(this)
        b.text = text
        b.setOnClickListener { onTap() }
        root.addView(b)
    }

    private fun addCopyButton(text: String, payload: String) {
        val b = Button(this)
        b.text = text
        b.setOnClickListener {
            try {
                val cm = getSystemService(ClipboardManager::class.java)
                if (cm == null) {
                    // r42: no clipboard service — fallback, NOT a "copied" claim.
                    Toast.makeText(this, payload, Toast.LENGTH_LONG).show()
                } else {
                    cm.setPrimaryClip(ClipData.newPlainText("sentra-grant", payload))
                    Toast.makeText(this, "Copied — paste it into an adb shell", Toast.LENGTH_LONG).show()
                }
            } catch (t: Throwable) {
                Toast.makeText(this, payload, Toast.LENGTH_LONG).show()
            }
        }
        root.addView(b)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            try {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 4100)
            } catch (t: Throwable) {
                // OEM may refuse pre-T flow — alerts then degrade to in-app only
            }
        }
    }
}