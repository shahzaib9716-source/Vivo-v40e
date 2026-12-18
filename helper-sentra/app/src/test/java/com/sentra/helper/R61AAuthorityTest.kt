package com.sentra.helper

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel

/**
 * r61-A (review 58 H1–H4): authority metadata + source fence, durable/staging isolation,
 * strict validated state construction and arithmetic, explicit ownership acquisition.
 * One invariant per test; production fault seams, whole-directory snapshots and cold restarts.
 */
class R61AAuthorityTest : R60AHarness() {

    private fun other(c: Context) = Context(c.prefs).apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun seedBlob(c: Context, vararg lines: String, shards: Map<Int, String> = emptyMap()) {
        JournalFiles.seedPredecessor(c, (listOf(PassJournal.MAGIC_V2) + lines).joinToString("\n"), shards)
        PassJournal.resetProcessForTests()
    }

    private fun baseBlobLines(): List<String> = listOf(
        "boot=1", "seq=0", "last=1000001", "schema=1", "legacy=", "legacyKnown=1",
        "count=", "countEver=0", "dedup=1", "fin=", "history=", "noted=0",
        "alertPosted=0", "delivery=0:NONE:0", "lastRunMs=0", "creditId=0", "logMono=0"
    )

    /* ================================================================== H1 */

    @Test
    fun `h1 - one-shot generation stat failure refuses instead of reissuing the live id`() {
        val c = ctx()
        val first = committed(c)                     // gen_1, completion #1000001
        assertEquals(1_000_001L, first)
        val second = PassJournal.nextId(c)           // gen_2, reservation #1000002
        assertEquals(1_000_002L, second)
        val before = JournalFiles.snapshot(c)

        FileJournal.faults.failGenerationStatOnce = true
        val result = PassJournal.finish(c, request(c, second, "r61a-stat"))
        FileJournal.faults.failGenerationStatOnce = false
        assertTrue("inaccessible generation metadata must not look like an empty store: $result",
            result is PassJournal.FinishResult.Indeterminate || result is PassJournal.FinishResult.Rejected)
        assertEquals("a refused metadata read wrote nothing", before, JournalFiles.snapshot(c))

        val ownerFinish = PassJournal.finish(c, request(c, second, "r61a-stat"))
        assertTrue("the original owner finishes once metadata is readable: $ownerFinish",
            ownerFinish is PassJournal.FinishResult.Saved)
        val cold = cold(c)
        assertEquals("two completions, never a reissued id", 2, PassJournal.state(cold).fixCount)
        assertTrue(PassJournal.finish(cold, request(cold, first, "seed")) is
            PassJournal.FinishResult.Duplicate)
    }

    @Test
    fun `h1 - commit source fence refuses when the newest generation changed`() {
        val c = ctx()
        committed(c)                                 // gen_1 START, gen_2 completion
        val id = PassJournal.nextId(c)               // gen_3 reservation
        var injected: File? = null
        FileJournal.faults.onStagingForTests = { staged ->
            val next = staged.name.removeSuffix(".staging")
            val fake = File(JournalFiles.dir(c), next)
            fake.mkdirs()
            File(fake, "decoy").writeText("newer generation appeared")
            injected = fake
        }
        val result = PassJournal.finish(c, request(c, id, "r61a-fence"))
        FileJournal.faults.onStagingForTests = null
        try {
            assertTrue("a newer generation before publication rejects the stale candidate: $result",
                result is PassJournal.FinishResult.Rejected)
            injected?.deleteRecursively()
            injected = null
            val cold = cold(c)
            assertEquals("the previous generation still loads", 1, PassJournal.state(cold).fixCount)
        } finally {
            injected?.deleteRecursively()
            File(JournalFiles.dir(c), "gen_4.staging").deleteRecursively()
        }
    }

    @Test
    fun `h1 - orphaned flat fin pages block migration and are preserved`() {
        val c = ctx()
        val dir = JournalFiles.dir(c)
        dir.mkdirs()
        val orphan = File(dir, "fin_0")
        orphan.writeText("1000001:v3:" + "a".repeat(64))
        val before = JournalFiles.snapshot(c)

        val started = PassJournal.startPass(c, 5_000L)
        assertTrue("an orphaned page is initialized damage, not a fresh install: $started",
            started is PassJournal.StartResult.Refused)
        assertEquals("orphan artifacts are left untouched", before, JournalFiles.snapshot(c))
        assertTrue("the orphan page still exists", orphan.exists())
    }

