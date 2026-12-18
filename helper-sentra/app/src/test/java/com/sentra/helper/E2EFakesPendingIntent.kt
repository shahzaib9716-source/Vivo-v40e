package android.app

import android.content.Context
import android.content.Intent

/**
 * r60-B (G12): records the DESTINATION Intent of a notification tap so tests can assert where
 * the decorated notification leads (settings page vs. the activity), not just that it exists.
 */
class PendingIntent(val intent: Intent?, val requestCode: Int, val flags: Int) {
    companion object {
        const val FLAG_IMMUTABLE: Int = 0x04000000
        const val FLAG_UPDATE_CURRENT: Int = 0x08000000
        @JvmStatic
        fun getActivity(context: Context, requestCode: Int, intent: Intent?, flags: Int): PendingIntent =
            PendingIntent(intent, requestCode, flags)
    }
}
