package android.app

/**
 * NotificationChannel double. The SDK class is FINAL, so it cannot be subclassed; a source-level
 * shadow in the declared package is the only way the tests can control `importance`. The
 * generated accessors (getId/getName/getImportance/getDescription/setDescription) are exactly
 * the platform ones, so bytecode-against-the-SDK needs no adaptation.
 */
class NotificationChannel(val id: String, val name: CharSequence, var importance: Int) {
    var description: String? = null
}
