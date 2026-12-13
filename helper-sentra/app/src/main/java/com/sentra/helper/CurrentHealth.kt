package com.sentra.helper

import android.content.Context
import android.os.Build

/** Shared context helpers for surfaces that need the current snapshot without re-probing heavily. */
object CurrentHealth {
    /**
     * A light-weight current snapshot for post-pass wording (dashboard toast/boot surfaces).
     * NOT used inside the repair pass itself — that uses the pass's own post-pass snapshot.
     */
    fun snapshot(context: Context): Health? = try {
        Enforcer.health(context)
    } catch (t: Throwable) {
        null
    }

    fun healthIfKnown(context: Context): Health? = snapshot(context)
}
