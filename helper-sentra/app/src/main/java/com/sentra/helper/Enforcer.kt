package com.sentra.helper

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager

/** Device-owner receiver; enrolment is the one-time `adb shell dpm set-device-owner …` ceremony. */
class DeviceOwnerReceiver : DeviceAdminReceiver()

/** Result of one repair pass — three mutually exclusive evidence levels, one verdict. */
data class EnforceOutcome(
    val tier: Tier,
    val changed: List<String>,
    val blocked: List<String>,
    val healthyAtStart: Boolean,
    /** TRUE only when changed is non-empty AND the post-pass health read verified it. */
    val verified: Boolean = false,
    /** TRUE when the post-pass health probe itself failed (verification impossible). */
    val postCheckUnknown: Boolean = false,
    /** r11: per-item final-evidence partitions carried THROUGH the outcome. */
    val verifiedItems: List<String> = emptyList(),
    val contradictedItems: List<String> = emptyList(),
    val unclassifiedItems: List<String> = emptyList(),
    /** r30: this pass affirmatively observed the child suspended (mid-pass NO evidence). */
    val suspensionSeenThisPass: Boolean = false,
    /** r43/A2: explicit negative package attempts (refused/failed) — blocks clean sweeps. */
    val negativeAttempts: List<String> = emptyList(),
    /**
     * P0-01: LAUNCH-OUTCOME axis, separate from configuration/package state. A launch is a
     * REQUEST whose effect is unknowable to this helper: this carries the exact fact text
     * ("... REQUESTED (effect unknown)" or the block reason); "" = no launch was attempted.
     */
    val launchOutcome: String = "",
    /**
     * P0-03: the stable-id attempt record for every submission ISSUED by this pass
     * (accepted settings writes and requested/confirmed package ops). Reconciliation maps
     * THESE to final observations by op type — never by English prefix matching. The rescue
     * path keeps this list, so an aborted pass still carries its accepted attempts.
     */
    val ops: List<ItemVerifier.Attempt> = emptyList(),
    /**
     * r49: typed mirror of [negativeAttempts] — needed to tell SETTINGS refusals from PACKAGE
     * ones. A package refusal must not make the settings axis wear negative wording forever,
     * and a settings refusal must keep it even when a package op was accepted/verified.
     */
    val negativeOps: List<ItemVerifier.Attempt> = emptyList(),
    /**
     * r51: typed mirrors of the contradicted/unclassified partitions — needed to tell whether a
     * DOMAIN has outstanding evidence (a package contradiction must not block a settings claim
     * and vice versa). Empty with the legacy direct constructors → falls back to the aggregate.
     */
    val contradictedOps: List<ItemVerifier.Attempt> = emptyList(),
    val unclassifiedOps: List<ItemVerifier.Attempt> = emptyList(),
    /**
     * r49: settings-domain accounting, carried (never re-derived from English wording).
     * Defaults fall back to the whole pass (all ops / all verified items) so direct
     * construction in legacy tests keeps the pre-r49 reading; production (Remediation) always
     * passes the typed SETTINGS counts explicitly.
     */
    val settingsAccepted: Int = ops.size,
    val settingsVerified: Int = verifiedItems.size
) {
    /** Submitted writes that the post-pass evidence could NOT back. */
    val unverifiedChanges: List<String>
        get() = if (verified) contradictedItems + unclassifiedItems else changed

    /**
     * r49: refusals/failures on the SETTINGS axis only. When no typed negatives were recorded
     * (legacy direct construction), fall back to the whole pass — same rationale as the counts.
     */
    val settingsNegativeCount: Int
        get() = if (negativeOps.isEmpty()) negativeAttempts.size
        else negativeOps.count { it.opId.domain == ItemVerifier.Domain.SETTINGS }

    /**
     * r50 (review 49 improvements): the PACKAGE side of both counts, typed here at the
     * finalized boundary so no consumer re-derives domain arithmetic from list sizes.
     */
    val packageVerified: Int get() = (verifiedItems.size - settingsVerified).coerceAtLeast(0)

    /** r50: refusals/failures on the PACKAGE axis (whole-pass negatives minus settings ones). */
    val packageNegativeCount: Int get() = (negativeAttempts.size - settingsNegativeCount).coerceAtLeast(0)

    /** r51: SETTINGS-domain contradicted items (typed; aggregate fallback for legacy). */
    val settingsContradicted: Int
        get() = if (contradictedOps.isEmpty()) contradictedItems.size
        else contradictedOps.count { it.opId.domain == ItemVerifier.Domain.SETTINGS }

    /** r51: PACKAGE-domain contradicted items. */
    val packageContradicted: Int
        get() = (contradictedItems.size - settingsContradicted).coerceAtLeast(0)

    /** r51: SETTINGS-domain unresolved items (typed; aggregate fallback for legacy). */
    val settingsUnclassified: Int
        get() = if (unclassifiedOps.isEmpty()) unclassifiedItems.size
        else unclassifiedOps.count { it.opId.domain == ItemVerifier.Domain.SETTINGS }

    /** r51: PACKAGE-domain unresolved items. */
    val packageUnclassified: Int
        get() = (unclassifiedItems.size - settingsUnclassified).coerceAtLeast(0)

    /**
     * The ONE verdict every surface (toast, boot log, notification, counter) must consume.
     * PARTIAL distinguishes "some items verified, others contradicted/unresolved" from a
     * clean sweep — a contradicted item must never ride a RESTORED_VERIFIED banner.
     */
    val verdict: String
        get() = when {
            // r44b (audit replay): an aborted/unverifiable pass can NEVER wear a restoration
            // banner — the pass's own submissions were never validated. WITH accepted
            // submissions the stronger, non-success word wins (they're merely submitted);
            // with none, the plain unknown verdict remains.
            postCheckUnknown && changed.isNotEmpty() -> "SUBMITTED_UNVERIFIED"
            postCheckUnknown -> "STATUS_UNKNOWN"
            // r47 (review 46): a refused/failed attempt is NOT a partition entry, so a
            // clean-sweep also has to consult negativeAttempts separately — otherwise one
            // verified item next to one refusal wears RESTORED_VERIFIED.
            verifiedItems.isNotEmpty() && contradictedItems.isEmpty() &&
                unclassifiedItems.isEmpty() && negativeAttempts.isEmpty() -> "RESTORED_VERIFIED"
            verifiedItems.isNotEmpty() -> "PARTIALLY_VERIFIED"
            // No accepted submission at all: a refusal-only pass made no change to verify.
            changed.isNotEmpty() -> "SUBMITTED_UNVERIFIED"
            negativeAttempts.isNotEmpty() -> "ATTEMPT_FAILED"
            else -> "NOTHING_TO_VERIFY"
        }

    /** Distinct verified-item count for every display surface. */
    val verifiedCount: Int get() = verifiedItems.size
}

