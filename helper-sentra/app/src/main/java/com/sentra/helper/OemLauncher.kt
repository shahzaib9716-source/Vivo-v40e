package com.sentra.helper

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.net.toUri

/**
 * Glue around [OemScreens]: resolve → launch → remember which candidate worked on THIS model.
 *
 * Resolution, not hope: an OEM component that does not exist on this ROM throws (or resolves to
 * nothing), so every candidate is probed with PackageManager first and only the first resolvable
 * one is fired. The winner index is persisted per [KnowledgeMap.modelKey], so the model-specific
 * knowledge map learns with use.
 */
object OemLauncher {

    private const val TAG = "SentraOemLauncher"

    fun modelKey(): String = KnowledgeMap.modelKey(Build.MANUFACTURER, Build.MODEL)

    private fun candidateIntent(target: OemTarget): Intent =
        Intent().apply {
            component = ComponentName(target.pkg, target.cls)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    private fun resolvable(context: Context, intent: Intent): Boolean = try {
        context.packageManager.resolveActivity(intent, 0) != null
    } catch (t: Throwable) {
        false
    }

    /** First candidate of [screen] that exists on this ROM, honouring the learned index. */
    fun bestTarget(context: Context, screen: OemScreen): OemTarget? {
        val remembered = KnowledgeMap.parseRemembered(
            SafeStore.getString(context, KnowledgeMap.prefKey(modelKey(), screen.id), ""),
            screen.targets.size
        )
        val order = KnowledgeMap.orderIndices(screen.targets.size, remembered)
        for (idx in order) {
            val target = screen.targets[idx]
            if (resolvable(context, candidateIntent(target))) return target
        }
        return null
   }

    /** Fire the OEM screen for [screenId]; returns the id of the target actually used (or null). */
    fun launchScreen(context: Context, screen: OemScreen): String? {
        val remembered = KnowledgeMap.parseRemembered(
            SafeStore.getString(context, KnowledgeMap.prefKey(modelKey(), screen.id), ""),
            screen.targets.size
        )
        val order = KnowledgeMap.orderIndices(screen.targets.size, remembered)
        for (idx in order) {
            val target = screen.targets[idx]
            val intent = candidateIntent(target)
            if (!resolvable(context, intent)) continue
            return try {
                context.startActivity(intent)
                SafeStore.putString(context, KnowledgeMap.prefKey(modelKey(), screen.id), idx.toString())
                Log.i(TAG, "launched ${screen.id} → ${target.flat}")
                target.id
            } catch (t: Throwable) {
                Log.w(TAG, "launch failed for ${target.flat}", t)
                null
            }
        }
        return launchGeneric(context, screen.id)
    }

    /** Always-available AOSP fallbacks, so a button never just silently does nothing. */
    private fun genericFor(screenId: String): Intent? = when (screenId) {
        OemScreens.VIVO_AUTOSTART.id,
        OemScreens.VIVO_BACKGROUND.id -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData("package:${Pinardin.PACKAGE}".toUri())
        OemScreens.VIVO_FLOAT.id -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData("package:${Pinardin.PACKAGE}".toUri())
        ScreenIds.ACCESSIBILITY -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        ScreenIds.NOTIF_LISTENER -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        ScreenIds.BATTERY -> Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        else -> null
    }

    fun launchGeneric(context: Context, screenId: String): String? {
        val intent = genericFor(screenId) ?: return null
        return try {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            "generic:$screenId"
        } catch (t: Throwable) {
            Log.w(TAG, "generic launch failed for $screenId", t)
            null
        }
    }

    /** Which OEM screens *resolve* on this handset right now (shown in the status screen). */
    fun availableScreenTitles(context: Context): List<String> =
        OemScreens.forDevice(Build.BRAND, Build.MANUFACTURER).mapNotNull { screen ->
            bestTarget(context, screen)?.let { "${screen.title} → ${it.flat}" }
        }

    /** Which battery screen is available (used by the UI shortcut). */
    fun launchBattery(context: Context) = launchGeneric(context, ScreenIds.BATTERY)

    fun launchAccessibility(context: Context) = launchGeneric(context, ScreenIds.ACCESSIBILITY)

    fun launchNotificationListener(context: Context) = launchGeneric(context, ScreenIds.NOTIF_LISTENER)
}

/** Virtual "screen ids" that do not map to OEM components. */
object ScreenIds {
    const val ACCESSIBILITY = "a11y_settings"
    const val NOTIF_LISTENER = "notif_listener_settings"
    const val BATTERY = "battery_optimisation"
}