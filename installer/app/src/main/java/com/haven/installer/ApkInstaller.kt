package com.haven.installer

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import java.io.File

/**
 * Sideloads an APK through a [PackageInstaller] session.
 *
 * The status broadcast is delivered to [ApkInstallReceiver] through an
 * explicit, package-scoped PendingIntent. FLAG_MUTABLE is mandatory there:
 * the system fills in `PackageInstaller.EXTRA_STATUS` (and `Intent.EXTRA_INTENT`
 * for the confirmation prompt) at send time, and an immutable PendingIntent
 * would drop those extras.
 */
object ApkInstaller {

    @Throws(Exception::class)
    fun install(context: Context, apk: File, childPackage: String): Int {
        // Callers must have verified the SHA-256 of [apk] first (see DownloadUtil).
        require(apk.isFile) { "APK not found: $apk" }

        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(childPackage)
            setSize(apk.length())
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                setPackageSource(PackageInstaller.PACKAGE_SOURCE_LOCAL_FILE)
            }
        }

        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("child.apk", 0, apk.length()).use { output ->
                apk.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                    }
                }
                session.fsync(output)
            }

            val statusIntent = Intent(context, ApkInstallReceiver::class.java)
                .setPackage(context.packageName)
                .setAction(ApkInstallReceiver.ACTION_INSTALL_STATUS)
            val statusPendingIntent = PendingIntent.getBroadcast(
                context,
                sessionId,
                statusIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            session.commit(statusPendingIntent.intentSender)
            session.close()
        }
        return sessionId
    }
}