    @Test
    fun `h1 - non-canonical generation and page metadata are contradictions`() {
        val c = ctx()
        committed(c)
        val dir = JournalFiles.dir(c)
        val bogus = File(dir, "gen_01")
        bogus.mkdirs()
        val before = JournalFiles.snapshot(c)
        assertTrue("non-canonical generation names are not silently aliased",
            PassJournal.startPass(c, 5_000L) is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))
        bogus.deleteRecursively()

        val live = JournalFiles.generations(c).last()
        val decoy = File(live, "fin_07812")
        decoy.writeText("1000001:v3:" + "a".repeat(64))
        val beforePage = JournalFiles.snapshot(c)
        assertTrue("non-canonical page names are contradictions",
            PassJournal.startPass(c, 5_000L) is PassJournal.StartResult.Refused)
        assertEquals(beforePage, JournalFiles.snapshot(c))
    }

    /* ================================================================== H2 */

    @Test
    fun `h2 - the durability barrier cause survives finish and reconcile`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        FileJournal.faults.failParentDirFsyncOnce = true
        val result = PassJournal.finish(c, request(c, id, "r61a-typed-cause"))
        FileJournal.faults.failParentDirFsyncOnce = false
        assertTrue("the parent barrier fault is Indeterminate: $result",
            result is PassJournal.FinishResult.Indeterminate)
        result as PassJournal.FinishResult.Indeterminate
        assertEquals(PassJournal.IndeterminateCause.DURABILITY_BARRIER, result.cause)
        val rec = PassJournal.reconcileRecorded(c, id, request(c, id, "r61a-typed-cause").report, result.cause)
        assertTrue("reconcile preserves the unconfirmed durability cause: $rec",
            rec is PassJournal.StoredReconcile.Unconfirmed)
        assertEquals(PassJournal.IndeterminateCause.DURABILITY_BARRIER,
            (rec as PassJournal.StoredReconcile.Unconfirmed).cause)
    }

    @Test
    fun `h2 - production completion with a failed parent durability barrier is not saved`() {
        val c = ctx()
        FileJournal.faults.onStagingForTests = { staged ->
            val image = File(staged, FileJournal.IMAGE_NAME)
            if (image.isFile && image.readText().contains("\ndoneId=")) {
                FileJournal.faults.failParentDirFsyncOnce = true
            }
        }
        val result = Remediation.run(c, "r61a-barrier", force = true)
        FileJournal.faults.onStagingForTests = null
        FileJournal.faults.failParentDirFsyncOnce = false
        assertTrue("the completion path returns a result: $result", result is Remediation.PassResult.Completed)
        result as Remediation.PassResult.Completed
        assertFalse("a failed fsync barrier may not report saved", result.report.saved)
    }

    @Test
    fun `h2 - in-place corruption of a staged carried page leaves published evidence intact`() {
        val c = ctx()
        committed(c)                                 // page 7812 carries completion #1000001
        val far = 1_000_000_000L                    // different block page
        assertTrue(PassJournal.begin(c, far, 5_000L))
        val livePages = JournalFiles.pages(c)
        val before = JournalFiles.snapshot(c)
        FileJournal.faults.onStagingForTests = { staged ->
            staged.listFiles().orEmpty()
                .filter { it.name.startsWith("fin_") }
                .filter { f -> livePages.containsKey(f.name.removePrefix("fin_").toIntOrNull()) }
                .forEach { it.writeText("corrupted-in-place") }
        }
        val result = PassJournal.finish(c, request(c, far, "r61a-carry-corrupt"))
        FileJournal.faults.onStagingForTests = null
        assertTrue("the corrupted staged page refuses publication: $result",
            result is PassJournal.FinishResult.Rejected || result is PassJournal.FinishResult.Indeterminate)
        assertEquals("live evidence bytes are isolated from writable staging", before, JournalFiles.snapshot(c))
        val cold = cold(c)
        assertEquals("the published generation still decodes", 1, PassJournal.state(cold).fixCount)
        assertTrue("the carried page still satisfies its manifest",
            PassJournal.finish(cold, request(cold, far, "r61a-carry-corrupt")) is PassJournal.FinishResult.Saved)
    }

    @Test
    fun `h2 - unlinking a staged carried page also leaves published evidence intact`() {
        val c = ctx()
        committed(c)
        val far = 1_000_000_000L
        assertTrue(PassJournal.begin(c, far, 5_000L))
        val livePages = JournalFiles.pages(c)
        val before = JournalFiles.snapshot(c)
        FileJournal.faults.onStagingForTests = { staged ->
            staged.listFiles().orEmpty()
                .filter { it.name.startsWith("fin_") }
                .filter { f -> livePages.containsKey(f.name.removePrefix("fin_").toIntOrNull()) }
                .forEach { it.delete() }
        }
        val result = PassJournal.finish(c, request(c, far, "r61a-carry-unlink"))
        FileJournal.faults.onStagingForTests = null
        assertTrue("a missing staged carried page refuses publication: $result",
            result is PassJournal.FinishResult.Rejected || result is PassJournal.FinishResult.Indeterminate)
        assertEquals(before, JournalFiles.snapshot(c))
        val cold = cold(c)
        assertEquals(1, PassJournal.state(cold).fixCount)
        assertTrue(PassJournal.finish(cold, request(cold, far, "r61a-carry-unlink")) is
            PassJournal.FinishResult.Saved)
    }

    /* ================================================================== H3 */

    @Test
    fun `h3 - predecessor finalized id above the page range is refused before indexing`() {
        val c = ctx()
        seedBlob(c, *baseBlobLines().map {
            when {
                it.startsWith("last=") -> "last=1000000"
                it.startsWith("fin=") -> "fin=549755813889:0123456789abcdef"
                else -> it
            }
        }.toTypedArray())
        val before = JournalFiles.snapshot(c)
        val started = PassJournal.startPass(c, 5_000L)
        assertTrue("an unrepresentable predecessor id does not narrow into page 0: $started",
            started is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))
    }

    @Test
    fun `h3 - unsupported boot seed is refused instead of wrapping`() {
        val c = ctx()
        committed(c)
        edit(c, "boot", Long.MAX_VALUE.toString())
        val before = JournalFiles.snapshot(c)
        val started = PassJournal.startPass(c, 5_000L)
        assertTrue("boot=MAX is an ordering range fault, not a wrap: $started",
            started is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))
        assertTrue("the unmodified bytes still refuse a wrapped reservation",
            PassJournal.startPass(c, 6_000L) is PassJournal.StartResult.Refused)
    }

    @Test
    fun `h3 - flat boot 201 seq 1000000 keeps the boot ordering floor after normalization`() {
        val c = ctx()
        c.prefs.data[PassJournal.KEY_BOOT] = 201L
        c.prefs.data[PassJournal.KEY_SEQ] = 1_000_000L
        c.prefs.disk.putAll(c.prefs.data)
        PassJournal.resetProcessForTests()

        PassJournal.breakStableStreak(c)
        val cold = cold(c)
        val started = PassJournal.startPass(cold, 5_000L)
        assertTrue("normalized seed still loads: $started", started is PassJournal.StartResult.Started)
        val id = (started as PassJournal.StartResult.Started).id
        assertTrue("the readable boot still fences allocation above 201*BOOT_SPAN: $id", id > 201_000_000L)
    }

    @Test
    fun `h3 - predecessor ordering sequence is normalized before auxiliary commit and cold load`() {
        val c = ctx()
        seedBlob(c, *baseBlobLines().map {
            when {
                it.startsWith("seq=") -> "seq=1000000"
                it.startsWith("last=") -> "last=1000000"
                else -> it
            }
        }.toTypedArray())
        PassJournal.breakStableStreak(c)
        val cold = cold(c)
        val started = PassJournal.startPass(cold, 5_000L)
        assertTrue("the committed ordering seed is strict-decodable: $started",
            started is PassJournal.StartResult.Started)
        assertTrue("allocation stays above the predecessor ordering: ${(started as PassJournal.StartResult.Started).id}",
            started.id > 1_000_000L)
    }

    @Test
    fun `h3 - invalid predecessor schema timestamp counter and digest are not committed`() {
        val cases = listOf(
            "schema" to listOf("schema=0"),
            "logMono" to listOf("logMono=-1"),
            "creditId" to listOf("creditId=-10"),
            "digest" to listOf("fin=1000001:zzz")
        )
        for ((name, overrides) in cases) {
            val c = ctx()
            val lines = baseBlobLines().map { line ->
                val key = line.substringBefore('=')
                overrides.lastOrNull { it.startsWith("$key=") } ?: line
            }.toMutableList()
            if (name == "digest") {
                // Replace the fin line at its position; keep last=1000001.
                lines.clear(); lines.addAll(baseBlobLines().map { if (it.startsWith("fin=")) "fin=1000001:zzz" else it })
            }
            seedBlob(c, *lines.toTypedArray())
            val before = JournalFiles.snapshot(c)
            PassJournal.breakStableStreak(c)
            val cold = cold(c)
            if (name == "schema") {
                assertTrue("schema-invalid predecessor is not adopted", PassJournal.startPass(cold, 5_000L) is PassJournal.StartResult.Refused)
                assertEquals("$name: invalid predecessor bytes stay untouched", before, JournalFiles.snapshot(c))
                assertNull("$name: no notification completion is read from the invalid record",
                    PassJournal.pendingAlert(c))
            } else {
                assertTrue("$name: invalid predecessor is refused before any commit",
                    PassJournal.startPass(cold, 5_000L) is PassJournal.StartResult.Refused)
                assertEquals("$name: invalid predecessor bytes stay untouched", before, JournalFiles.snapshot(c))
            }
        }
    }

    @Test
    fun `h3 - invalid-schema predecessor with a completion does not authorize recovery publication`() {
        val c = ctx()
        val lines = baseBlobLines().map {
            when {
                it.startsWith("schema=") -> "schema=0"
                it.startsWith("last=") -> "last=4102"
                it.startsWith("alertPosted=") -> "alertPosted=4102"
                else -> it
            }
        } + listOf(
            "doneId=4102", "doneMs=1700000410200", "doneSource=legacy", "doneKind=FIXED_VERIFIED",
            "doneAction=BUMP_AND_ALERT", "doneTitle=Pinardin legacy", "doneBody=legacy body",
            "doneLine=00:00 · legacy", "doneClass=WARNING", "doneCredit=1", "alertState=4102",
            "delivery=4102:UNCONFIRMED:1"
        )
        seedBlob(c, *lines.toTypedArray())
        val before = JournalFiles.snapshot(c)
        assertNull("an invalid schema adoption authorizes no recovery notification",
            PassJournal.pendingAlert(c))
        PassJournal.breakStableStreak(c)
        assertEquals("nothing invalid was committed", before, JournalFiles.snapshot(c))
    }

    /* ================================================================== H4 */

    private fun isolatedReaderDashboard(c: Context): Boolean {
        val classes = listOf(
            PassJournal::class.java, Context::class.java,
            android.content.SharedPreferences::class.java,
            android.util.Log::class.java, android.os.Process::class.java,
            android.annotation.SuppressLint::class.java,
            android.app.admin.DevicePolicyManagerShadow::class.java,
            kotlin.Unit::class.java, R61AAuthorityTest::class.java
        )
        val urls = classes.mapNotNull { it.protectionDomain?.codeSource?.location }
            .distinct().toTypedArray()
        val loader = java.net.URLClassLoader(urls, null)
        val pjClass = loader.loadClass("com.sentra.helper.PassJournal")
        val pj = pjClass.getField("INSTANCE").get(null)
        val ctxClass = loader.loadClass("android.content.Context")
        val prefsClass = loader.loadClass("android.content.FakePrefs")
        val prefs = prefsClass.getDeclaredConstructor().newInstance()
        val ctor = ctxClass.constructors.first { it.parameterCount == 3 }
        val childCtx = try {
            ctor.newInstance(prefs, null, c.filesDir)
        } catch (e: java.lang.reflect.InvocationTargetException) {
            throw AssertionError("isolated context construction: ${e.targetException}", e.targetException)
        }
        val dash = pjClass.getMethod("dashboard", ctxClass).invoke(pj, childCtx)
        return dash.javaClass.getMethod("getInterrupted").invoke(dash) as Boolean
    }

    private fun probeOwnerLock(lockFile: File): String {
        val src = File(System.getProperty("java.io.tmpdir"), "r61a-lock-probe-${System.nanoTime()}.java")
        src.writeText(
            """
            import java.io.RandomAccessFile;
            public class OwnerLockProbe {
                public static void main(String[] a) throws Exception {
                    RandomAccessFile r = new RandomAccessFile(a[0], "rw");
                    try {
                        if (r.getChannel().tryLock() == null) System.out.println("LOCKED_BY_OTHER");
                        else System.out.println("FREE");
                    } catch (Throwable t) {
                        System.out.println("UNKNOWN:" + t.getClass().getSimpleName());
                    }
                    r.close();
                }
            }
            """.trimIndent()
        )
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val proc = ProcessBuilder(javaBin, src.absolutePath, lockFile.absolutePath)
            .redirectErrorStream(true).start()
        val line = proc.inputStream.bufferedReader().readLine()
        proc.waitFor()
        return line?.trim() ?: ""
    }

    @Test
    fun `h4 - three party topology keeps a live owner locked through an isolated reader`() {
        val owner = ctx()
        val observer = other(owner)
        val started = PassJournal.startPass(owner, 1_000L) as PassJournal.StartResult.Started
        val id = started.id
        val image = JournalFiles.image(owner)!!
        val token = Regex("(?m)^owners=$id:([^:]+):").find(image)!!.groupValues[1]
        val lockFile = File(File(JournalFiles.dir(owner), "owners"), token)
        assertTrue("precondition: the owner created its process-scoped lock", lockFile.isFile)

        // 1. Same-process isolated reader (fresh classloader/statics) observes the live owner.
        assertFalse("the isolated reader must not see an interruption",
            isolatedReaderDashboard(owner))
        // 2. A real foreign JVM still sees the OS lock held.
        assertEquals("the isolated reader must not release the owner's process lock",
            "LOCKED_BY_OTHER", probeOwnerLock(lockFile))
        // 3. The live owner finishes (Saved), and the other instance's replay is Duplicate,
        //    never a foreign Saved followed by a live-owner Conflict.
        val ownerResult = PassJournal.finish(owner, request(owner, id, "r61a-three-party"))
        assertTrue("the live owner finalizes its own pass: $ownerResult",
            ownerResult is PassJournal.FinishResult.Saved)
        val replay = PassJournal.finish(observer, request(observer, id, "r61a-three-party"))
        assertTrue("the foreign replay answers Duplicate, not Conflict/Saved: $replay",
            replay is PassJournal.FinishResult.Duplicate)
    }

    @Test
    fun `h4 - owners as a regular file refuses START and begin`() {
        val c = ctx()
        val dir = JournalFiles.dir(c)
        dir.mkdirs()
        val owners = File(dir, "owners")
        owners.writeText("not a directory")
        val before = JournalFiles.snapshot(c)

        val started = PassJournal.startPass(c, 5_000L)
        assertTrue("lock acquisition is a prerequisite of START: $started",
            started is PassJournal.StartResult.Refused)
        assertEquals("a refused lock acquisition writes no journal state", before, JournalFiles.snapshot(c))

        owners.delete()
        val id = PassJournal.nextId(c)
        assertTrue(id > 0L)
        // The owner directory now exists. Replace it with a regular file while the token lock
        // is removed from the filesystem, then an explicit begin must still refuse.
        File(dir, "owners").deleteRecursively()
        File(dir, "owners").writeText("blocked again")
        val beforeBegin = JournalFiles.snapshot(c)
        assertFalse("lock acquisition is a prerequisite of begin too",
            PassJournal.begin(c, id, 6_000L))
        assertEquals("a refused begin leaves journal bytes untouched",
            beforeBegin, JournalFiles.snapshot(c))
    }
}