/** Snapshot of every Pinardin piece the helper is responsible for. */
data class Health(
    val a11yServiceOn: Boolean,
    val a11yMasterOn: Boolean,
    val notifListenerOn: Boolean,
    val adminActive: Boolean,
    val serviceComponentReachable: Boolean,
    val batteryIgnored: Boolean,
    /** TRUE when any critical read was UNAVAILABLE (its tri-state was null/unknown). */
    val observationUnknown: Boolean = false,
    /** Which fields were unreadable — empty when observationUnknown is false. */
    val unknownObservationFields: List<String> = emptyList(),
    /** Per-field tri-states: the decision boundary distinguishes affirmed-OFF from unread. */
    val serviceTriState: Boolean? = null,
    val masterTriState: Boolean? = null,
    val listenerTriState: Boolean? = null,
    val componentTriState: Enforcer.Tri? = null,
    /** r18: null = admin probe UNAVAILABLE (not a definite inactive). */
    val adminTriState: Boolean? = null,
    /**
     * r25: OBSERVED package-suspension state of the child app at snapshot time —
     * Tri.YES = affirmatively not suspended, Tri.NO = affirmatively SUSPENDED (a real
     * unresolved problem), others/null = unavailable. Feeds the sticky package warning:
     * a healthy settings snapshot does NOT prove suspension cleared.
     */
    val packageSuspensionTri: Enforcer.Tri? = null,
    /** r26: sticky episode — CLEAR / OPEN_SUSPECTED / OPEN_UNCONFIRMED. */
    val suspensionEpisode: String = "CLEAR",
    /** r42: null = battery probe unavailable (dashboard renders '?'). */
    val batteryIgnoredTri: Boolean? = null,
    /**
     * r30: TRUE when THIS pass (or its mid-pass work) affirmed NO at any point even if the
     * final probe then failed or a store write was lost. Makes same-pass evidence dominate
     * a stale/lost history for REPORTING (which stays visibly unconfirmed, not current-
     * tense, when the final probe is unavailable).
     */
    val suspensionSeenThisPass: Boolean = false
) {
    val criticalHealthy: Boolean get() = a11yServiceOn && a11yMasterOn && serviceComponentReachable
    /**
     * r34: TWO-TIER health. [affirmativelyHealthy] = WHOLE-app health INCLUDING a certain
     * affirmative suspension read (YES); it drives every aggregate success/cancel decision.
     * [settingsAffirmativelyHealthy] = the settings fields only (suspension state may be
     * unverified) — NEVER grounds an aggregate claim or completed-setup action on its own.
     */
    val settingsAffirmativelyHealthy: Boolean
        get() = criticalHealthy && notifListenerOn && adminActive && !observationUnknown
    val affirmativelyHealthy: Boolean
        get() = settingsAffirmativelyHealthy && packageSuspensionTri == Enforcer.Tri.YES
    val fullyHealthy: Boolean get() = affirmativelyHealthy
}

/**
 * Tier-aware enforcement engine.
 *
 * Tier 1 (device-owner) and tier 2 (granted WRITE_SECURE_SETTINGS) both write quietly — tier 2
 * exists because granting one normal permission over adb is far easier for an owner than the
 * no-accounts device-owner ceremony, and permission is *all* a Settings.Secure write needs.
 * Tier 3 cannot write anything: it observes, logs and notifies.
 *
 * Every write is merged, never replaced (see [A11yLedger]), and every call is guarded so a
 * SecurityException demotes gracefully instead of killing the watchdog thread.
 */
object Enforcer {

    private const val TAG = "SentraEnforcer"

