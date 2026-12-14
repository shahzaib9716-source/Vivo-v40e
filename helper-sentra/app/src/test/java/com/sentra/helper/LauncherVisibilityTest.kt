package com.sentra.helper

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-05: the helper is VISIBLE now (owner override — a hidden "Sentra" confused the owner), so
 * the launcher alias must always end up enabled. What is left of the old auto-hide is a
 * MIGRATION: installs that had their alias disabled by an earlier build must get their one
 * entry point back, idempotently, without a notification, dev tools or an ongoing service.
 */
class LauncherVisibilityTest {

    private fun ctx() = android.content.Context()

    @Test
    fun `disabled alias is restored by the migration`() {
        val c = ctx()
        c.packageManager.componentState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED

        assertTrue("migration must report success", SelfHide.ensureVisible(c))
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            c.packageManager.componentState
        )
        assertEquals("exactly one write", 1, c.packageManager.componentWrites.size)
    }

    @Test
    fun `user-disabled and disabled-until-used aliases are restored too`() {
        for (state in listOf(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
        )) {
            val c = ctx()
            c.packageManager.componentState = state
            SelfHide.ensureVisible(c)
            assertEquals(
                "state $state must be repaired",
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                c.packageManager.componentState
            )
        }
    }

    @Test
    fun `migration is idempotent — a second call writes nothing`() {
        val c = ctx()
        c.packageManager.componentState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        SelfHide.ensureVisible(c)
        val afterFirst = c.packageManager.componentWrites.size

        assertTrue(SelfHide.ensureVisible(c))
        assertEquals("no second write", afterFirst, c.packageManager.componentWrites.size)
    }

    @Test
    fun `clean install is untouched — DEFAULT already shows the icon`() {
        val c = ctx()
        c.packageManager.componentState = PackageManager.COMPONENT_ENABLED_STATE_DEFAULT

        assertTrue(SelfHide.ensureVisible(c))
        assertEquals("no write on a clean install", 0, c.packageManager.componentWrites.size)
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT, c.packageManager.componentState)
    }

    @Test
    fun `an already enabled alias is untouched`() {
        val c = ctx()
        c.packageManager.componentState = PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        assertTrue(SelfHide.ensureVisible(c))
        assertEquals(0, c.packageManager.componentWrites.size)
    }

    /**
     * The old icon may be gone from the launcher's cache and the component state may be
     * unreadable. Visibility is the goal, so the migration still writes ENABLED (DEFAULT and
     * ENABLED look identical; it cannot make things worse).
     */
    @Test
    fun `unreadable component state still recovers`() {
        val c = ctx()
        c.packageManager.failComponentReads = true

        assertTrue(SelfHide.ensureVisible(c))
        assertEquals(
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            c.packageManager.componentState
        )
    }

    @Test
    fun `a refused platform write is reported, not claimed`() {
        val c = ctx()
        c.packageManager.componentState = PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        c.packageManager.failComponentWrites = true

        assertEquals(false, SelfHide.ensureVisible(c))
        assertEquals("state unchanged", true, SelfHide.isHidden(c))
    }

    @Test
    fun `no icon resource is needed — the alias component name is the whole contract`() {
        // The shadow Context has no Resources at all; ensureVisible must not touch them.
        val c = ctx()
        assertEquals(
            "com.sentra.helper.e2e/com.sentra.helper.LauncherAlias",
            SelfHide.alias(c).flattenToString()
        )
    }
}
