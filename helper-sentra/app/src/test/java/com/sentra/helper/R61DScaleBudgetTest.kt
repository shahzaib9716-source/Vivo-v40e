package com.sentra.helper

import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * r61-D (review 58 H13): bounded, authenticated immutable pages; dense and sparse scale
 * budgets; full-operation/copy instrumentation; retained corruption detection.
 */
class R61DScaleBudgetTest : R60AHarness() {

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
        map["finL"] = null.let { map.remove("finL")?.let { _ -> "" } ?: "" }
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

    private fun digest(id: Long): String = "v3:" + String.format("%064x", id)

    private fun denseFixture(entries: Int = 8_128): Pair<Context, Map<Int, String>> {
        val templateCtx = ctx()
        committed(templateCtx, "template")
        val template = JournalFiles.image(templateCtx)!!
        val pages = LinkedHashMap<Int, String>()
        for (id in 1L..entries.toLong()) {
            val page = PassJournal.finShardOf(id)
            val line = "$id:${digest(id)}"
            pages[page] = pages[page]?.let { "$it\n$line" } ?: line
        }
        val manifest = pages.toSortedMap().entries.joinToString(";") {
            "${it.key}:${it.value.lines().count { l -> l.isNotEmpty() }}:${FileJournal.sha256Hex(it.value)}"
        }
        val c = ctx()
        JournalFiles.writeGeneration(c, 1, fixtureImage(template, entries.toLong(), entries, manifest), pages)
        PassJournal.resetProcessForTests()
        return c to pages
    }

    private fun sparseFixture(pagesCount: Int = 2_048): Context {
        val templateCtx = ctx()
        committed(templateCtx, "template")
        val template = JournalFiles.image(templateCtx)!!
        val pages = LinkedHashMap<Int, String>()
        var last = 0L
        for (k in 0 until pagesCount) {
            val id = 1L + PassJournal.FIN_PAGE_MAX.toLong() * k
            pages[k] = "$id:${digest(id)}"
            last = id
        }
        val c = ctx()
        // The placeholder is replaced with the packed tree marker by writeGeneration (>128).
        JournalFiles.writeGeneration(c, 1, fixtureImage(template, last, pagesCount, "0:1:${"0".repeat(64)}"), pages)
        PassJournal.resetProcessForTests()
        return c
    }

    /* ================================================================== dense budgets */

    @Test
    fun `h13 - dense hot paths stay bounded instead of reading and copying history`() {
        val (c, _) = denseFixture()
        val pages = JournalFiles.pages(c).size
        assertEquals(64, pages)

        PassJournal.Work.resetForTests()
        val next = PassJournal.nextId(c)
        assertTrue("START allocates above 8,128: $next", next > 8_128L)
        assertTrue("START authenticates its whole evidence scan: ${PassJournal.Work.bytesRead.get()}",
            PassJournal.Work.bytesRead.get() <= 4_000_000L)
        assertTrue("START digests bounded: ${PassJournal.Work.digests.get()}",
            PassJournal.Work.digests.get() <= 400L)
        assertTrue("START links carried pages: ${PassJournal.Work.links.get()}",
            PassJournal.Work.links.get() >= 64L)
        assertEquals("START does not byte-copy history", 0L, PassJournal.Work.copies.get())
        assertTrue("START loads only bounded pages", PassJournal.Work.pagesLoaded.get() <= 80L)

        PassJournal.Work.resetForTests()
        val saved = PassJournal.finish(c, request(c, next, "dense-finish"))
        assertTrue("dense finish saves: $saved", saved is PassJournal.FinishResult.Saved)
        assertTrue("finish authenticates its whole evidence scan: ${PassJournal.Work.bytesRead.get()}",
            PassJournal.Work.bytesRead.get() <= 4_000_000L)
        assertTrue("finish digests bounded: ${PassJournal.Work.digests.get()}",
            PassJournal.Work.digests.get() <= 400L)
        assertTrue("finish links carried pages", PassJournal.Work.links.get() >= 63L)
        assertEquals("finish does not byte-copy history", 0L, PassJournal.Work.copies.get())
        assertTrue("finish loads only bounded pages", PassJournal.Work.pagesLoaded.get() <= 80L)

        PassJournal.Work.resetForTests()
        PassJournal.beginDelivery(c, next)
        assertTrue("claim authenticates bounded evidence: ${PassJournal.Work.bytesRead.get()}",
            PassJournal.Work.bytesRead.get() <= 4_000_000L)
        assertEquals("claim links, never copies", 0L, PassJournal.Work.copies.get())
        assertTrue("claim links carried pages", PassJournal.Work.links.get() >= 64L)

        PassJournal.Work.resetForTests()
        PassJournal.completeDelivery(c, next, PassJournal.DeliveryState.FAILED)
        assertTrue("ack authenticates bounded evidence: ${PassJournal.Work.bytesRead.get()}",
            PassJournal.Work.bytesRead.get() <= 4_000_000L)
        assertEquals("ack never byte-copies history", 0L, PassJournal.Work.copies.get())

        PassJournal.Work.resetForTests()
        PassJournal.appendHistory(c, "r61d history line")
        assertTrue("history authenticates bounded evidence: ${PassJournal.Work.bytesRead.get()}",
            PassJournal.Work.bytesRead.get() <= 4_000_000L)
        assertEquals("history never byte-copies history", 0L, PassJournal.Work.copies.get())
        assertTrue("history links carried pages", PassJournal.Work.links.get() >= 64L)
    }

