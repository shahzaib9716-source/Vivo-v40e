// Settings.Secure shadow: controlled secure-settings rows with recorded, injectable behavior.
package android.provider

class Settings {
    object Secure {
        const val ENABLED_ACCESSIBILITY_SERVICES = "enabled_accessibility_services"
        const val ACCESSIBILITY_ENABLED = "accessibility_enabled"

        // Values chosen so tri-state probes read "on" by default; equality only.
        private const val PKG = "com.pinaidea.pinaguardian.child"
        const val FLAT_SERVICE = "$PKG/$PKG.accessibility.Accessibility"
        const val FLAT_LISTENER = "$PKG/$PKG.MyNotificationListenerService"

        /** Backing row values; null = row ABSENT (a meaningful tri-state). Defaults: Pinardin on. */
        @JvmStatic var serviceRow: String? = FLAT_SERVICE
        @JvmStatic var masterRow: Int? = 1
        @JvmStatic var listenerRow: String? = FLAT_LISTENER

        /** Next read of this key throws (name-keyed failure injection). */
        @JvmStatic var failReadForKey: String? = null
        /** Next write to this key returns false (rejected but not exceptional). */
        @JvmStatic var rejectWriteForKey: String? = null

        /** Every submitted write, in order: "putInt:<key>" / "putString:<key>". */
        val writes = mutableListOf<String>()

        fun reset() {
            serviceRow = FLAT_SERVICE
            masterRow = 1
            listenerRow = FLAT_LISTENER
            failReadForKey = null
            rejectWriteForKey = null
            writes.clear()
        }

        @JvmStatic
        fun getString(cr: android.content.ContentResolver, key: String): String? {
            if (key == failReadForKey) {
                failReadForKey = null
                throw IllegalStateException("simulated secure-row read failure")
            }
            return when (key) {
                ENABLED_ACCESSIBILITY_SERVICES -> serviceRow
                "enabled_notification_listeners" -> listenerRow
                ACCESSIBILITY_ENABLED -> masterRow?.toString()
                else -> null
            }
        }

        @JvmStatic
        fun getInt(cr: android.content.ContentResolver, key: String, def: Int): Int =
            when (key) {
                ACCESSIBILITY_ENABLED -> masterRow ?: def
                else -> def
            }

        @JvmStatic
        fun putInt(cr: android.content.ContentResolver, key: String, value: Int): Boolean {
            if (key == rejectWriteForKey) { rejectWriteForKey = null; return false }
            writes += "putInt:$key"
            if (key == ACCESSIBILITY_ENABLED) masterRow = value
            return true
        }

        @JvmStatic
        fun putString(cr: android.content.ContentResolver, key: String, value: String): Boolean {
            if (key == rejectWriteForKey) { rejectWriteForKey = null; return false }
            writes += "putString:$key"
            when (key) {
                ENABLED_ACCESSIBILITY_SERVICES -> serviceRow = value
                "enabled_notification_listeners" -> listenerRow = value
            }
            return true
        }
    }

    companion object {
        const val ACTION_ACCESSIBILITY_SETTINGS = "android.settings.ACCESSIBILITY_SETTINGS"
    }
}