    /**
     * Settings.Secure key holding the enabled notification listeners. The SDK deliberately does
     * NOT expose it as a constant (`Settings.Secure.NOTIFICATION_LISTENERS` is @hide), so the
     * documented string is pinned here — the observers must look at the exact same row.
     */
    const val SECURE_KEY_NOTIFICATION_LISTENERS = "enabled_notification_listeners"

    fun isDeviceOwner(context: Context): Boolean = try {
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return false
        dpm.isDeviceOwnerApp(context.packageName)
    } catch (t: Throwable) {
        false
    }

    /**
     * Runtime detection of the tier-2 privilege: `adb shell pm grant com.sentra.helper
     * android.permission.WRITE_SECURE_SETTINGS`. Returns true only while we really hold it —
     * a revoked grant demotes us to notify-only on the very next pass.
     */
    fun hasWriteSecureSettings(context: Context): Boolean = try {
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    fun tier(context: Context): Tier =
        TierPolicy.pick(isDeviceOwner(context), hasWriteSecureSettings(context))

    // ------------------------------------------------------------------ probes

    fun enabledServicesFlat(context: Context): String = try {
        Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ).orEmpty()
    } catch (t: Throwable) {
        Log.w(TAG, "read ENABLED_ACCESSIBILITY_SERVICES failed", t)
        ""
    }