    /* ================================================================== sparse budgets */

    @Test
    fun `h13 - sparse 2048-page dashboard reads bounded authenticated metadata`() {
        val c = sparseFixture()
        val pages = JournalFiles.pages(c).size
        assertEquals(2048, pages)
        val image = JournalFiles.image(c)!!
        assertTrue("the image carries the bounded tree marker",
            image.contains("finPages=@"))
        assertTrue("the image manifest is bounded: ${image.length}", image.length <= 4_000)
        val witness = JournalFiles.witness(c)!!
        assertTrue("the witness carries a bounded index line", witness.contains("\nindex="))
        assertTrue("the witness is bounded: ${witness.length}", witness.length <= 1_000)

        PassJournal.Work.resetForTests()
        val dash = PassJournal.dashboard(c)
        assertEquals("the newest fixture completion is shown", 1L + PassJournal.FIN_PAGE_MAX.toLong() * 2047L,
            dash.completed?.id)
        assertTrue("dashboard reads bounded bytes: ${PassJournal.Work.bytesRead.get()}",
            PassJournal.Work.bytesRead.get() <= 32_000L)
        assertTrue("dashboard digests bounded: ${PassJournal.Work.digests.get()}",
            PassJournal.Work.digests.get() <= 40L)
        assertTrue("dashboard materializes at most two pages",
            PassJournal.Work.pagesLoaded.get() <= 2L)

        PassJournal.Work.resetForTests()
        assertTrue("the full explicit scan still verifies every page", PassJournal.verifyAllPages(c))
        assertEquals(2048L, PassJournal.Work.pagesLoaded.get())
    }

    @Test
    fun `h13 - packed tree corruption and bit flips are still detected`() {
        val c = sparseFixture()
        // Corrupt the packed metadata root: the whole store refuses.
        val meta = File(JournalFiles.live(c), PassJournal.FIN_TREE_FILE)
        val original = meta.readText(Charsets.US_ASCII)
        meta.writeText(original.dropLast(1) + if (original.last() == '0') '1' else '0')
        assertFalse("packed metadata corruption fails the full scan", PassJournal.verifyAllPages(c))
        assertTrue("a corrupt tree refuses START",
            PassJournal.startPass(c, 5_000L) is PassJournal.StartResult.Refused)

        // Corrupt one page body (same length): page lookup and full scan detect it.
        meta.writeText(original)
        val pageFile = File(JournalFiles.live(c), "fin_1500")
        val payload = pageFile.readText()
        pageFile.writeText(payload.dropLast(1) + if (payload.last() == '0') '1' else '0')
        assertFalse("page corruption fails the full scan", PassJournal.verifyAllPages(c))
    }

    /* ================================================================== corruption + timers */

    @Test
    fun `h13 - dense corruption remains detectable through the bounded trust path`() {
        val (c, _) = denseFixture()
        val oldId = 1_000_000L
        // ids in the dense fixture start at 1; the old completion page is page 0.
        val oldPage = File(JournalFiles.live(c), "fin_0")
        val original = oldPage.readText()
        val damaged = original.replaceFirst("v3:", "v9:")
        assertTrue("fixture changed the page", damaged != original)
        oldPage.writeText(damaged)

        assertFalse("the full scan fails on the damaged old page", PassJournal.verifyAllPages(c))
        assertTrue("START refuses the damaged old page",
            PassJournal.startPass(c, 9_000L) is PassJournal.StartResult.Refused)
        assertEquals(PassJournal.StoredReconcile.Unavailable,
            PassJournal.reconcileRecorded(c, 1L, request(c, 1L, "old").report))
        // The newest completion is on another page: the dashboard still reads its own evidence.
        assertNotNull(PassJournal.dashboard(c).completed)

        oldPage.writeText(original)
        assertTrue("restored page passes the full scan", PassJournal.verifyAllPages(c))
    }

