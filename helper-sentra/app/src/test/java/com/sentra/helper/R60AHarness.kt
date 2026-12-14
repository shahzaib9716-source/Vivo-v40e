package com.sentra.helper

import android.provider.Settings
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream

/**
 * r60-A (review 57 G1–G7): shared fixtures. One-invariant-per-test, each fixture its own
 * Context/journal directory; the predecessor directories are the REAL bytes the pinned 414152b
 * implementation wrote (see `R60AFixtureGen` in the 414152b worktree), never hand-rebuilt text.
 */
abstract class R60AHarness {
    protected val mono = AtomicLong(1_000L)

    @Before
    fun r60SetUp() {
        Settings.Secure.reset()
        Settings.Secure.masterRow = 1
        PassFaults.failPoint = null
        Monotonic.source = { mono.get() }
        FileJournal.resetForTests()
        Notifier.resetPublicationForTests()
        Remediation.resetForTests()
        PassJournal.resetProcessForTests()
    }

    @After
    fun r60TearDown() {
        Monotonic.source = { 0L }
        PassFaults.failPoint = null
        Settings.Secure.reset()
        FileJournal.resetForTests()
        JournalFiles.allowCommits()
        PassJournal.resetProcessForTests()
    }

    protected fun ctx() = android.content.Context().apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    protected fun request(
        c: android.content.Context, id: Long, source: String = "r60a"
    ): PassJournal.Finish {
        val outcome = EnforceOutcome(
            tier = Enforcer.tier(c),
            changed = listOf("accessibility master ON"),
            blocked = emptyList(),
            healthyAtStart = false
        )
        val report = Reporter.freeze(outcome, null, id).copy(
            kind = Reporter.Kind.FIXED_VERIFIED, action = Reporter.Action.BUMP_AND_ALERT,
            title = "Pinardin r60a", body = "$source body"
        )
        return PassJournal.Finish(
            id = id,
            completedMs = 1_700_000_000_000L + id,
            source = source,
            report = report,
            line = RingLog.line(mono.get(), source, "FIXED_VERIFIED", null, id),
            healthClass = PassJournal.HealthClass.WARNING,
            creditEligible = true,
            log = true
        )
    }

    protected fun cold(c: android.content.Context): android.content.Context {
        PassJournal.resetProcessForTests()
        return c.coldRestart()
    }

    protected fun committed(c: android.content.Context, source: String = "seed"): Long {
        val id = PassJournal.nextId(c)
        assertTrue("seed pass saved", PassJournal.finish(c, request(c, id, source)) is PassJournal.FinishResult.Saved)
        return id
    }

    /** Rewrite one `key=...` line of the authoritative image, then re-vouch the generation. */
    protected fun edit(c: android.content.Context, key: String, value: String) {
        val image = JournalFiles.image(c) ?: error("no image to edit")
        val edited = if (Regex("(?m)^$key=").containsMatchIn(image)) {
            Regex("(?m)^$key=.*$").replace(image, "$key=$value")
        } else {
            // An OPTIONAL key that a healthy image omits (e.g. historyKnown=0) is added, so the
            // fixture edits exactly one fact instead of silently doing nothing.
            "$image\n$key=$value"
        }
        JournalFiles.write(c, edited)
    }

    protected fun refusedCold(c: android.content.Context): Boolean {
        val cold = cold(c)
        return PassJournal.startPass(cold, 9_000L) is PassJournal.StartResult.Refused
    }

    /** Copy a recorded 414152b journal directory into this context's journal location. */
    protected fun installPredecessor(c: android.content.Context, variant: String) {
        val target = JournalFiles.dir(c)
        target.mkdirs()
        val stream = javaClass.getResourceAsStream("/r60a-predecessor.zip")
            ?: error("predecessor fixture archive missing")
        ZipInputStream(stream).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val prefix = "$variant/${FileJournal.DIR_NAME}/"
                if (!entry.isDirectory && entry.name.startsWith(prefix)) {
                    val out = File(target, entry.name.removePrefix(prefix))
                    out.parentFile?.mkdirs()
                    out.writeBytes(zip.readBytes())
                }
                entry = zip.nextEntry
            }
        }
    }
}