    /** Row read WITH unknown-tracking: null = the read failed (never treat as "empty ledger"). */
    fun enabledServicesRowTri(context: Context): String? = try {
        Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        )   // null row is itself meaningful to callers that distinguish
    } catch (t: Throwable) {
        Log.w(TAG, "read ENABLED_ACCESSIBILITY_SERVICES failed — unknown", t)
        null
    }

    /**
     * Live list from AccessibilityManager (what the OS *thinks* is on) merged into the write:
     * Vivo's two views of truth have been observed to disagree, and the ledger must hold both.
     */
    fun observedServices(context: Context): List<String> = try {
        val am = context.getSystemService(AccessibilityManager::class.java)
        am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            .orEmpty()
            .mapNotNull { it.resolveInfo?.serviceInfo }
            .map { "${it.packageName}/${it.name}" }
    } catch (t: Throwable) {
        emptyList()
    }

    fun isPinardinEnabledTri(context: Context): Boolean? {
        val flat = try {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
        } catch (t: Throwable) {
            Log.w(TAG, "read ENABLED_ACCESSIBILITY_SERVICES failed — unknown", t)
            return null
        }
        // A null row is unknown; an empty row is a DEFINITE "nothing enabled".
        return if (flat == null) null else A11yLedger.contains(flat, Pinardin.SERVICE_FLAT)
    }

    fun isPinardinEnabled(context: Context): Boolean = isPinardinEnabledTri(context) ?: false

    /**
     * TRUE / FALSE / NULL(unknown) tri-state probes. The Boolean versions keep old callers
     * working; thetri-state variants are what `health()` consumes so an unavailable read is
     * never silently worn as ON or OFF.
     */
    /**
     * TRUE / FALSE / NULL(unknown) tri-state probes. NO optimistic defaults: a missing or
     * malformed value is UNKNOWN ( getInt(row, def=1) lies when the row is absent — the
     * known-reviewed bug), so the row is read WITHOUT a default and absent → null.
     */
    fun isMasterAccessibilityOnTri(context: Context): Boolean? = try {
        val raw = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ACCESSIBILITY_ENABLED
        )
        when (raw) {
            null -> null                 // row absent: genuinely unknown, never "true"
            "1" -> true
            "0" -> false
            else -> null                 // malformed: unknown
        }
    } catch (t: Throwable) {
        Log.w(TAG, "master a11y read failed — unknown", t)
        null
    }

    fun isPinardinServiceComponentEnabledTri(context: Context): Tri = when (isChildInstalledConfirmed(context)) {
        false -> Tri.PACKAGE_LOOKUP_FAILED  // package definitely absent → component meaningless
        null -> Tri.READ_FAILED             // lookup exception = unavailable, not absence
        true -> try {
            val state = context.packageManager.getComponentEnabledSetting(
                ComponentName(Pinardin.PACKAGE, Pinardin.SERVICE_CLASS)
            )
            when (state) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> Tri.YES
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED -> Tri.NO
                else -> Tri.UNKNOWN_MANIFEST_DEFAULT   // DEFAULT ≠ affirmative enablement
            }
        } catch (t: Throwable) {
            Log.w(TAG, "component state read failed — unknown", t)
            Tri.READ_FAILED
        }
    }

    enum class Tri { YES, NO, UNKNOWN_MANIFEST_DEFAULT, READ_FAILED, PACKAGE_LOOKUP_FAILED }

    /**
     * TRUE when the package lookup itself CONFIRMS installation (PackageNameNotFoundException
     * is a definite NO; any other lookup failure is unavailable, not absence).
     */
    fun isChildInstalledConfirmed(context: Context): Boolean? = try {
        context.packageManager.getPackageInfo(Pinardin.PACKAGE, 0)
        true
    } catch (t: Throwable) {
        if ((t as? android.content.pm.PackageManager.NameNotFoundException) != null) false else null
    }

    /** Legacy Boolean facade (defaults optimistic for master, honest-false elsewhere). */
    fun isMasterAccessibilityOn(context: Context): Boolean =
        isMasterAccessibilityOnTri(context) ?: true

    fun isMasterAccessibilityUnknown(context: Context): Boolean =
        isMasterAccessibilityOnTri(context) == null

    fun enabledListenersFlat(context: Context): String = try {
        Settings.Secure.getString(
            context.contentResolver,
            SECURE_KEY_NOTIFICATION_LISTENERS
        ).orEmpty()
    } catch (t: Throwable) {
        ""
    }

    fun isNotificationListenerOnTri(context: Context): Boolean? {
        val flat = try {
            Settings.Secure.getString(
                context.contentResolver,
                SECURE_KEY_NOTIFICATION_LISTENERS
            )
        } catch (t: Throwable) {
            Log.w(TAG, "read $SECURE_KEY_NOTIFICATION_LISTENERS failed — unknown", t)
            return null
        }
        return if (flat == null) null else A11yLedger.contains(flat, Pinardin.NOTIF_LISTENER_FLAT)
    }

    fun isNotificationListenerOn(context: Context): Boolean =
        isNotificationListenerOnTri(context) ?: false

    /** r18: THREE-STATE admin evidence — ACTIVE / INACTIVE (both affirmative observations) /
     *  UNAVAILABLE (DPM missing or threw; never worn as a definite negative). */
    fun pinardinAdminTri(context: Context): Tri = try {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
            ?: return Tri.READ_FAILED
        if (dpm.isAdminActive(ComponentName(Pinardin.PACKAGE, Pinardin.ADMIN_CLASS)))
            Tri.YES else Tri.NO
    } catch (t: Throwable) {
        Tri.READ_FAILED
    }

    fun isPinardinAdminActive(context: Context): Boolean = pinardinAdminTri(context) == Tri.YES

    /** The child app really is on this device (package visibility is declared in the manifest). */
    fun isChildInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(Pinardin.PACKAGE, 0)
        true
    } catch (t: Throwable) {
        false
    }

    /**
     * True when a11y still *can* be enabled: a component force-disabled by the OEM (or by a
     * cleaner's "optimisation") cannot bind as a service and silently looks "enabled" in
     * Settings. Report-only — CHANGE_COMPONENT_ENABLED_STATE is signature-level.
     */
    fun isPinardinServiceComponentEnabled(context: Context): Boolean = when (isPinardinServiceComponentEnabledTri(context)) {
        Tri.YES -> true
        Tri.NO -> false
        // Unknown manifest-default, read failure or package-lookup failure: report defensively
        // (facade default true = "can be enabled"), health() surfaces the real unknown state.
        else -> true
    }

    /** r42: THREE-STATE battery evidence — null = PowerManager unavailable/threw. */
    fun isBatteryIgnoredTri(context: Context, pkg: String = Pinardin.PACKAGE): Boolean? = try {
        val pm = context.getSystemService(PowerManager::class.java)
        pm?.isIgnoringBatteryOptimizations(pkg)
    } catch (t: Throwable) {
        null
    }

    fun isBatteryIgnored(context: Context, pkg: String = Pinardin.PACKAGE): Boolean =
        isBatteryIgnoredTri(context, pkg) == true

    /**
     * r28: OBSERVATION-ONLY snapshot for the dashboard/rendering paths — computes the CURRENT
     * episode WITHOUT writing episode state (stale dashboard reads can no longer overwrite a
     * newer repair-pass observation). The pass path uses [health], which owns mutations.
     */
    fun healthObserveOnly(context: Context): Health {
        val serviceTri = isPinardinEnabledTri(context)
        val masterTri = isMasterAccessibilityOnTri(context)
        val listenerTri = isNotificationListenerOnTri(context)
        val componentTri = isPinardinServiceComponentEnabledTri(context)
        val suspTri = Reviver.suspensionTri(context)
        // r31: ONE shared pure resolver (see Reviver.resolveEpisode) — no third decoder.
        val stored = SafeStore.getString(context, Reviver.KEY_SUSPENSION_EPISODE_STATE, "\u0000MISSING")
        val episode = Reviver.resolveEpisode(suspTri, seenThisPass = false, storedHistory = stored)
        return assembleHealth(context, serviceTri, masterTri, listenerTri, componentTri, suspTri, episode.name)
    }

    fun health(context: Context): Health {
        // ONE SNAPSHOT: every probe runs exactly once HERE, storing its TRI-STATE result so
        // an unavailable read is never worn as ON or OFF anywhere downstream.
        val serviceTri = isPinardinEnabledTri(context)
        val masterTri = isMasterAccessibilityOnTri(context)
        val listenerTri = isNotificationListenerOnTri(context)
        val componentTri = isPinardinServiceComponentEnabledTri(context)
        // r25: OBSERVE (never mutate) the child's suspension state for the sticky warning.
        val suspTri = Reviver.suspensionTri(context)
        // r26: episode stickiness — OPEN_UNCONFIRMED keeps a previously-observed suspension
        // visible without re-asserting it; only affirmative YES closes the episode.
        val episode = Reviver.episodeStatus(context, suspTri)
        // r29 IN-PASS DOMINANCE: if THIS pass affirmed NO but the episode decode came back
        // CLEAR (stale store or failed write), the LIVE affirmative wins for THIS report —
        // we actually just saw it suspended. We do NOT call it cleared on weak evidence.
        val effectiveEpisode = if (episode.name == "CLEAR" && suspTri == Enforcer.Tri.NO)
            "OPEN_SUSPECTED" else episode.name
        return assembleHealth(context, serviceTri, masterTri, listenerTri, componentTri, suspTri, effectiveEpisode)
    }

    /** r28: shared assembler so observe-only and mutating paths produce IDENTICAL shapes. */
    private fun assembleHealth(
        context: Context,
        serviceTri: Boolean?,
        masterTri: Boolean?,
        listenerTri: Boolean?,
        componentTri: Enforcer.Tri,
        suspTri: Enforcer.Tri,
        episodeName: String
    ): Health {
        val unknownFields = buildList {
            if (serviceTri == null) add("a11y service row")
            if (masterTri == null) add("accessibility master switch")
            if (listenerTri == null) add("notification listener row")
            // Any non-YES/NO tri (manifest-default, read failure, package lookup failure)
            // is unavailable evidence, not an affirmative state.
            if (componentTri !in listOf(Enforcer.Tri.YES, Enforcer.Tri.NO))
                add("service component state (${componentTri.name})")
        }
        // r18: admin joins the tri-state world. UNAVAILABLE probe goes into unknownFields so
        // observationUnknown covers it — never worn as a definite "inactive".
        val adminTri = pinardinAdminTri(context)
        val adminUnavailable = adminTri !in listOf(Tri.YES, Tri.NO)
        // r44/A5: single battery sample; BOTH representations derive from this local value.
        val batteryTri = isBatteryIgnoredTri(context)
        return Health(
            a11yServiceOn = serviceTri ?: false,
            a11yMasterOn = masterTri ?: false,       // honest default: unknown ≠ affirmed ON
            notifListenerOn = listenerTri ?: false,
            adminActive = adminTri == Tri.YES,
            serviceComponentReachable = componentTri == Tri.YES,
            batteryIgnored = batteryTri == true,
            /** r42: preserved for the dashboard tri-state row. */
            batteryIgnoredTri = batteryTri,
            observationUnknown = unknownFields.isNotEmpty() || adminUnavailable,
            unknownObservationFields =
                if (adminUnavailable) unknownFields + "device-admin state (probe unavailable)"
                else unknownFields,
            // Per-field tri-states (UNKNOWN-encoded, not collapsed): the DECISION boundary
            // (enforce) must distinguish "affirmed OFF" from "could not read" before it
            // authorizes a mutation — an unknown read alone never justifies a write.
            serviceTriState = serviceTri,
            masterTriState = masterTri,
            listenerTriState = listenerTri,
            componentTriState = componentTri,
            // r19: null when UNAVAILABLE — the field is DOCUMENTED as nullable for exactly
            // this; the Boolean-collapse here contradicted the contract (r19 minor).
            adminTriState = if (adminUnavailable) null else adminTri == Tri.YES,
            packageSuspensionTri = suspTri,
            /** r26: sticky episode state travels with the snapshot. */
            suspensionEpisode = episodeName,
            )
    }

    /** TRUE when a repair pass is worth running (pre-check so observers never thrash Settings). */
    fun needsRepair(context: Context): Boolean {
        val h = health(context)
        return !h.a11yServiceOn || !h.a11yMasterOn || !h.notifListenerOn
    }

    // ------------------------------------------------------------- enforcement

    /**
     * Repair everything this tier may repair. Never throws; every step reports into
     * [EnforceOutcome.changed] (fixed) or [EnforceOutcome.blocked] (tier too low / OS refused).
     */
    /**
     * r43/A1: wrapper that preserves accepted submission evidence through exceptions. A crash
     * mid-pass no longer discards `changed` — the partial outcome plus a structured abort
     * note is returned, and Remediation's crashed path keeps pending submissions visible.
     */
    fun enforce(context: Context, before: Health): EnforceOutcome = try {
        enforceInner(context, before)
    } catch (t: Throwable) {
        Log.w(TAG, "enforce pass aborted", t)
        // We cannot know how far the pass got; changed/block lists are lost inside the inner
        // frame, so we return an honest aborted-shell: submissions re-probed by the normal
        // post-pass health read in Remediation (which stays UNKNOWN → no verification credit).
        EnforceOutcome(
            tier = tier(context),
            changed = emptyList(),
            blocked = listOf(
                "enforce pass aborted by exception (${t.javaClass.simpleName}) — " +
                    "prior submissions unresolved pending post-pass probe"
            ),
            healthyAtStart = before.criticalHealthy,
            postCheckUnknown = true
        )
    }

    fun enforceInner(context: Context, before: Health): EnforceOutcome {
        val tier = tier(context)
        val changed = mutableListOf<String>()
        val blocked = mutableListOf<String>()
        var suspensionSeenThisPass = false
        // r43/A2: explicit negative attempts tracked as structured evidence, not prose-only.
        val negativeAttempts = mutableListOf<String>()
        // P0-03: typed attempts minted where each side effect is issued.
        val ops = mutableListOf<ItemVerifier.Attempt>()
        // r49: typed negatives, so SETTINGS refusals are distinguishable from PACKAGE ones.
        val negativeOps = mutableListOf<ItemVerifier.Attempt>()
        // r43/A1: everything below runs inside this try so a surprise exception returns the
        // PARTIAL outcome (accepted submissions preserved as unresolved) instead of discarding
        // accounting. postCheckUnknown=true forbids any verification credit on this path.
        try {
        // DECISION BOUNDARY: an UNKNOWN observation alone never authorizes a mutation —
        // only an AFFIRMED-OFF (or, for the master row, an affirmative non-"1") does.
        // Unknown reads land in `blocked` with explicit wording so the pass stays honest.
        if (tier.canWriteSecure) {
            // 1 — global accessibility master switch back ON (Vivo flips it too).
            //     putInt only SUBMITS; the post-pass health read in Remediation decides whether
            //     anything counts as a verified repair — a blind write is never evidence.
            when (before.masterTriState) {
                false -> putInt("accessibility master", Settings.Secure.ACCESSIBILITY_ENABLED, 1,
                    context, changed, blocked, tier, negativeAttempts,
                    ItemVerifier.OpId.MASTER_A11Y_SWITCH, ops, negativeOps)
                null -> blocked += "master switch unreadable — no write attempted (would be blind)"
                else -> {} // affirmed ON: nothing to do
            }

            // P0-02: named fault point fired AFTER the master submission lands (if it did).
            // The regression suite simulates a crash between the accepted write and the next
            // policy lookup; enforceInner's rescue below must still return the accepted
            // submission as an unresolved item — never an empty outcome.
            PassFaults.maybeFail("master-submit-accepted")

            // 2 — Pinardin's service into the enabled-ledger, everybody else preserved.
            //     TWO GUARDS: (a) an UNKNOWN a11y-service read does not authorize the write
            //     (the row might already be ON — we could not see it); (b) FAIL-CLOSED on an
            //     unreadable CURRENT row: we refuse a merge that could drop other services.
            when (before.serviceTriState) {
                false -> {
                    val currentRow = enabledServicesRowTri(context)
                    if (currentRow == null) {
                        blocked += "ledger row unreadable — refusing a merge that could drop other services"
                    } else {
                        val merged = A11yLedger.mergeFlat(
                            currentRow,
                            observedServices(context),
                            Pinardin.SERVICE_FLAT
                        )
                        if (putString("a11y service", Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, merged,
                                context, changed, blocked, tier, negativeAttempts,
                                ItemVerifier.OpId.A11Y_SERVICE_LEDGER, ops, negativeOps)
                        ) {
                            val submitIdx = changed.indexOfFirst { it.startsWith("a11y service ") }
                            when (try {
                                isPinardinEnabledTri(context)
                            } catch (t: Throwable) {
                                Log.w(TAG, "service readback failed", t)
                                null
                            }) {
                                true -> if (submitIdx >= 0) changed[submitIdx] = "a11y service (verified on re-read)"
                                        else changed += "a11y service (verified on re-read)"
                                // r22 ACCOUNTING FIX: the submission STAYS in changed as an
                                // unresolved-attempt entry — ItemVerifier's partition keeps it
                                // visible (conservation over ACTUAL submissions, not survivors).
                                false -> if (submitIdx >= 0)
                                    changed[submitIdx] = "a11y service (submitted; immediate readback was OFF)"
                                else changed += "a11y service (submitted; immediate readback was OFF)"
                                null -> if (submitIdx >= 0)
                                    changed[submitIdx] = "a11y service (submitted; readback unavailable)"
                                else changed += "a11y service (submitted; readback unavailable)"
                            }
                        }
                    }
                }
                null -> blocked += "a11y service row unreadable — no write attempted (read could not confirm it is off)"
                else -> {} // affirmed ON
            }

            // 3 — notification listener re-grant (Pinardin's mirroring of the child's messages).
            //     Same double-guard as (2): unknown read doesn't authorize the write; an
            //     unreadable current row refuses the blind merge.
            when (before.listenerTriState) {
                false -> {
                    val currentRow = try {
                        Settings.Secure.getString(
                            context.contentResolver,
                            SECURE_KEY_NOTIFICATION_LISTENERS
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG, "listeners row read failed — refusing blind merge", t)
                        null
                    }
                    if (currentRow == null) {
                        blocked += "listeners row unreadable — refusing a merge that could drop other listeners"
                    } else {
                        val merged = A11yLedger.mergeFlat(
                            currentRow, emptyList(), Pinardin.NOTIF_LISTENER_FLAT
                        )
                        if (putString("notification listener", SECURE_KEY_NOTIFICATION_LISTENERS, merged,
                                context, changed, blocked, tier, negativeAttempts,
                                ItemVerifier.OpId.NOTIF_LISTENER_LEDGER, ops, negativeOps)
                        ) {
                            val submitIdx = changed.indexOfFirst { it.startsWith("notification listener ") }
                            when (try {
                                isNotificationListenerOnTri(context)
                            } catch (t: Throwable) {
                                Log.w(TAG, "listener readback failed", t)
                                null
                            }) {
                                true -> if (submitIdx >= 0) changed[submitIdx] = "notification listener (verified on re-read)"
                                        else changed += "notification listener (verified on re-read)"
                                // r22 ACCOUNTING FIX: submission stays visible as unresolved.
                                false -> if (submitIdx >= 0)
                                    changed[submitIdx] = "notification listener (submitted; immediate readback was OFF)"
                                else changed += "notification listener (submitted; immediate readback was OFF)"
                                null -> if (submitIdx >= 0)
                                    changed[submitIdx] = "notification listener (submitted; readback unavailable)"
                                else changed += "notification listener (submitted; readback unavailable)"
                            }
                        }
                    }
                }
                null -> blocked += "notification listener row unreadable — no write attempted"
                else -> {} // affirmed ON
            }
            } else {
            // r40: tri-state aware. Unreadable fields are NOT definite problems — they're
            // listed separately as unverified; 'owner must tap' reserves for affirmed-off.
            val missing = mutableListOf<String>()
            val unverified = mutableListOf<String>()
            if (before.serviceTriState == false) missing += "a11y service"
            else if (before.serviceTriState == null) unverified += "a11y service"
            if (before.masterTriState == false) missing += "a11y master switch"
            else if (before.masterTriState == null) unverified += "a11y master switch"
            if (before.listenerTriState == false) missing += "notification listener"
            else if (before.listenerTriState == null) unverified += "notification listener"
            if (missing.isNotEmpty()) {
                // r41: purely historical — final check may have recovered; no necessity claim.
                blocked += "tier 3 cannot write — observed off before final check: ${missing.joinToString(", ")}"
            }
            if (unverified.isNotEmpty()) {
                blocked += "tier 3 observed these as unverified (reads unavailable): ${unverified.joinToString(", ")}"
            }
        }

        // P0-02 (r48): a named seam AT the settings/package boundary — every settings attempt
        // has been made (accepted or refused), the package stage has not run yet. A throw here
        // must reach enforceInner's rescue with the FULL structured accounting intact.
        PassFaults.maybeFail("settings-stage-complete")

        // 4 — component/package knocked out: device-owner un-hide + un-suspend (REAL levers,
        //     post-condition verified). Component-level ENABLED-state writes need a signature
        //     permission — reported honestly, never faked.
        // r43/A2: explicit negative attempts tracked as structured evidence, not prose-only.
        if (!before.serviceComponentReachable || !before.criticalHealthy) {
            val revival = Reviver.reviveChildPackage(context)
            // r30: the pass's own mid-pass suspension observation rides in the OUTCOME.
            suspensionSeenThisPass = suspensionSeenThisPass || revival.suspendObservedThisPass
            // r24: package-operation evidence JOINS the accounting stream as changed entries
            // (confirmed = '(verified on re-read)' per Reviver's own post-read; refused/
            // failed/requested = '(submitted; ...)' unresolved entries). Once in changed,
            // ItemVerifier partitions them conservatively — a package op can no longer sit
            // invisibly in blocked prose next to an aggregate success claim.
            // r25 DISTINCTION: requested = a submission with no evidence → changed (unresolved);
            // refused/failed = the attempt ALREADY RESOLVED negatively → blocked (historical
            // fact). Neither can earn verification credit; their DIFFERENT meanings survive.
            changed += revival.confirmed.map { it.text }
            ops += revival.confirmed.map { ItemVerifier.Attempt(it.op, it.text) }
            // r37: requested = unresolved submission (includes accepted-but-contradictory
            // post-reads). Entry text already self-describes; no extra suffix needed here.
            for (req in revival.requested) {
                changed += req.text
                ops += ItemVerifier.Attempt(req.op, req.text)
            }
            for (ref in revival.refused) {
                blocked += "${ref.text} (attempted; not changed per DPM result)"
                negativeAttempts += ref.text
                negativeOps += ItemVerifier.Attempt(ref.op, ref.text)
            }
            for (fail in revival.failed) {
                blocked += "${fail.text} (attempted; operation failed)"
                negativeAttempts += fail.text
                negativeOps += ItemVerifier.Attempt(fail.op, fail.text)
            }
            // Installation labelling distinguishes confirmed absence from unavailable evidence.
            when (isChildInstalledConfirmed(context)) {
                false -> blocked += "child package not found by this lookup; installation status unconfirmed"
                null -> blocked += "child app installation unknown (package lookup failed)"
                else -> {}
            }
            if (!before.serviceComponentReachable && !isPinardinServiceComponentEnabled(context)) {
                blocked += "component disabled at the PackageManager level (observed mid-pass)"
            }
        }

        return EnforceOutcome(tier, changed, blocked, before.criticalHealthy,
            suspensionSeenThisPass = suspensionSeenThisPass,
            negativeAttempts = negativeAttempts.toList(),
            ops = ops.toList(),
            negativeOps = negativeOps.toList())
        } catch (t: Throwable) {
            // r43/A1: partial-accounting rescue — accepted submissions ride out as unresolved.
            Log.w(TAG, "enforce pass aborted mid-way", t)
            blocked += "enforce pass aborted by exception (${t.javaClass.simpleName}); " +
                "recorded submissions remain unresolved pending post-pass probe"
            // r47 (review 46): the rescue must carry the STRUCTURED negatives too. Dropping
            // them left `blocked` claiming the refusal while negativeAttempts read empty, so
            // the pass could not report what it knew.
            return EnforceOutcome(tier, changed.toList(), blocked.toList(),
                before.criticalHealthy, postCheckUnknown = true,
                suspensionSeenThisPass = suspensionSeenThisPass,
                negativeAttempts = negativeAttempts.toList(),
                ops = ops.toList(),
                negativeOps = negativeOps.toList())
        }
    }

    /** Probes the real state behind the DO hardening (shown as a status row, never assumed). */
    /** r42: THREE-STATE uninstall-block evidence — null = DPM unavailable/threw. */
    fun isUninstallBlockedTri(context: Context, pkg: String): Boolean? = try {
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
            ?: return null
        dpm.isUninstallBlocked(ComponentName(context, DeviceOwnerReceiver::class.java), pkg)
    } catch (t: Throwable) {
        null
    }

    fun isUninstallBlocked(context: Context, pkg: String): Boolean =
        isUninstallBlockedTri(context, pkg) == true

    /** Tier-1 only: keep the child app (and this helper) from being uninstalled. */
    fun hardenIfDeviceOwner(context: Context): List<String> {
        if (!isDeviceOwner(context)) return emptyList()
        val done = mutableListOf<String>()
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return done
        val admin = ComponentName(context, DeviceOwnerReceiver::class.java)
        for (pkg in listOf(Pinardin.PACKAGE, context.packageName)) {
            try {
                dpm.setUninstallBlocked(admin, pkg, true)
                done += "uninstall-block request submitted for $pkg"
            } catch (t: Throwable) {
                Log.w(TAG, "setUninstallBlocked($pkg) request failed", t)
            }
        }
        return done
    }

    /**
     * Device-admin state note.
     *
     * Honest limitation: the public DevicePolicyManager API exposes `isAdminActive` /
     * `removeActiveAdmin` but **no** way for a *third party* to re-activate somebody else's admin
     * (there is no public `setActiveAdmin`/`addActiveAdmin` in the SDK — verified against
     * android-37.2), and writing it needs the signature-only CHANGE_COMPONENT_ENABLED_STATE for
     * the component. So this reports the state truthfully and points at the only userland path
     that do work: Pinardin's own app re-registers its admin when it launches.
     */
    /**
     * r20: RETIRED. This method fabricated a definite "not registered" diagnosis from
     * unavailable evidence and is no longer called by production (summarize uses the frozen
     * report's final-snapshot-derived diagnoses). Kept as a neutral stub to avoid breaking
     * any external reference; always null.
     */
    fun adminNote(@Suppress("UNUSED_PARAMETER") context: Context): String? = null

    // ------------------------------------------------------------------ helpers

    private fun putInt(
        what: String, key: String, value: Int, context: Context,
        changed: MutableList<String>, blocked: MutableList<String>, tier: Tier,
        negativeAttempts: MutableList<String>? = null,
        op: ItemVerifier.OpId? = null,
        ops: MutableList<ItemVerifier.Attempt>? = null,
        negativeOps: MutableList<ItemVerifier.Attempt>? = null
    ): Boolean = try {
        val ok = Settings.Secure.putInt(context.contentResolver, key, value)
        if (ok) {
            changed += "$what rewritten (${tier.label})"
            // P0-03: the attempt record is minted HERE, at the accepted side effect.
            if (op != null && ops != null) ops += ItemVerifier.Attempt(op, changed.last())
        } else {
            blocked += "$what write returned false"
            negativeAttempts?.add("$what write returned false")
            if (op != null) negativeOps?.add(ItemVerifier.Attempt(op, "$what write returned false"))
        }
        ok
    } catch (se: SecurityException) {
        blocked += "$what denied (${se.javaClass.simpleName})"
        negativeAttempts?.add("$what denied (${se.javaClass.simpleName})")
        if (op != null) negativeOps?.add(ItemVerifier.Attempt(op, "$what denied (${se.javaClass.simpleName})"))
        false
    } catch (t: Throwable) {
        blocked += "$what failed (${t.javaClass.simpleName})"
        negativeAttempts?.add("$what failed (${t.javaClass.simpleName})")
        if (op != null) negativeOps?.add(ItemVerifier.Attempt(op, "$what failed (${t.javaClass.simpleName})"))
        false
    }

    private fun putString(
        what: String, key: String, value: String, context: Context,
        changed: MutableList<String>, blocked: MutableList<String>, tier: Tier,
        negativeAttempts: MutableList<String>? = null,
        op: ItemVerifier.OpId? = null,
        ops: MutableList<ItemVerifier.Attempt>? = null,
        negativeOps: MutableList<ItemVerifier.Attempt>? = null
    ): Boolean = try {
        val ok = Settings.Secure.putString(context.contentResolver, key, value)
        if (ok) {
            changed += "$what rewritten (${tier.label})"
            // P0-03: the attempt record is minted HERE, at the accepted side effect.
            if (op != null && ops != null) ops += ItemVerifier.Attempt(op, changed.last())
        } else {
            blocked += "$what write returned false"
            negativeAttempts?.add("$what write returned false")
            if (op != null) negativeOps?.add(ItemVerifier.Attempt(op, "$what write returned false"))
        }
        ok
    } catch (se: SecurityException) {
        blocked += "$what denied (${se.javaClass.simpleName})"
        negativeAttempts?.add("$what denied (${se.javaClass.simpleName})")
        if (op != null) negativeOps?.add(ItemVerifier.Attempt(op, "$what denied (${se.javaClass.simpleName})"))
        false
    } catch (t: Throwable) {
        blocked += "$what failed (${t.javaClass.simpleName})"
        negativeAttempts?.add("$what failed (${t.javaClass.simpleName})")
        if (op != null) negativeOps?.add(ItemVerifier.Attempt(op, "$what failed (${t.javaClass.simpleName})"))
        false
    }
}
