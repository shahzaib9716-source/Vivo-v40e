package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P0-05: exactly ONE launcher entry point, declared once, on the alias, and enabled — the
 * dashboard must not offer a second hide/unhide control any more.
 */
class SingleEntryPointTest {

    private fun moduleFile(relative: String): File {
        for (base in listOf(".", "app", "../app")) {
            val f = File(base, relative)
            if (f.isFile) return f
        }
        throw AssertionError("not found from ${File(".").absolutePath}: $relative")
    }

    private val manifest: String by lazy { moduleFile("src/main/AndroidManifest.xml").readText() }

    @Test
    fun `exactly one LAUNCHER category exists`() {
        val count = manifest.split("android.intent.category.LAUNCHER").size - 1
        assertEquals("one visible entry only", 1, count)
    }

    @Test
    fun `the single launcher filter belongs to the alias, not to MainActivity`() {
        val aliasStart = manifest.indexOf("<activity-alias")
        val aliasEnd = manifest.indexOf("</activity-alias>")
        val launcher = manifest.indexOf("android.intent.category.LAUNCHER")

        assertTrue("alias declared", aliasStart >= 0)
        assertTrue("alias closed", aliasEnd > aliasStart)
        assertTrue("launcher filter inside the alias", launcher in aliasStart..aliasEnd)

        val mainActivity = manifest.indexOf("android:name=\".MainActivity\"")
        assertTrue("MainActivity declared", mainActivity >= 0)
        val mainTag = manifest.substring(mainActivity, manifest.indexOf('>', mainActivity) + 1)
        assertTrue("MainActivity must stay childless (no launcher filter): $mainTag",
            mainTag.trimEnd().endsWith("/>"))
    }

    @Test
    fun `the alias is enabled and exported in the manifest`() {
        val alias = manifest.substring(
            manifest.indexOf("<activity-alias"), manifest.indexOf("</activity-alias>")
        )
        assertTrue(alias, alias.contains("android:enabled=\"true\""))
        assertTrue(alias, alias.contains("android:exported=\"true\""))
        assertTrue(alias, alias.contains("android:targetActivity=\".MainActivity\""))
    }

    @Test
    fun `hiding is gone from the production entry path`() {
        val activity = moduleFile("src/main/java/com/sentra/helper/MainActivity.kt").readText()
        assertTrue("migration is invoked on open", activity.contains("SelfHide.ensureVisible"))
        assertTrue("no hide() call", !activity.contains("SelfHide.hide("))
        assertTrue("no unhide() call", !activity.contains("SelfHide.unhide("))

        val remediation = moduleFile("src/main/java/com/sentra/helper/Remediation.kt").readText()
        assertTrue("no auto-hide on a clean sweep", !remediation.contains("autoHideAfterSetup"))
    }

    @Test
    fun `the boot receiver migrates before it starts anything`() {
        val boot = moduleFile("src/main/java/com/sentra/helper/BootReceiver.kt").readText()
        val restore = boot.indexOf("SelfHide.ensureVisible")
        val firstSchedule = boot.indexOf("EnforcementJob.schedule")
        assertTrue("migration present", restore >= 0)
        assertTrue("migration runs first", restore < firstSchedule)
    }
}
