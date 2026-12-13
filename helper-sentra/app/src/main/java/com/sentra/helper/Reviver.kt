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

    fun episodeStatus(context: android.content.Context, nowTri: Enforcer.Tri?): Episode {
        // r29 SEMANTIC DECODE (strict grammar retained):
        //  "1|1" = open episode WITH an affirmative NO observation at its root.
        //  "1|0" = open episode WITHOUT any recorded affirmative NO (history-unknown, never
        //          present-tense suspension).
        //  "0|1" = previously-suspended, affirmatively cleared.
        //  "0|0" = never suspended.
        //  Absent/malformed = history unknown → OPEN_UNCONFIRMED (warning visible, neutral).
        val validStates = setOf("0|0", "0|1", "1|0", "1|1")
        val stored = SafeStore.getString(context, KEY_SUSPENSION_EPISODE_STATE, "")
        val storedValid = stored in validStates
        return when {
            nowTri == Enforcer.Tri.NO -> {
                SafeStore.putString(context, KEY_SUSPENSION_EPISODE_STATE, "1|1")
                Episode.OPEN_SUSPECTED // affirmative CURRENT evidence: present tense is honest
            }
            nowTri == Enforcer.Tri.YES -> {
                SafeStore.putString(context, KEY_SUSPENSION_EPISODE_STATE, "0|1")
                Episode.CLEAR
            }
            !storedValid -> Episode.OPEN_UNCONFIRMED // history unknown: NEITHER tense asserted
            stored == "1|1" -> Episode.OPEN_SUSPECTED // affirmative NO at root: 'suspended' OK
            stored == "1|0" -> Episode.OPEN_UNCONFIRMED // no root evidence: neutral wording only
            else -> Episode.CLEAR // "0|1" (cleared) or "0|0" (never)
        }
    }

    /** Structured outcome for one revival pass — each fact carries its own truth value. */
    data class Outcome(
        val confirmed: List<String> = emptyList(),
        val refused: List<String> = emptyList(),
        val failed: List<String> = emptyList(),
        val requested: List<String> = emptyList()
    ) {
        /** Only VERIFIED postcondition-successes count as changes for counters/alerts. */
        val hasConfirmedChange: Boolean get() = confirmed.isNotEmpty()

        fun describe(): String = buildList {
            if (confirmed.isNotEmpty()) add("confirmed: ${confirmed.joinToString("; ")}")
            if (requested.isNotEmpty()) add("requested: ${requested.joinToString("; ")}")
            if (refused.isNotEmpty()) add("refused: ${refused.joinToString("; ")}")
            if (failed.isNotEmpty()) add("failed: ${failed.joinToString("; ")}")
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
        val confirmed = mutableListOf<String>()
        val refused = mutableListOf<String>()
        val failed = mutableListOf<String>()
        val requested = mutableListOf<String>()

        if (!Enforcer.isDeviceOwner(context) || !Enforcer.isChildInstalled(context)) {
            return Outcome(confirmed, refused, failed, requested)
        }
        val dpm = context.getSystemService(DevicePolicyManager::class.java)
            ?: return Outcome(confirmed, refused, failed, requested)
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
                    opFailed != null -> failed += opFailed
                    !setResult -> refused += "un-hide not set (OS returned false)"
                    else -> when (try {
                        dpm.isApplicationHidden(admin, Pinardin.PACKAGE)
                    } catch (t: Throwable) {
                        Log.w(TAG, "post un-hide verify failed", t)
                        null
                    }) {
                        false -> confirmed += "child app un-hidden (verified)"
                        true -> refused += "un-hide command accepted but the app still reads hidden"
                        null -> requested += "un-hide submitted (post-state unverified)"
                    }
                }
            }
        } catch (t: Throwable) {
            failed += "un-hide path failed (${t.javaClass.simpleName})"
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
            // r27: an AFFIRMATIVE mid-pass NO is real suspension evidence — open the episode
            // RIGHT HERE so it survives even if the final snapshot probe is unavailable.
            if (wasSuspended) {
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
                    opFailed != null -> failed += opFailed
                    // OS explicitly listed the package as not-changed: a refusal, full stop.
                    opListedNotChanged ->
                        refused += "un-suspend not applied (OS listed the package as not-changed)"
                    else -> {
                        // Clean return → verify with an independent post-read.
                        val verified = try {
                            !dpm.isPackageSuspended(admin, Pinardin.PACKAGE)
                        } catch (t: Throwable) {
                            Log.w(TAG, "post un-suspend verify failed", t)
                            null
                        }
                        when (verified) {
                            true -> confirmed += "child app un-suspended (verified)"
                            false -> refused += "un-suspend command accepted but the app still reads suspended"
                            null -> requested += "un-suspend submitted (post-state unverified)"
                        }
                    }
                }
            }
        } catch (t: Throwable) {
            failed += "un-suspend path failed (${t.javaClass.simpleName})"
        }

        return Outcome(confirmed.distinct(), refused.distinct(), failed.distinct(), requested.distinct())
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
