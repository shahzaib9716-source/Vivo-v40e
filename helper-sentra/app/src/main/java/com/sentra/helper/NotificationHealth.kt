package com.sentra.helper

import android.app.NotificationManager
import android.content.Context
import android.util.Log

/**
 * Notification health for the dashboard (r55 / P0-05).
 *
 * "Alert could not be posted" has five very different causes, and the parent needs to know
 * WHICH one applies — a muted channel is fixed on a different screen than a denied permission.
 * They are therefore distinct states with their own wording, in a fixed precedence: an
 * allow/deny setting outranks a channel setting, which outranks the last delivery outcome.
 *
 * Read-only by design: nothing here writes a system or user notification setting, so the
 * parent's own choices always win. The delivery fact comes from the durable journal record, so
 * it survives a process death (an in-memory flag would silently reset to "fine").
 *
 * No child content: these lines only ever talk about switches and delivery.
 */
object NotificationHealth {

    private const val TAG = "SentraNotifHealth"

    enum class State { OK, PERMISSION_DENIED, GLOBALLY_DISABLED, CHANNEL_BLOCKED, POST_FAILED, UNKNOWN_DELIVERY, PERMISSION_UNKNOWN }

    data class Snapshot(val state: State)

    fun label(state: State): String = when (state) {
        State.OK -> "OK"
        State.PERMISSION_DENIED -> "PERMISSION DENIED"
        State.PERMISSION_UNKNOWN -> "PERMISSION UNKNOWN"
        State.GLOBALLY_DISABLED -> "NOTIFICATIONS OFF"
        State.CHANNEL_BLOCKED -> "CHANNEL BLOCKED"
        State.POST_FAILED -> "POSTING FAILED"
        State.UNKNOWN_DELIVERY -> "DELIVERY UNKNOWN"
    }

    fun line(state: State): String = when (state) {
        State.OK ->
            "Notification health: OK — Android accepted the last alert. Accepted is not proof " +
                "it was seen; check the phone's notification shade."
        State.PERMISSION_UNKNOWN ->
            "Notification health: PERMISSION UNKNOWN — Android could not report the current notification permission."
        State.PERMISSION_DENIED ->
            "Notification health: PERMISSION DENIED — Android has not allowed notifications for " +
                "this app, so alerts cannot arrive. Checks and repairs still run; results stay " +
                "on this screen."
        State.GLOBALLY_DISABLED ->
            "Notification health: NOTIFICATIONS OFF — notifications are switched off for " +
                "Pinardin Helper in the system settings, so alerts are only written to the log."
        State.CHANNEL_BLOCKED ->
            "Notification health: CHANNEL BLOCKED — the \"Pinardin enforcement\" channel is " +
                "muted or blocked for this app."
        State.POST_FAILED ->
            "Notification health: POSTING FAILED — the last alert could not be handed to " +
                "Android at all (no notification service, or it refused the post)."
        State.UNKNOWN_DELIVERY ->
            "Notification health: DELIVERY UNKNOWN — no alert has been confirmed as handed to " +
                "Android since the app started; it may or may not have arrived."
    }

    /**
     * Pure precedence, so the ordering is testable without a device.
     * Denial, system and channel blocks and an actual post failure take precedence over an unreadable permission.
     */
    fun classify(
        permissionGranted: Boolean?,
        globallyEnabled: Boolean?,
        channelBlocked: Boolean?,
        delivery: PassJournal.DeliveryState
    ): State = when {
        permissionGranted == false -> State.PERMISSION_DENIED
        globallyEnabled == false -> State.GLOBALLY_DISABLED
        channelBlocked == true -> State.CHANNEL_BLOCKED
        delivery == PassJournal.DeliveryState.FAILED -> State.POST_FAILED
        // A past acceptance cannot confirm a permission that we cannot read now.
        permissionGranted == null -> State.PERMISSION_UNKNOWN
        delivery == PassJournal.DeliveryState.ACCEPTED -> State.OK
        // UNCONFIRMED / ATTEMPTED / NONE, and anything unreadable: never claim OK.
        else -> State.UNKNOWN_DELIVERY
    }

    /** Which states are fixable by opening a settings screen. */
    fun needsSettings(state: State): Boolean = when (state) {
        State.PERMISSION_DENIED, State.GLOBALLY_DISABLED, State.CHANNEL_BLOCKED -> true
        else -> false
    }

    /**
     * Full probe, for callers that have no journal snapshot of their own: the delivery fact
     * is read from the journal HERE.
     */
    fun snapshot(context: Context): Snapshot = snapshot(context, PassJournal.delivery(context))

    /**
     * r57-B (D10): classify against a delivery the CALLER already owns. The console pairs
     * this with its ONE locked [PassJournal.dashboard] snapshot — no second journal read
     * behind the dashboard's back, so a pass landing between the two observations can no
     * longer render "accepted" health beside "not confirmed" in one screen.
     */
    fun snapshot(context: Context, delivery: PassJournal.Delivery): Snapshot {
        // Use the same API boundary as the sender. Before API 33 there is no runtime
        // permission to query. On newer versions a failed read is not a grant.
        val permissionGranted = try {
            Notifier.postPermissionGranted(context)
        } catch (_: RuntimeException) {
            null
        }

        var globallyEnabled: Boolean? = null
        var channelBlocked: Boolean? = null
        val nm = try {
            context.getSystemService(NotificationManager::class.java)
        } catch (t: Throwable) {
            Log.w(TAG, "notification service unavailable", t)
            null
        }
        if (nm != null) {
            globallyEnabled = try {
                nm.areNotificationsEnabled()
            } catch (t: Throwable) {
                null
            }
            channelBlocked = try {
                nm.getNotificationChannel(Notifier.CHANNEL_ALERTS)
                    ?.importance == NotificationManager.IMPORTANCE_NONE
            } catch (t: Throwable) {
                null
            }
        }

        return Snapshot(classify(permissionGranted, globallyEnabled, channelBlocked, delivery.state))
    }
}
