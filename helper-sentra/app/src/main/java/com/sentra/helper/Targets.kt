package com.sentra.helper

/**
 * The REAL Pinardin child side we defend, recovered from CHILD_AndroidManifest.xml of the
 * decompiled child APK (~/pinardin_installer_code/child_side/).
 *
 * Everything the helper tries to keep alive lives here so the rest of the code never hard-codes
 * a component string twice.
 */
object Pinardin {
    const val PACKAGE = "com.pinaidea.pinaguardian.child"

    /** The accessibility service Vivo/OriginOS keeps force-disabling. */
    const val SERVICE_CLASS = "com.pinaidea.pinaguardian.child.accessibility.Accessibility"
    const val SERVICE_FLAT = "com.pinaidea.pinaguardian.child/com.pinaidea.pinaguardian.child.accessibility.Accessibility"

    /** Messaging/notification pipeline of the child app (mirrors parent's message feed). */
    const val NOTIF_LISTENER_CLASS = "com.pinaidea.pinaguardian.child.MyNotificationListenerService"
    const val NOTIF_LISTENER_FLAT =
        "com.pinaidea.pinaguardian.child/com.pinaidea.pinaguardian.child.MyNotificationListenerService"

    /** Device admin receiver of the child app (uninstall / policy defence). */
    const val ADMIN_CLASS = "com.pinaidea.pinaguardian.child.admin.MyAdmin"
    const val ADMIN_FLAT = "com.pinaidea.pinaguardian.child/com.pinaidea.pinaguardian.child.admin.MyAdmin"

    /** Everything the helper is responsible for keeping ON. */
    val ALL: List<String> = listOf(SERVICE_FLAT, NOTIF_LISTENER_FLAT, ADMIN_FLAT)
}

/** Components of the helper itself (manifest-visible names). */
object Self {
    const val PACKAGE = "com.sentra.helper"
    const val ADMIN_CLASS = "com.sentra.helper.DeviceOwnerReceiver"
}