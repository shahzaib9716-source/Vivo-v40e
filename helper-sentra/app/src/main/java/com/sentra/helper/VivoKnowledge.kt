package com.sentra.helper

/**
 * Per-OEM / per-model knowledge map — the constant data file.
 *
 * Vivo (Funtouch/OriginOS) keeps Pinardin's accessibility service dead. Opening the *right*
 * OEM settings screen is the only userland fix left when we hold neither device-owner nor
 * WRITE_SECURE_SETTINGS, so the helper knows every screen it can deep-link into and remembers
 * which one actually resolved on THIS model (persisted in prefs under [KnowledgeMap.prefKey]).
 *
 * Provenance of the component names (all resolve-probed at runtime, unresolvable ones skipped):
 *  - OOONO-dk/android-autostarter (MIT) AutoStartPermissionHelper.kt — vivO trio + other OEMs
 *  - docs/PINARDIN_GRADE_PLAN.md §3 — vivo `com.vivo.permissionmanager/.activity.BgStartUpManagerAct`
 *  - dontkillmyapp.com/vivo + llcloud "Stop vivo Killing Apps" — which switch does what
 *  - community snippets: com.iqoo.secure/.ui.phoneperm.BgActivityManager (bg activity), .safeguard.PurviewTabActivity
 */
data class OemTarget(
    val id: String,
    val pkg: String,
    val cls: String
) {
    /** "pkg/cls" flat form, used for logging + resolution cache keys. */
    val flat: String get() = "$pkg/$cls"
}

data class OemScreen(
    val id: String,
    val title: String,
    val targets: List<OemTarget>
)

object OemScreens {

    /** Vivo / iQOO autostart ("自启动") — the switch that decides whether we may start at all. */
    val VIVO_AUTOSTART = OemScreen(
        id = "vivo_autostart",
        title = "Vivo · Autostart",
        targets = listOf(
            OemTarget("iqoo_whitelist", "com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            OemTarget("vivo_bgstart_activity", "com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            OemTarget("iqoo_bgstart", "com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
            OemTarget("vivo_bgstart_act", "com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerAct")
        )
    )

    /** Vivo background / "background hanging" management (Vivo pairs it with autostart). */
    val VIVO_BACKGROUND = OemScreen(
        id = "vivo_background",
        title = "Vivo · Background",
        targets = listOf(
            OemTarget("iqoo_bgactivity", "com.iqoo.secure", "com.iqoo.secure.ui.phoneperm.BgActivityManager"),
            OemTarget("iqoo_purview", "com.iqoo.secure", "com.iqoo.secure.safeguard.PurviewTabActivity"),
            OemTarget("vivo_bgstart_activity", "com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            OemTarget("iqoo_bgstart", "com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager")
        )
    )

    /** Vivo "Display over other apps" / float window (needed by the child's lock screen). */
    val VIVO_FLOAT = OemScreen(
        id = "vivo_float",
        title = "Vivo · Display over other apps",
        targets = listOf(
            OemTarget("vivo_float_settings", "com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.FloatWindowSettingsActivity"),
            OemTarget("vivo_float_settings_alt", "com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.FloatPermissionActivity"),
            OemTarget("iqoo_float_manager", "com.iqoo.secure", "com.iqoo.secure.ui.phoneperm.FloatWindowManager")
        )
    )

    /** Brand-filtered screen list. Unknown brand still returns the Vivo screens (probe no-ops). */
    fun forDevice(brand: String?, manufacturer: String?): List<OemScreen> {
        val b = brand.orEmpty().lowercase()
        val m = manufacturer.orEmpty().lowercase()
        val vivo = b == "vivo" || b == "iqoo" || m.contains("vivo") || m.contains("iqoo") || m.contains("bbk")
        return if (vivo) listOf(VIVO_AUTOSTART, VIVO_BACKGROUND, VIVO_FLOAT)
        else listOf(VIVO_AUTOSTART, VIVO_BACKGROUND, VIVO_FLOAT)
    }
}

/**
 * Pure ordering/persistence helpers for the knowledge map.
 * Kept Android-free so the "learn per model" behaviour is unit-testable.
 */
object KnowledgeMap {

    /** Stable identity of a handset: "vivo|v2423". */
    fun modelKey(manufacturer: String?, model: String?): String =
        "${manufacturer.orEmpty().trim().lowercase()}|${model.orEmpty().trim().lowercase()}"

    /** Prefs key that remembers which candidate resolved for a screen on this model. */
    fun prefKey(modelKey: String, screenId: String): String = "oem::$modelKey::$screenId"

    /**
     * Candidate order for [count] targets: start with the one that worked on this model before
     * ([remembered], may be out of range), then every other index in declaration order.
     */
    fun orderIndices(count: Int, remembered: Int?): List<Int> {
        if (count <= 0) return emptyList()
        val rest = (0 until count).toList()
        val rememberedValid = remembered?.takeIf { it in 0 until count } ?: return rest
        return listOf(rememberedValid) + rest.filter { it != rememberedValid }
    }

    /** Tolerant parse of the persisted index ("3", "3 ", "" , "x" → null). */
    fun parseRemembered(raw: String?, size: Int): Int? {
        if (raw.isNullOrBlank()) return null
        val n = raw.trim().toIntOrNull() ?: return null
        return if (n in 0 until size) n else null
    }
}