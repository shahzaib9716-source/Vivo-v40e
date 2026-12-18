package com.sentra.helper

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.FileTime

/**
 * r62-B (Astra blockers): authenticated page-content trust (no stat proof), duplicate-ID pages,
 * corrupt sidecars, packed finmeta preservation across every transaction, authenticated lookup
 * proofs (hits/misses/pivots/neighbours), canonical markers, production promotion/scale and
 * copy-on-write packed mutations with honest Work instrumentation.
 */
class R62BFinTreeAstraTest : R60AHarness() {

    private fun digest(id: Long): String = "v3:" + String.format("%064x", id)

    private fun fixtureImage(
        template: String,
        lastId: Long,
        count: Int,
        manifest: String
    ): String {
        val map = LinkedHashMap<String, String>()
        for (line in template.lines().drop(1)) {
            if (line.isEmpty()) continue
            val i = line.indexOf('=')
            if (i > 0) map[line.substring(0, i)] = line.substring(i + 1)
        }
        map["boot"] = "1"
        map["seq"] = lastId.toString()
        map["last"] = lastId.toString()
        map["schema"] = "1"
        map["legacy"] = "0"
        map["legacyKnown"] = "1"
        map["count"] = count.toString()
        map["countEver"] = "1"
        map["dedup"] = "1"
        map["finPages"] = manifest
        map.remove("finL")
        map["res"] = ""
        map["retired"] = ""
        map["pending"] = ""
        map.remove("owners")
        map["doneId"] = lastId.toString()
        map["doneMs"] = "1700000000000"
        map["doneSource"] = "fixture"
        map["doneKind"] = "FIXED_VERIFIED"
        map["doneAction"] = "BUMP_AND_ALERT"
        map["doneTitle"] = "Pinardin fixture"
        map["doneBody"] = "fixture body"
        map["doneLine"] = "01-01 00:00:01 · fixture · #$lastId · FIXED_VERIFIED"
        map["doneClass"] = "WARNING"
        map["doneCredit"] = "1"
        map["history"] = "01-01 00:00:01 · fixture · #$lastId · FIXED_VERIFIED"
        map["noted"] = "0"
        map["alertState"] = lastId.toString()
        map["alertPosted"] = "0"
        map["delivery"] = "0:NONE:0"
        map["health"] = "WARNING"
        map["lastRunMs"] = "1700000000000"
        map["creditId"] = lastId.toString()
        map["logMono"] = "1000"
        map.remove("streakBreak")
        return PassJournal.MAGIC_V3 + "\n" + map.entries.joinToString("\n") { "${it.key}=${it.value}" }
    }

    private fun packedFixture(pagesCount: Int = 129, extraFirst: String? = null): Context {
        val templateCtx = ctx()
        committed(templateCtx, "template")
        val template = JournalFiles.image(templateCtx)!!
        val pages = LinkedHashMap<Int, String>()
        var last = 0L
        for (k in 0 until pagesCount) {
            val id = 1L + PassJournal.FIN_PAGE_MAX.toLong() * k
            val line = "$id:${digest(id)}"
            pages[k] = if (k == 0 && extraFirst != null) "$line\n$extraFirst" else line
            last = id
        }
        val c = ctx()
        JournalFiles.writeGeneration(c, 1, fixtureImage(template, last, pagesCount, "0:1:${"0".repeat(64)}"), pages)
        PassJournal.resetProcessForTests()
        return c
    }