    @Test
    fun `h13 - same-length staged carried page corruption is detected and isolated`() {
        val c = ctx()
        committed(c)                                     // page 7812
        val far = 1_000_000_000L                         // another page
        assertTrue(PassJournal.begin(c, far, 5_000L))
        val before = JournalFiles.snapshot(c)
        val livePages = JournalFiles.pages(c)
        FileJournal.faults.onStagingForTests = { staged ->
            staged.listFiles().orEmpty()
                .filter { it.name.startsWith("fin_") }
                .filter { f -> livePages.containsKey(f.name.removePrefix("fin_").toIntOrNull()) }
                .forEach { f ->
                    val bytes = f.readBytes()
                    bytes[if (bytes.isEmpty()) 0 else bytes.size - 1] =
                        (if (bytes.last() == '0'.code.toByte()) '1'.code.toByte() else '0'.code.toByte())
                    f.writeBytes(bytes)
                }
        }
        val result = PassJournal.finish(c, request(c, far, "same-length"))
        FileJournal.faults.onStagingForTests = null
        assertTrue("same-length corruption refuses publication: $result",
            result is PassJournal.FinishResult.Rejected || result is PassJournal.FinishResult.Indeterminate)
        assertEquals("live evidence bytes are restored/isolated from staging", before, JournalFiles.snapshot(c))
        val cold = cold(c)
        assertEquals("the committed generation still decodes", 1, PassJournal.state(cold).fixCount)
    }

    @Test
    fun `h13 - every operation and both link and backup paths are instrumented with accurate labels`() {
        val c = ctx()
        PassJournal.Work.resetForTests()
        val id = PassJournal.nextId(c)
        assertTrue(PassJournal.finish(c, request(c, id, "timed")) is PassJournal.FinishResult.Saved)
        PassJournal.beginDelivery(c, id)
        PassJournal.completeDelivery(c, id, PassJournal.DeliveryState.FAILED)
        PassJournal.deliveryStillAuthorized(c, id)
        PassJournal.delivery(c)
        PassJournal.alertStateId(c)
        PassJournal.alertPostedId(c)
        PassJournal.pendingAlert(c)
        PassJournal.readStart(c)
        PassJournal.readCompletion(c)
        PassJournal.appendHistory(c, "line")
        PassJournal.appendUnbound(c, "unbound")
        PassJournal.begin(c, id + 1L, 9_000L)
        assertTrue(PassJournal.finish(c, request(c, id + 1L, "timed-next")) is
            PassJournal.FinishResult.Saved)
        PassJournal.state(c)
        PassJournal.deliveryDiagnostic(c)
        PassJournal.dashboard(c)
        PassJournal.verifyAllPages(c)
        PassJournal.reconcileRecorded(c, id, request(c, id, "timed").report)
        PassJournal.reconcile(c, 9_000L)
        // Exercise the byte-copy carry fallback path against a carried page.
        val far = 1_000_000_000L
        assertTrue(PassJournal.begin(c, far, 9_000L))
        val copyLinksBefore = PassJournal.Work.links.get()
        FileJournal.faults.forcePageCopyForTests = true
        assertTrue(PassJournal.finish(c, request(c, far, "timed-copy")) is
            PassJournal.FinishResult.Saved)
        FileJournal.faults.forcePageCopyForTests = false
        assertTrue("the copy path was exercised", PassJournal.Work.copies.get() > 0L)
        assertTrue("carry-copy timer recorded",
            (PassJournal.Work.calls["carry-copy"]?.get() ?: 0L) > 0L)
        assertTrue("the copy path did not count as a link", PassJournal.Work.links.get() == copyLinksBefore)

        val expected = listOf(
            "start", "begin", "finish", "claim", "ack", "history", "append-unbound",
            "dashboard", "state", "reconcile", "reconcile-recorded", "read-start",
            "read-completion", "delivery", "delivery-diagnostic", "delivery-auth",
            "alert-state", "alert-posted", "pending-alert", "verify-all-pages",
            "stage-pages", "backup-write", "carry-link", "carry-sync", "stage-finstat",
            "stage-image", "verify-stage", "stage-witness", "fsync-staging",
            "source-fence", "publish", "fsync-parent", "verify-published", "collect", "release"
        )
        for (op in expected) {
            assertTrue("$op was timed: ${PassJournal.Work.calls.keys}",
                (PassJournal.Work.calls[op]?.get() ?: 0L) > 0L)
            assertTrue("$op latency recorded",
                (PassJournal.Work.latencyNanos[op]?.get() ?: 0L) > 0L)
        }
        assertFalse("the old mislabeled 'append' timer is gone",
            PassJournal.Work.calls.containsKey("append"))
        assertTrue("hard-link carries were counted", PassJournal.Work.links.get() > 0L)
        assertTrue("backup writes were counted", PassJournal.Work.backupBytesWritten.get() > 0L)
        assertTrue("all reads were counted", PassJournal.Work.reads.get() > 0L)
    }
}
