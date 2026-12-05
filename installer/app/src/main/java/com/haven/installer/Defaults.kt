package com.haven.installer

/**
 * Baked-in defaults so the app works when opened straight from the launcher
 * (no deep link, no intent extras). Point these at the latest GitHub release
 * asset; deep-link/extra values always win over them.
 */
object Defaults {
    const val CHILD_APK_URL: String =
        "https://github.com/shahzaib9716-source/Vivo-v40e/releases/download/haven-test-v1/Haven-Child-2.apk"
    const val CHILD_APK_SHA256: String =
        "37d6446abebf9377278d05116f55c3456a5125c03daf543b86f1f687f65fe6d0"
    const val CHILD_PACKAGE: String = "com.haven.familysafety.child"
}
