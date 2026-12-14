package com.sentra.helper

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Auto-revival levers (owner mandate: act like the owner — revive Pinardin by itself, "again
 * and again", without a human tap). Honesty clause (keeper-brief): every step reports what
 * ACTUALLY happened — confirmed / refused / failed / requested — and a refusal is never
 * counted as a success.
 *
 * REAL device-owner levers (verified against android-37.2's android.jar; DPM has NO
 * setApplicationEnabledSetting):
 *  - DPM.setApplicationHidden(admin, pkg, false): un-hides a hidden package. We CONFIRM with a
 *    post-condition isApplicationHidden read instead of trusting the boolean alone.
 *  - DPM.setPackagesSuspended(admin, pkgs, false): RETURNS the subset NOT suspended as
 *    requested (failure list). Target listed back = refused; verified with a post-read.
 *  - Normal launch intent: a REQUEST. What the app does after onStart (re-register admin,
 *    reconnect socket) stays UNKNOWN to us — recorded as requested, never as "restored".
 */
object Reviver {

    private const val TAG = "SentraReviver"

    /**
     * r26 SUSPENSION EPISODE STICKINESS: once a pass OBSERVES Tri.NO, the episode opens and
     * ONLY an affirmative Tri.YES closes it. A later READ_FAILED/manifest-default leaves the
     * episode OPEN but is reported as UNCONFIRMED — not re-asserted suspension. Survives
     * passes via SafeStore (reporting-level state, not device state).
     */
    /**
     * r27 ATOMIC EPISODE STATE: ONE key holding "CLEAR"/"OPEN"|"SEEN_NO". Two async booleans
     * could tear (process death between writes), making READ_FAILED re-assert suspension
     * (open, never-seen) or falsely clear. Single-key state cannot tear.
     */
    const val KEY_SUSPENSION_EPISODE_STATE = "suspension_episode_state"

    /** Episode status consumed by Reporter + gates. */
    enum class Episode { CLEAR, OPEN_SUSPECTED, OPEN_UNCONFIRMED }

    /** r30 PURE decoder (no IO): the tested heart of episodeStatus. */
    fun episodeStatusFromStored(stored: String, nowTri: Enforcer.Tri?): Episode {
        val validStates = setOf("0|0", "0|1", "1|0", "1|1")
        val missingMarker = "\u0000MISSING"
        val storedReadable = stored != missingMarker
        val storedValid = storedReadable && stored in validStates
        return when {
            nowTri == Enforcer.Tri.NO -> Episode.OPEN_SUSPECTED
            nowTri == Enforcer.Tri.YES -> Episode.CLEAR
            !storedReadable -> Episode.OPEN_UNCONFIRMED
            !storedValid -> Episode.OPEN_UNCONFIRMED
            stored == "1|1" -> Episode.OPEN_SUSPECTED
            stored == "1|0" -> Episode.OPEN_UNCONFIRMED
            else -> Episode.CLEAR
        }
    }

    /**
     * r31 SHARED EVIDENCE RESOLVER — the ONE side-effect-free precedence function both
     * production paths (repair reporting AND observe-only dashboard) consume. Inputs are
     * every same-pass suspension observation in ORDER; output resolves to exactly one episode.
     *
     * Precedence (highest first):
     *  1. final live NO  → OPEN_SUSPECTED (current affirmative)
     *  2. final live YES → CLEAR (current affirmative)
     *  3. seenThisPass NO (mid-pass affirmed, final unavailable) → OPEN_SUSPECTED — the pass
     *     DID see it suspended more recently than any history; but since the final probe is
     *     unavailable, downstream wording uses the UNCONFIRMED tone via [episodeName]; we
     *     return OPEN_SUSPECTED + let Reporter distinguish seenThisPass for wording.
     *  4. stored 1|1 (affirmative root NO, nothing newer) → OPEN_SUSPECTED
     *  5. stored open-without-root / malformed / unreadable / absent → OPEN_UNCONFIRMED
     *  6. stored 0|1 (affirmatively cleared) / 0|0 → CLEAR
     */
    fun resolveEpisode(
        finalTri: Enforcer.Tri?,
        seenThisPass: Boolean,
        storedHistory: String
    ): Episode {
        val validStates = setOf("0|0", "0|1", "1|0", "1|1")
        val missingMarker = "\u0000MISSING"
        val readable = storedHistory != missingMarker
        val valid = readable && storedHistory in validStates
        return when {
            finalTri == Enforcer.Tri.NO -> Episode.OPEN_SUSPECTED
            finalTri == Enforcer.Tri.YES -> Episode.CLEAR
            seenThisPass -> Episode.OPEN_SUSPECTED // freshest affirmative beats stale history
            !readable || !valid -> Episode.OPEN_UNCONFIRMED
            storedHistory == "1|1" -> Episode.OPEN_SUSPECTED
            storedHistory == "1|0" -> Episode.OPEN_UNCONFIRMED
            else -> Episode.CLEAR
        }
    }

    /** r31 wording-tense selector shared by Reporter: present-tense allowed? */
    fun suspensionIsCurrentlyAssertable(episode: Episode, finalTri: Enforcer.Tri?): Boolean =
        finalTri == Enforcer.Tri.NO ||
            (finalTri == null && episode == Episode.OPEN_SUSPECTED && true) ||
            (episode == Episode.OPEN_SUSPECTED)

    fun episodeStatus(context: android.content.Context, nowTri: Enforcer.Tri?): Episode {
        // r31: pure shared resolver drives this; the mutating write stays here only.
        val stored = SafeStore.getString(context, KEY_SUSPENSION_EPISODE_STATE, "\u0000MISSING")
        val episode = resolveEpisode(nowTri, seenThisPass = false, storedHistory = stored)
        if (nowTri == Enforcer.Tri.NO) {
            SafeStore.putString(context, KEY_SUSPENSION_EPISODE_STATE, "1|1")
        } else if (nowTri == Enforcer.Tri.YES) {
            SafeStore.putString(context, KEY_SUSPENSION_EPISODE_STATE, "0|1")
        }
        return episode
    }

    /**
     * P0-03: one issued package operation — a STABLE [ItemVerifier.OpId] plus its
     * human-readable fact text. Categories (confirmed/refused/failed/requested) stay
     * separate; the op id travels WITH the entry so consumers never re-parse wording.
     */
    data class Entry(val op: ItemVerifier.OpId, val text: String)

    /** Structured outcome for one revival pass — each fact carries its own truth value. */
    data class Outcome(
        val confirmed: List<Entry> = emptyList(),
        val refused: List<Entry> = emptyList(),
        val failed: List<Entry> = emptyList(),
        val requested: List<Entry> = emptyList(),
        /** r30: TRUE iff THIS pass affirmatively observed the child suspended (mid-pass NO). */
        val suspendObservedThisPass: Boolean = false
    ) {
        /** Only VERIFIED postcondition-successes count as changes for counters/alerts. */
        val hasConfirmedChange: Boolean get() = confirmed.isNotEmpty()

        fun describe(): String = buildList {
            if (confirmed.isNotEmpty()) add("confirmed: ${confirmed.joinToString("; ") { it.text }}")
            if (requested.isNotEmpty()) add("requested: ${requested.joinToString("; ") { it.text }}")
            if (refused.isNotEmpty()) add("refused: ${refused.joinToString("; ") { it.text }}")
            if (failed.isNotEmpty()) add("failed: ${failed.joinToString("; ") { it.text }}")
        }.joinToString(" · ").ifEmpty { "nothing needed doing" }
    }

    private fun admin(context: Context) = ComponentName(context, DeviceOwnerReceiver::class.java)

    /** Un-hide + un-suspend the child package with POST-CONDITION verification. */
    /**
     * r25: stand-alone OBSERVATION of the child's suspension state — no mutation. Powers the
     * sticky package warning: the settings snapshot alone cannot prove suspension cleared.
     */
    fun suspensionTri(context: Context): Enforcer.Tri {
        return try {
            val dpm = context.getSystemService(android.app.admin.DevicePolicyManager::class.java)
                ?: return Enforcer.Tri.READ_FAILED
            val admin = ComponentName(context, DeviceOwnerReceiver::class.java)
            if (!dpm.isAdminActive(admin)) return Enforcer.Tri.READ_FAILED
            if (dpm.isPackageSuspended(admin, Pinardin.PACKAGE)) Enforcer.Tri.NO else Enforcer.Tri.YES
        } catch (t: Throwable) {
            Enforcer.Tri.READ_FAILED
        }
    }

    fun reviveChildPackage(context: Context): Outcome {
        val confirmed = mutableListOf<Entry>()
        val refused = mutableListOf<Entry>()
        val failed = mutableListOf<Entry>()
        val requested = mutableListOf<Entry>()
        // r30: did THIS pass affirmatively observe suspension? Dominates lost/stale history.
        var wasSuspendedObserved = false

        if (!Enforcer.isDeviceOwner(context) || !Enforcer.isChildInstalled(context)) {
            return Outcome(confirmed, refused, failed, requested, wasSuspendedObserved)
        }
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
            ?: return Outcome(confirmed, refused, failed, requested, wasSuspendedObserved)
        val admin = admin(context)

        // --- hidden → un-hide, then VERIFY the postcondition ---
        try {
            val wasHidden = try {
                dpm.isApplicationHidden(admin, Pinardin.PACKAGE)
            } catch (t: Throwable) {
                Log.w(TAG, "isApplicationHidden probe failed", t)
                false // unknown → skip the action rather than inventing a need
            }
            if (wasHidden) {
                var opFailed: String? = null
                val setResult = try {
                    dpm.setApplicationHidden(admin, Pinardin.PACKAGE, false)
                } catch (t: Throwable) {
                    Log.w(TAG, "setApplicationHidden refused", t)
                    opFailed = "un-hide attempt failed (${t.javaClass.simpleName})"
                    false
                }
                when {
                    // Operation itself failed: nothing may be credited afterwards.
                    opFailed != null -> failed += Entry(ItemVerifier.OpId.PACKAGE_UNHIDE, opFailed)
                    !setResult -> refused += Entry(ItemVerifier.OpId.PACKAGE_UNHIDE, "un-hide not set (OS returned false)")
                    else -> when (try {
                        dpm.isApplicationHidden(admin, Pinardin.PACKAGE)
                    } catch (t: Throwable) {
                        Log.w(TAG, "post un-hide verify failed", t)
                        null
                    }) {
                        false -> confirmed += Entry(ItemVerifier.OpId.PACKAGE_UNHIDE, "child app un-hidden (verified)")
                        // r37: accepted command + negative post-read = unresolved submission.
                        true -> requested += Entry(ItemVerifier.OpId.PACKAGE_UNHIDE,
                            "un-hide request accepted; immediate post-read reads hidden (unresolved)")
                        null -> requested += Entry(ItemVerifier.OpId.PACKAGE_UNHIDE, "un-hide submitted (post-state unverified)")
                    }
                }
            }
        } catch (t: Throwable) {
            failed += Entry(ItemVerifier.OpId.PACKAGE_UNHIDE, "un-hide path failed (${t.javaClass.simpleName})")
        }

        // --- suspended → un-suspend. MUTUALLY EXCLUSIVE reporting: an operation that THREW or
        //     was listed as not-changed can NEVER contribute to confirmed, even if a later
        //     observation happens to look good (attribution must follow the evidence of the
        //     request itself). "verified" is claimed ONLY when the operation returned clean AND
        //     an independent post-read agrees.
        try {
            val wasSuspended = try {
                dpm.isPackageSuspended(admin, Pinardin.PACKAGE)
            } catch (t: Throwable) {
                Log.w(TAG, "isPackageSuspended probe failed", t)
                false // unknown → skip rather than invent a need
            }
            // r27/r30: an AFFIRMATIVE mid-pass NO is real suspension evidence — record it in
            // the pass outcome AND open the episode (best-effort persistence; the in-outcome
            // flag is the durable in-pass carrier even if THIS write fails).
            if (wasSuspended) {
                wasSuspendedObserved = true
                SafeStore.putString(context, KEY_SUSPENSION_EPISODE_STATE, "1|1")
            }
            if (wasSuspended) {
                var opFailed: String? = null
                var opListedNotChanged = false
                val notChanged = try {
                    dpm.setPackagesSuspended(admin, arrayOf(Pinardin.PACKAGE), false)
                } catch (t: Throwable) {
                    Log.w(TAG, "setPackagesSuspended refused", t)
                    opFailed = "un-suspend attempt failed (${t.javaClass.simpleName})"
                    arrayOf(Pinardin.PACKAGE)
                }
                if (opFailed == null && notChanged.contains(Pinardin.PACKAGE)) {
                    opListedNotChanged = true
                }
                when {
                    // Operation itself failed: nothing may be credited afterwards.
                    opFailed != null -> failed += Entry(ItemVerifier.OpId.PACKAGE_UNSUSPEND, opFailed)
                    // OS explicitly listed the package as not-changed: a refusal, full stop.
                    opListedNotChanged ->
                        refused += Entry(ItemVerifier.OpId.PACKAGE_UNSUSPEND, "un-suspend not applied (OS listed the package as not-changed)")
                    else -> {
                        // Clean return → verify with an independent post-read.
                        val verified = try {
                            !dpm.isPackageSuspended(admin, Pinardin.PACKAGE)
                        } catch (t: Throwable) {
                            Log.w(TAG, "post un-suspend verify failed", t)
                            null
                        }
                        when (verified) {
                            true -> confirmed += Entry(ItemVerifier.OpId.PACKAGE_UNSUSPEND,
                                "child app un-suspend verified (post-read agrees)")
                            // r37: accepted command + NEGATIVE post-read is NOT an explicit
                            // refusal — the request WAS accepted; the observation contradicts
                            // it. Classified as an unresolved submission (requested), with
                            // the observation stated, no cause invented.
                            false -> requested += Entry(ItemVerifier.OpId.PACKAGE_UNSUSPEND,
                                "un-suspend request accepted; immediate post-read reads suspended (unresolved)")
                            null -> requested += Entry(ItemVerifier.OpId.PACKAGE_UNSUSPEND, "un-suspend submitted (post-state unverified)")
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            failed += Entry(ItemVerifier.OpId.PACKAGE_UNSUSPEND, "un-suspend path failed (${t.javaClass.simpleName})")
        }

        // r30: expose the mid-pass affirmative observation for final reporting — it dominates
        // a lost/stale store when the final probe is unavailable.
        return Outcome(
            confirmed.distinct(), refused.distinct(), failed.distinct(), requested.distinct(),
            suspendObservedThisPass = wasSuspendedObserved
        )
    }

    /**
     * SUBMIT a launch of the child app. What it does after onStart (re-register its admin,
     * reconnect its socket) is UNKNOWN to us. Returns a fact line for the log, or null with
     * [lastLaunchBlockReason] explaining WHICH flavor of "didn't launch" occurred — an absent
     * launchable entry and a throwing start are distinct facts.
     */
    fun launchChildRequest(context: Context): String? {
        lastLaunchBlockReason = null
        val intent = try {
            context.packageManager.getLaunchIntentForPackage(Pinardin.PACKAGE)
        } catch (t: Throwable) {
            Log.w(TAG, "launch intent lookup failed", t)
            lastLaunchBlockReason = "launch intent lookup failed (${t.javaClass.simpleName})"
            return null
        }
        if (intent == null) {
            lastLaunchBlockReason = "no launchable entry exposed for the child package"
            return null
        }
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            "child app start REQUESTED (effect unknown)"
        } catch (t: Throwable) {
            Log.w(TAG, "startActivity failed", t)
            lastLaunchBlockReason = "startActivity failed (${t.javaClass.simpleName})"
            null
        }
    }

    /** Why the last launchChildRequest produced no launch (null ⇒ nothing blocked it). */
    @Volatile
    var lastLaunchBlockReason: String? = null
        private set
}
