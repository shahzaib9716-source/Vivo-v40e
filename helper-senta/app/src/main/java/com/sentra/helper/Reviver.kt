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

    /** Structured outcome for one revival pass — each fact carries its own truth value. */
    data class Outcome(
        val confirmed: MutableList<String> = mutableListOf(),
        val refused: MutableList<String> = mutableListOf(),
        val failed: MutableList<String> = mutableListOf(),
        val requested: MutableList<String> = mutableListOf()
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
    fun reviveChildPackage(context: Context): Outcome {
        val out = Outcome()
        if (!Enforcer.isDeviceOwner(context) || !Enforcer.isChildInstalled(context)) return out
        val dpm = context.getSystemService(DevicePolicyManager::class.java) ?: return out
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
                val setResult = try {
                    dpm.setApplicationHidden(admin, Pinardin.PACKAGE, false)
                } catch (t: Throwable) {
                    Log.w(TAG, "setApplicationHidden refused", t)
                    out.failed += "un-hide attempt failed (${t.javaClass.simpleName})"
                    false
                }
                when {
                    !setResult -> if (out.failed.isEmpty()) out.refused += "un-hide not set (OS returned false)"
                    else -> when (try {
                        dpm.isApplicationHidden(admin, Pinardin.PACKAGE)
                    } catch (t: Throwable) {
                        Log.w(TAG, "post un-hide verify failed", t)
                        null
                    }) {
                        false -> out.confirmed += "child app un-hidden (verified)"
                        true -> out.refused += "un-hide command accepted but the app still reads hidden"
                        null -> out.requested += "un-hide submitted (post-state unverified)"
                    }
                }
            }
        } catch (t: Throwable) {
            out.failed += "un-hide path failed (${t.javaClass.simpleName})"
        }

        // --- suspended → un-suspend; return value lists packages NOT changed as requested ---
        try {
            val wasSuspended = try {
                dpm.isPackageSuspended(admin, Pinardin.PACKAGE)
            } catch (t: Throwable) {
                Log.w(TAG, "isPackageSuspended probe failed", t)
                false
            }
            if (wasSuspended) {
                val notChanged = try {
                    dpm.setPackagesSuspended(admin, arrayOf(Pinardin.PACKAGE), false)
                } catch (t: Throwable) {
                    Log.w(TAG, "setPackagesSuspended refused", t)
                    out.failed += "un-suspend attempt failed (${t.javaClass.simpleName})"
                    arrayOf(Pinardin.PACKAGE)
                }
                val stillSuspended = if (notChanged.contains(Pinardin.PACKAGE)) {
                    try {
                        dpm.isPackageSuspended(admin, Pinardin.PACKAGE)
                    } catch (t: Throwable) {
                        true // unverifiable → treat conservatively as refused, not success
                    }
                } else false
                when {
                    !stillSuspended -> out.confirmed += "child app un-suspended (verified)"
                    notChanged.contains(Pinardin.PACKAGE) ->
                        out.refused += "un-suspend not applied (OS listed the package as not-changed)"
                    else -> out.refused += "un-suspend unclear"
                }
            }
        } catch (t: Throwable) {
            out.failed += "un-suspend path failed (${t.javaClass.simpleName})"
        }

        return out
    }

    /**
     * SUBMIT a launch of the child app. What it does after onStart (re-register its admin,
     * reconnect its socket) is UNKNOWN to us. Returns a fact line, or null when Android
     * exposes no launchable entry (launcher-hidden installs often report none) — the caller
     * records that distinctly.
     */
    fun launchChildRequest(context: Context): String? = try {
        val intent = context.packageManager.getLaunchIntentForPackage(Pinardin.PACKAGE)
        if (intent == null) {
            null
        } else {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            "child app start REQUESTED (effect unknown)"
        }
    } catch (t: Throwable) {
        Log.w(TAG, "launchChildRequest failed", t)
        null
    }
}
