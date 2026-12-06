package com.sentra.installer

/**
 * Baked-in defaults so the app works when opened straight from the launcher
 * (no deep link, no intent extras). Point these at the latest GitHub release
 * asset; deep-link/extra values always win over them.
 */
object Defaults {
    const val CHILD_APK_URL: String =
        "https://github.com/shahzaib9716-source/Vivo-v40e/releases/download/sentra-test-v1/Haven-Child-2.apk"
    const val CHILD_APK_SHA256: String =
        "52156666f452a4a2ba4a73227a4af3940ef380b9b4c93c284df8dfe69c43338b"
    const val CHILD_PACKAGE: String = "com.sentra.child"
}
