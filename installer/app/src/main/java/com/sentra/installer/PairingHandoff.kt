package com.sentra.installer

import android.content.Context
import android.content.Intent

/**
 * Pairing handoff for `haven-setup://open?code=CODE&session=TOKEN`.
 *
 * Mirrors Pinardin's TTL-bound handoff: the pairing params are stored when the
 * deep link arrives, live for 2 hours (7,200,000 ms), are appended to the child
 * app's launch intent as `code` / `session` extras, and are cleared after the
 * handoff has been delivered.
 */
object PairingHandoff {
    private const val PREFS = "haven_pairing"
    private const val KEY_CODE = "code"
    private const val KEY_SESSION = "session"
    private const val KEY_CREATED_AT = "created_at"

    /** Handoff parameters expire after 2 hours. */
    const val TTL_MS = 7_200_000L

    private val CODE_PATTERN = Regex("^[0-9]{4,8}$")
    private val SESSION_PATTERN = Regex("^[A-Za-z0-9_-]{1,64}$")

    /**
     * Stores a validated pairing handoff. Invalid input is ignored so a
     * malformed link can never poison a previously stored pairing.
     */
    fun store(context: Context, code: String?, session: String?, now: Long = System.currentTimeMillis()) {
        if (code == null || session == null) return
        if (!CODE_PATTERN.matches(code) || !SESSION_PATTERN.matches(session)) return
        prefs(context)
            .edit()
            .putString(KEY_CODE, code)
            .putString(KEY_SESSION, session)
            .putLong(KEY_CREATED_AT, now)
            .apply()
    }

    /** Returns a still-fresh handoff, or null when absent or expired (expired data is purged). */
    fun read(context: Context, now: Long = System.currentTimeMillis()): Pair<String, String>? {
        val stored = prefs(context)
        val code = stored.getString(KEY_CODE, null) ?: return null
        val session = stored.getString(KEY_SESSION, null) ?: return null
        val createdAt = stored.getLong(KEY_CREATED_AT, 0L)
        if (now - createdAt > TTL_MS || now < createdAt) {
            clear(context)
            return null
        }
        return code to session
    }

    /**
     * Appends `code` / `session` extras to [target] when the handoff is fresh.
     * Returns true when extras were added. Does not clear the stored pairing -
     * call [clear] once the child app has actually been launched.
     */
    fun appendTo(context: Context, target: Intent, now: Long = System.currentTimeMillis()): Boolean {
        val (code, session) = read(context, now) ?: return false
        target.putExtra(InstallContract.EXTRA_PAIRING_CODE, code)
        target.putExtra(InstallContract.EXTRA_PAIRING_SESSION, session)
        return true
    }

    fun clear(context: Context) {
        prefs(context).edit().clear().apply()
    }

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}