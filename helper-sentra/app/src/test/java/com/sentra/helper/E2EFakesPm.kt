package android.content.pm

/**
 * Plain shadow providing the exact members the production pipeline invokes. Test compilation
 * resolves `android.content.pm` types to these sources (module sources win over android.jar),
 * while production bytecode links against the real android.jar whose jar-level class name this
 * class shadows on the unit-test runtime classpath.
 */
class PackageManager {
    fun getPackageInfo(packageName: String, flags: Int): PackageInfo {
        if (packageName == "missing.pkg") throw NameNotFoundException(packageName)
        return PackageInfo()
    }

    fun getComponentEnabledSetting(componentName: android.content.ComponentName): Int =
        COMPONENT_ENABLED_STATE_ENABLED

    fun getLaunchIntentForPackage(packageName: String): android.content.Intent? = null

    companion object {
        const val COMPONENT_ENABLED_STATE_DEFAULT = 0
        const val COMPONENT_ENABLED_STATE_ENABLED = 1
        const val COMPONENT_ENABLED_STATE_DISABLED = 2
        const val COMPONENT_ENABLED_STATE_DISABLED_USER = 3
        const val COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED = 4
    }
}

class PackageInfo {
    var packageName: String? = "com.pinaidea.pinaguardian.child"
    var versionName: String? = "1.0"
}

class NameNotFoundException(msg: String?) : Exception(msg) {
    constructor() : this(null as String?)
}
