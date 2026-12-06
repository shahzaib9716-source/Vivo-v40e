package com.sentra.installer

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller

/**
 * Receives PackageInstaller session status broadcasts.
 *
 * - `STATUS_PENDING_USER_ACTION` -> launch the system confirmation prompt
 *   (`Intent.EXTRA_INTENT`) so the user approves the sideload.
 * - `STATUS_SUCCESS` -> the child app is installed.
 * - anything else -> a failure, reported with status code / message.
 *
 * Every outcome is re-published inside the app as [ACTION_INSTALL_STATUS] so
 * [MainInstallerActivity] can drive its Download / Installing / Done states.
 */
class ApkInstallReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_INSTALL_STATUS = "com.haven.installer.action.INSTALL_STATUS"
        const val EXTRA_STATE = "com.haven.installer.extra.INSTALL_STATE"
        const val EXTRA_DETAIL = "com.haven.installer.extra.INSTALL_DETAIL"

        const val STATE_PROMPTING = "prompting"
        const val STATE_INSTALLED = "installed"
        const val STATE_FAILED = "failed"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirmation = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirmation == null) {
                    publish(context, STATE_FAILED, "Install prompt missing")
                    return
                }
                confirmation.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                try {
                    context.startActivity(confirmation)
                    publish(context, STATE_PROMPTING, null)
                } catch (e: Exception) {
                    publish(context, STATE_FAILED, "Could not show install prompt: ${e.message}")
                }
            }

            PackageInstaller.STATUS_SUCCESS -> publish(context, STATE_INSTALLED, null)

            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                publish(context, STATE_FAILED, "status=$status${message?.let { " $it" } ?: ""}")
            }
        }
    }

    private fun publish(context: Context, state: String, detail: String?) {
        val update = Intent(ACTION_INSTALL_STATUS)
            .setPackage(context.packageName)
            .putExtra(EXTRA_STATE, state)
        if (detail != null) update.putExtra(EXTRA_DETAIL, detail)
        context.sendBroadcast(update)
    }
}