    private fun writeInlineGeneration(
        c: Context,
        generation: Long,
        image: String,
        pages: Map<Int, String>
    ) {
        val g = File(JournalFiles.dir(c), "gen_$generation")
        g.mkdirs()
        for ((page, payload) in pages) File(g, "fin_$page").writeText(payload)
        File(g, FileJournal.IMAGE_NAME).writeText(image)
        File(g, FileJournal.WITNESS_NAME).writeText(JournalFiles.witnessFor(generation, image, pages))
        val stat = buildString {
            for ((page, payload) in pages.toSortedMap()) {
                val f = File(g, "fin_$page")
                val attrs = Files.readAttributes(
                    f.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java
                )
                append(page).append(':').append(payload.lines().count { it.isNotEmpty() })
                    .append(':').append(attrs.size()).append(':')
                    .append(attrs.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS))
                    .append(':').append(FileJournal.sha256Hex(payload)).append('\n')
            }
        }
        File(g, PageTrust.STAT_NAME).writeText(stat)
    }

    private fun sameLengthDamage(file: File, keepTime: Boolean) {
        val original = Files.readAttributes(
            file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java
        ).lastModifiedTime()
        val bytes = file.readBytes()
        var at = -1
        for (i in bytes.indices.reversed()) {
            val ch = bytes[i].toInt().toChar()
            if (ch == '\n' || ch == '\r') continue
            at = i
            break
        }
        assertTrue("fixture page is non-empty", at >= 0)
        bytes[at] = when (bytes[at].toInt().toChar()) {
            '0' -> '1'.code.toByte()
            '1' -> '0'.code.toByte()
            'a' -> 'b'.code.toByte()
            else -> 'a'.code.toByte()
        }
        file.writeBytes(bytes)
        if (keepTime) Files.setLastModifiedTime(file.toPath(), original)
    }

    /* ================================================================== integrity */

    @Test
    fun `r62b - same-size restored-mtime old page corruption blocks verify start finish and reconcile`() {
        val c = ctx()
        val first = committed(c, "seed")
        val reserved = first + PassJournal.FIN_PAGE_MAX
        assertTrue(PassJournal.begin(c, reserved, 5_000L))
        val oldPage = File(JournalFiles.live(c), PassJournal.finPageName(PassJournal.finShardOf(first)))
        val originalTime = Files.readAttributes(
            oldPage.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java
        ).lastModifiedTime()
        sameLengthDamage(oldPage, keepTime = true)
        Files.setLastModifiedTime(oldPage.toPath(), originalTime)

        assertFalse("full verify authenticates bytes under restored mtime", PassJournal.verifyAllPages(c))
        assertTrue("START refuses the corrupt old page",
            PassJournal.startPass(c, 9_000L) is PassJournal.StartResult.Refused)
        val before = JournalFiles.snapshot(c)
        val finished = PassJournal.finish(c, request(c, reserved, "corrupt-old"))
        assertTrue("finish refuses the corrupt evidence: $finished",
            finished is PassJournal.FinishResult.Rejected || finished is PassJournal.FinishResult.Indeterminate)
        assertEquals("the refused commit writes nothing", before, JournalFiles.snapshot(c))
        assertEquals(PassJournal.StoredReconcile.Unavailable,
            PassJournal.reconcileRecorded(c, first, request(c, first, "old").report))
    }

    @Test
    fun `r62b - same-size restored-mtime staged carried page corruption is rejected and restored`() {
        val c = ctx()
        committed(c, "seed")
        val far = 1_000_000_000L
        assertTrue(PassJournal.begin(c, far, 5_000L))
        val before = JournalFiles.snapshot(c)
        val livePages = JournalFiles.pages(c)
        FileJournal.faults.onStagingForTests = { staged ->
            val carried = staged.listFiles().orEmpty()
                .filter { it.name.startsWith("fin_") }
                .filter { f -> livePages.containsKey(f.name.removePrefix("fin_").toIntOrNull()) }
            assertTrue(carried.isNotEmpty())
            carried.first().let { sameLengthDamage(it, keepTime = true) }
        }
        val result = PassJournal.finish(c, request(c, far, "staged-corrupt"))
        FileJournal.faults.onStagingForTests = null
        assertTrue("staged corruption refuses publication: $result",
            result is PassJournal.FinishResult.Rejected || result is PassJournal.FinishResult.Indeterminate)
        assertEquals("published evidence bytes are unchanged", before, JournalFiles.snapshot(c))
        val cold = cold(c)
        assertTrue(PassJournal.verifyAllPages(cold))
    }

    @Test
    fun `r62b - duplicate-ID packed page and corrupt sidecar fail closed`() {
        val c = packedFixture(129, extraFirst = "1:${digest(1L)}")
        assertFalse("duplicate entry in a packed page fails full scan", PassJournal.verifyAllPages(c))
        assertTrue("START refuses duplicate-ID packed page",
            PassJournal.startPass(c, 9_000L) is PassJournal.StartResult.Refused)

        val ok = packedFixture(129)
        assertTrue(PassJournal.verifyAllPages(ok))
        val stat = File(JournalFiles.live(ok), PageTrust.STAT_NAME)
        val lines = stat.readText().trimEnd('\n').lines()
        stat.writeText(lines.first() + "\n" + lines.joinToString("\n") + "\n")
        assertFalse("duplicate sidecar line is corrupt", PassJournal.verifyAllPages(ok))
        assertTrue("START refuses corrupt sidecar",
            PassJournal.startPass(ok, 9_000L) is PassJournal.StartResult.Refused)
    }

    /* ================================================================== packed metadata */

    @Test
    fun `r62b - packed finmeta survives start finish history claim ack and cold reload`() {
        var c = packedFixture(129)
        fun assertPacked() {
            val live = JournalFiles.live(c)
            assertTrue("packed generation carries finmeta", File(live, PassJournal.FIN_TREE_FILE).isFile)
            assertTrue("image carries packed marker", JournalFiles.image(c)!!.contains("finPages=@"))
            assertTrue("witness carries packed index", JournalFiles.witness(c)!!.contains("\nindex="))
            assertTrue("published generation verifies", PassJournal.verifyAllPages(c))
        }
        assertPacked()
        val started = PassJournal.startPass(c, 5_000L)
        assertTrue("packed START saves: $started", started is PassJournal.StartResult.Started)
        val id = (started as PassJournal.StartResult.Started).id
        assertPacked()
        c = cold(c)
        assertEquals(id, PassJournal.dashboard(c).start?.id)
        assertTrue(PassJournal.finish(c, request(c, id, "packed")) is PassJournal.FinishResult.Saved)
        assertPacked()
        assertTrue(PassJournal.beginDelivery(c, id) is PassJournal.DeliveryClaim.Publish)
        assertPacked()
        PassJournal.completeDelivery(c, id, PassJournal.DeliveryState.FAILED)
        assertPacked()
        PassJournal.appendHistory(c, "r62b packed history")
        assertPacked()
        c = cold(c)
        assertTrue(PassJournal.dashboard(c).history.any { it.contains("r62b packed history") })
        assertEquals(id, PassJournal.state(c).completed?.id)
    }

    @Test
    fun `r62b - missing or mismatched staged finmeta refuses publication`() {
        for (damage in listOf("missing", "mismatch")) {
            val c = packedFixture(129)
            val id = PassJournal.nextId(c)
            val before = JournalFiles.snapshot(c)
            FileJournal.faults.onStagingForTests = { staged ->
                val f = File(staged, PassJournal.FIN_TREE_FILE)
                if (damage == "missing") {
                    f.delete()
                } else {
                    val bytes = f.readBytes()
                    bytes[bytes.size - 1] = if (bytes.last() == '0'.code.toByte()) '1'.code.toByte() else '0'.code.toByte()
                    f.writeBytes(bytes)
                }
            }
            val result = PassJournal.finish(c, request(c, id, "damaged-meta"))
            FileJournal.faults.onStagingForTests = null
            assertTrue("$damage finmeta refuses publication: $result",
                result is PassJournal.FinishResult.Rejected || result is PassJournal.FinishResult.Indeterminate)
            assertEquals("published bytes unchanged after $damage", before, JournalFiles.snapshot(c))
            assertTrue(PassJournal.verifyAllPages(cold(c)))
        }
    }

    @Test
    fun `r62b - damaged published finmeta fails closed after switch`() {
        val c = packedFixture(129)
        val id = PassJournal.nextId(c)
        FileJournal.faults.onPublishedForTests = { published ->
            val f = File(published, PassJournal.FIN_TREE_FILE)
            val bytes = f.readBytes()
            bytes[bytes.size - 1] = if (bytes.last() == '0'.code.toByte()) '1'.code.toByte() else '0'.code.toByte()
            f.writeBytes(bytes)
        }
        val result = PassJournal.finish(c, request(c, id, "published-damage"))
        FileJournal.faults.onPublishedForTests = null
        assertTrue("published finmeta damage is indeterminate: $result",
            result is PassJournal.FinishResult.Indeterminate)
        val cold = cold(c)
        assertTrue("cold reload refuses the damaged published metadata",
            PassJournal.startPass(cold, 9_000L) is PassJournal.StartResult.Refused)
    }

    /* ================================================================== lookup proof */

    @Test
    fun `r62b - authenticated hits misses neighbours pivots and last descriptor`() {
        val pages = listOf(0, 10, 20, 30, 40, 50, 60, 70)
        val descs = pages.map { p -> Triple(p, 1, FileJournal.sha256Hex("page$p")) }
        val tree = FinTree.fromDescriptors(descs)
        val marker = FinTree.marker(tree.root, tree.count)
        assertEquals(tree.root to tree.count, FinTree.parseMarker(marker))
        assertEquals(1 to FileJournal.sha256Hex("page20"), tree.descriptor(20))
        assertNull(tree.descriptor(25))
        assertNull(tree.descriptor(-1))
        assertNull(tree.descriptor(1000))
        assertEquals(Triple(70, 1, FileJournal.sha256Hex("page70")), tree.lastDescriptor())
        assertEquals(8, tree.allDescriptors().size)

        for (bad in listOf("+129", "0129", "0", "129 ", "-1", "999999999999999999999",
            "2147483647")
        ) {
            assertNull("marker count '$bad' is rejected",
                FinTree.parseMarker("@${tree.root}:$bad"))
        }
        assertNull(FinTree.parseMarker("@${tree.root}:129:1"))
        assertNull(FinTree.parseMarker("@${"A".repeat(64)}:129"))
        assertNotNull(FinTree.parseMarker("@${tree.root}:129"))

        val dir = File(ctx().filesDir, "tree-fixture").apply { mkdirs() }
        val file = File(dir, "finmeta")
        file.writeBytes(tree.pendingBytes!!)

        fun corrupt(leafIndex: Int, fileFor: File) {
            val b = fileFor.readBytes()
            val at = leafIndex * FinTree.LEAF + 16
            b[at] = if (b[at] == 'a'.code.toByte()) 'b'.code.toByte() else 'a'.code.toByte()
            fileFor.writeBytes(b)
        }

        // Corrupt hit neighbour.
        val hitNeighbour = File(dir, "hit-neighbour").also { it.writeBytes(tree.pendingBytes!!) }
        corrupt(5, hitNeighbour)
        try {
            FinTree.load(hitNeighbour, tree.root, tree.count).descriptor(40)
            fail("corrupt hit neighbour must be FinPageCorrupt")
        } catch (_: FinPageCorrupt) {}
        // Corrupt miss boundary.
        val missBoundary = File(dir, "miss-boundary").also { it.writeBytes(tree.pendingBytes!!) }
        corrupt(3, missBoundary)
        try {
            FinTree.load(missBoundary, tree.root, tree.count).descriptor(25)
            fail("corrupt miss boundary must be FinPageCorrupt")
        } catch (_: FinPageCorrupt) {}
        // Corrupt a pivot that would otherwise hide a finalized page.
        val pivot = File(dir, "pivot").also { it.writeBytes(tree.pendingBytes!!) }
        corrupt(5, pivot)
        try {
            FinTree.load(pivot, tree.root, tree.count).descriptor(50)
            fail("corrupt pivot must be FinPageCorrupt")
        } catch (_: FinPageCorrupt) {}
        // Corrupt last leaf.
        val last = File(dir, "last").also { it.writeBytes(tree.pendingBytes!!) }
        corrupt(7, last)
        try {
            FinTree.load(last, tree.root, tree.count).lastDescriptor()
            fail("corrupt last leaf must be FinPageCorrupt")
        } catch (_: FinPageCorrupt) {}
    }

    /* ================================================================== promotion / scale */

    private fun pagesIndex(pageKeys: List<Int>): FinIndex {
        val entries = pageKeys.map { p ->
            val id = p.toLong() * PassJournal.FIN_PAGE_MAX + 1L
            id to digest(id)
        }
        return FinIndex.of(entries)
    }

    @Test
    fun `r62b - production representation promotes on page count and byte budget`() {
        assertFalse("64 pages stay inline", pagesIndex((0 until 64).toList()).isTree)
        assertFalse("127 pages stay inline", pagesIndex((0 until 127).toList()).isTree)
        assertFalse("128 pages stay inline", pagesIndex((0 until 128).toList()).isTree)
        assertTrue("129 pages promote in production", pagesIndex((0 until 129).toList()).isTree)
        val high = (2_000_000_000 until 2_000_000_128).toList()
        assertTrue("128 high-digit pages exceed the inline byte budget",
            pagesIndex(high).isTree)

        var idx = pagesIndex((0 until 64).toList())
        assertFalse(idx.isTree)
        for (p in 64 until 130) {
            val id = p.toLong() * PassJournal.FIN_PAGE_MAX + 1L
            idx = idx.with(id, digest(id))
        }
        assertTrue("real with-growth promotes", idx.isTree)
        assertEquals(130, idx.size)
        val descs = idx.let { FinTree.parseMarker(it.manifest()) }
        assertNotNull(descs)
        assertTrue(PassJournal.Work.digests.get() > 0L)
    }

    @Test
    fun `r62b - oversized inline legacy generation stays readable and migrates on next commit`() {
        val templateCtx = ctx()
        committed(templateCtx, "template")
        val template = JournalFiles.image(templateCtx)!!
        val pages = LinkedHashMap<Int, String>()
        var last = 0L
        for (k in 0 until 129) {
            val id = 1L + PassJournal.FIN_PAGE_MAX.toLong() * k
            pages[k] = "$id:${digest(id)}"
            last = id
        }
        val manifest = pages.toSortedMap().entries.joinToString(";") {
            "${it.key}:1:${FileJournal.sha256Hex(it.value)}"
        }
        val c = ctx()
        writeInlineGeneration(c, 1, fixtureImage(template, last, 129, manifest), pages)
        PassJournal.resetProcessForTests()
        assertTrue("oversized inline still loads", PassJournal.dashboard(c).completed != null)
        assertTrue(PassJournal.verifyAllPages(c))
        PassJournal.appendHistory(c, "migrated away from inline")
        val image = JournalFiles.image(c)!!
        assertTrue("next commit publishes the packed marker", image.contains("finPages=@"))
        assertTrue("next commit publishes finmeta", File(JournalFiles.live(c), PassJournal.FIN_TREE_FILE).isFile)
        assertTrue("next commit publishes the packed witness",
            JournalFiles.witness(c)!!.contains("\nindex="))
        assertTrue(PassJournal.verifyAllPages(c))
        val cold = cold(c)
        assertEquals(last, PassJournal.dashboard(cold).completed?.id)
        val duplicate = PassJournal.finish(cold, request(cold, last, "duplicate"))
        assertTrue("duplicate recognition after migration: $duplicate",
            duplicate is PassJournal.FinishResult.Duplicate ||
                duplicate is PassJournal.FinishResult.Conflict)
    }

    @Test
    fun `r62b - sparse out-of-order replacement and insertion preserve canonical tree`() {
        val basePage = 10_000_000
        val entries = (0 until 256 step 2).map { p ->
            val id = (basePage + p).toLong() * PassJournal.FIN_PAGE_MAX + 1L
            id to digest(id)
        }
        var idx = FinIndex.of(entries)
        assertTrue(idx.isTree)
        assertTrue("original verified", idx.verifyAll(full = true))
        val existingPage = basePage + 100
        val newId = existingPage.toLong() * PassJournal.FIN_PAGE_MAX + 2L
        idx = idx.with(newId, digest(newId))
        assertEquals(digest(newId), idx.get(newId))
        assertTrue("replacement verified", idx.verifyAll(full = true))
        val missingPage = basePage + 101
        val insertId = missingPage.toLong() * PassJournal.FIN_PAGE_MAX + 1L
        idx = idx.with(insertId, digest(insertId))
        assertEquals(digest(insertId), idx.get(insertId))
        assertTrue("middle insertion verified", idx.verifyAll(full = true))
        val treeBytes = idx.pendingTreeBytes
        assertNotNull(treeBytes)
        val tree = FinTree.fromDescriptors(idx.allDescriptorsForTests())
        assertEquals(129, tree.count)
        val all = tree.allDescriptors()
        assertEquals(129, all.size)
        assertEquals(all.sortedBy { it.first }, all)
        val f0 = FinIndex.of(entries)
        val f1 = f0.with(newId, digest(newId))
        val f2 = f1.with(insertId, digest(insertId))
        val okFresh = f2.verifyAll(full = true)
        assertTrue("fresh chain verifies once: f2=${f2.lastVerifyFailure} " +
            "f1=${f1.lastVerifyFailure} f0=${f0.lastVerifyFailure}", okFresh)
    }

    private fun FinIndex.allDescriptorsForTests(): List<Triple<Int, Int, String>> {
        val snapshot = entries().toList()
        val byPage = HashMap<Int, MutableList<Pair<Long, String>>>()
        for ((id, digest) in snapshot) {
            byPage.getOrPut(PassJournal.finShardOf(id)) { mutableListOf() }.add(id to digest)
        }
        return byPage.keys.sorted().map { page ->
            Triple(page, byPage.getValue(page).size, pageSha(page)!!)
        }
    }

    @Test
    fun `r62b - packed mutation is copy-on-write and sidecar and carry bytes are charged`() {
        val c = packedFixture(256)
        PassJournal.Work.resetForTests()
        PassJournal.appendHistory(c, "packed mutation")
        assertTrue("finmeta survives unchanged-index commit",
            File(JournalFiles.live(c), PassJournal.FIN_TREE_FILE).isFile)
        assertTrue("carry bytes are charged", PassJournal.Work.bytesRead.get() > 0L)
        assertTrue("every digest is charged", PassJournal.Work.digests.get() > 0L)
        assertTrue("sidecar writes are timed",
            (PassJournal.Work.calls["stage-finstat"]?.get() ?: 0L) > 0L)
        assertTrue("packed metadata staging is timed",
            (PassJournal.Work.calls["stage-extra"]?.get() ?: 0L) > 0L)
        assertEquals("no byte-copy fallback on a link-capable platform",
            0L, PassJournal.Work.copies.get())

        val descs = (0 until 256).map { p -> Triple(p, 1, FileJournal.sha256Hex("p$p")) }
        var tree = FinTree.fromDescriptors(descs)
        PassJournal.Work.resetForTests()
        val updated = tree.withDescriptor(100, 2, FileJournal.sha256Hex("p100b"))
        assertTrue("COW replace hashes only its path: ${PassJournal.Work.digests.get()}",
            PassJournal.Work.digests.get() <= 64L)
        PassJournal.Work.resetForTests()
        val appended = updated.withDescriptor(300, 1, FileJournal.sha256Hex("p300"))
        assertTrue("COW append hashes only its path: ${PassJournal.Work.digests.get()}",
            PassJournal.Work.digests.get() <= 64L)
        assertEquals(257, appended.count)
        assertNotNull(appended.allDescriptors().firstOrNull { it.first == 300 })
        assertEquals(2, appended.allDescriptors().first { it.first == 100 }.second)
        assertEquals(256, tree.count)
    }
}
