package com.sentra.helper

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * r61-C (review 58 H10): canonical grammar + exact-byte integrity + a trusted page-validation
 * boundary for old and newly adopted pages.
 */
class R61CGrammarIntegrityTest : R60AHarness() {

    private fun sha(text: String): String = FileJournal.sha256Hex(text)

    private fun seal(body: String): String = body + "end=" + FileJournal.sha256Hex(body)

    private fun reseal(c: android.content.Context, body: String) {
        File(JournalFiles.live(c), FileJournal.WITNESS_NAME).writeText(seal(body))
    }

    private fun liveWitnessBody(c: android.content.Context): String =
        JournalFiles.witness(c)!!.substringBefore("end=")

    private fun other(c: android.content.Context) = android.content.Context(c.prefs).apply {
        grantedPermissions = setOf("android.permission.WRITE_SECURE_SETTINGS")
    }

    private fun manifestOf(pages: Map<Int, String>, counts: Map<Int, Int> = emptyMap()): String =
        pages.toSortedMap().entries.joinToString(";") { (page, payload) ->
            "$page:${counts[page] ?: payload.lines().count { it.isNotEmpty() }}:${sha(payload)}"
        }

    private fun replaceManifest(image: String, manifest: String): String =
        image.replace(Regex("(?m)^finPages=.*$"), "finPages=$manifest")

    /* ================================================================== witness grammar */

    @Test
    fun `h10 - a resealed witness with an embedded second end line is refused`() {
        val c = ctx()
        committed(c)
        val body = liveWitnessBody(c) + "end=" + "0".repeat(64) + "\n"
        reseal(c, body)
        assertTrue(refusedCold(c))
    }

    @Test
    fun `h10 - a resealed witness with an extra blank line is refused`() {
        val c = ctx()
        committed(c)
        reseal(c, liveWitnessBody(c) + "\n")
        assertTrue(refusedCold(c))
    }

    @Test
    fun `h10 - a resealed witness with non-canonical gen and rev integers is refused`() {
        val c = ctx()
        committed(c)
        val gen = JournalFiles.generations(c).last().name.removePrefix("gen_").toLong()
        val body = liveWitnessBody(c)
            .replace("gen=$gen\n", "gen=+$gen\n")
            .replace("rev=$gen\n", "rev=+$gen\n")
        assertTrue(body.contains("gen=+$gen\n"))
        reseal(c, body)
        assertTrue(refusedCold(c))
    }

    @Test
    fun `h10 - a witness page alias and a manifest page alias are refused`() {
        run {
            val c = ctx()
            committed(c)
            val page = JournalFiles.pages(c).keys.single()
            val body = liveWitnessBody(c).replace("page=$page:", "page=0$page:")
            assertTrue(body.contains("page=0$page:"))
            reseal(c, body)
            assertTrue("witness page alias", refusedCold(c))
        }
        run {
            val c = ctx()
            committed(c)
            val page = JournalFiles.pages(c).keys.single()
            JournalFiles.write(c, JournalFiles.image(c)!!.replace(
                "finPages=$page:", "finPages=0$page:"
            ))
            assertTrue("manifest page alias", refusedCold(c))
        }
    }

    @Test
    fun `h10 - non-canonical numeric fields in the image are refused`() {
        val c = ctx()
        committed(c)
        val image = JournalFiles.image(c)!!
        val bootLine = image.lines().single { it.startsWith("boot=") }
        JournalFiles.write(c, image.replace(bootLine, bootLine.replace("boot=", "boot=+")))
        assertTrue(refusedCold(c))
    }

    /* ================================================================== field grammar */

    @Test
    fun `h10 - invalid title escaping is refused and canonical escaping still loads`() {
        val c = ctx()
        committed(c)
        val image = JournalFiles.image(c)!!
        val title = image.lines().single { it.startsWith("doneTitle=") }
        JournalFiles.write(c, image.replace(title, "doneTitle=bad%ZZ"))
        assertTrue("invalid escape in title", refusedCold(c))

        val ok = ctx()
        val id = PassJournal.nextId(ok)
        val base = request(ok, id, "escape")
        val escaped = base.copy(report = base.report.copy(title = "50% = ok", body = "a%b=c"))
        assertTrue(PassJournal.finish(ok, escaped) is PassJournal.FinishResult.Saved)
        val cold = cold(ok)
        val done = PassJournal.readCompletion(cold)
        assertTrue(done is PassJournal.Read.Present)
        assertEquals("50% = ok", (done as PassJournal.Read.Present).value.title)
        assertEquals("a%b=c", done.value.body)
    }

    @Test
    fun `h10 - an unrelated creditId is refused`() {
        val c = ctx()
        committed(c)                                 // completion/credit id is 1000001
        edit(c, "creditId", "1000000")               // in range and below last, but not evidence
        val before = JournalFiles.snapshot(c)
        assertTrue(refusedCold(c))
        assertEquals(before, JournalFiles.snapshot(c))

        val d = ctx()
        committed(d)
        edit(d, "creditId", "1000001")
        assertEquals(1, PassJournal.state(cold(d)).fixCount)
    }

    @Test
    fun `h10 - an uncredited completion may not retain its own credit id`() {
        val c = ctx()
        committed(c)
        edit(c, "doneCredit", "0")
        assertTrue(refusedCold(c))
    }

    @Test
    fun `h10 - empty fin manifest entries are not canonical`() {
        val c = ctx()
        committed(c)
        val manifest = JournalFiles.image(c)!!.lineSequence()
            .single { it.startsWith("finPages=") }.removePrefix("finPages=")
        edit(c, "finPages", ";;$manifest")
        assertTrue(refusedCold(c))
    }

    @Test
    fun `h10 - a malformed standalone completion id is refused`() {
        val c = ctx()
        committed(c)
        edit(c, "doneId", "BAD")
        assertTrue(refusedCold(c))
    }

    @Test
    fun `h10 - a malformed owner token is refused`() {
        val c = ctx()
        val id = PassJournal.nextId(c)
        val image = JournalFiles.image(c)!!
        val owners = image.lineSequence().single { it.startsWith("owners=") }
        JournalFiles.write(c, image.replace(owners, "owners=$id:malformed token:999"))
        val before = JournalFiles.snapshot(c)
        assertTrue(refusedCold(c))
        assertEquals(before, JournalFiles.snapshot(c))

        val d = ctx()
        val did = PassJournal.nextId(d)
        val dimage = JournalFiles.image(d)!!
        val downers = dimage.lineSequence().single { it.startsWith("owners=") }
        JournalFiles.write(d, dimage.replace(downers, "owners=$did:1-deadbeef:999"))
        assertEquals("a canonical owner token still fences a dead token",
            true, PassJournal.startPass(cold(d), 5_000L) is PassJournal.StartResult.Started)
    }

    @Test
    fun `h10 - malformed raw UTF-8 bytes cannot pass via replacement text hashing`() {
        val c = ctx()
        committed(c)
        val live = JournalFiles.live(c)
        val gen = JournalFiles.generations(c).last().name.removePrefix("gen_").toLong()
        val imageText = JournalFiles.image(c)!!
        val titleLine = imageText.lines().single { it.startsWith("doneTitle=") }
        val validText = imageText.replace(titleLine, "doneTitle=Bad\uFFFDTitle")
        val validBytes = validText.toByteArray(Charsets.UTF_8)
        val marker = "\uFFFD".toByteArray(Charsets.UTF_8)
        val at = indexOf(validBytes, marker)
        assertTrue("fixture contains the replacement marker", at >= 0)
        val raw = ByteArray(validBytes.size - marker.size + 1)
        System.arraycopy(validBytes, 0, raw, 0, at)
        raw[at] = 0xFF.toByte()
        System.arraycopy(validBytes, at + marker.size, raw, at + 1,
            validBytes.size - at - marker.size)
        assertFalse("raw bytes differ from the decoded text encoding",
            raw.contentEquals(validBytes))
        File(live, FileJournal.IMAGE_NAME).writeBytes(raw)
        File(live, FileJournal.WITNESS_NAME).writeText(
            JournalFiles.witnessFor(gen, validText, JournalFiles.pages(c))
        )
        val before = JournalFiles.snapshotBytes(c)

        assertNull("strict UTF-8 refuses the malformed image", PassJournal.state(c).fixCount)
        assertFalse(PassJournal.verifyAllPages(c))
        assertTrue(refusedCold(c))
        assertEquals(before, JournalFiles.snapshotBytes(c))
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }

    /* ================================================================== page validation boundary */

    @Test
    fun `h10 - an old duplicate-id page authorizes no recovery and no START`() {
        val c = ctx()
        committed(c)                                 // a recoverable completion exists
        val pages = JournalFiles.pages(c)
        val page = pages.keys.single()
        val dupPayload = "1:v3:${"a".repeat(64)}\n1:v3:${"b".repeat(64)}"
        val withDup = pages + (0 to dupPayload)
        assertTrue("id 1 is not on the completion page", page != 0)
        val image = replaceManifest(JournalFiles.image(c)!!, manifestOf(withDup, mapOf(0 to 1)))
        JournalFiles.wipeGenerations(c)
        JournalFiles.writeGeneration(c, 1, image, withDup)

        assertFalse("the full scan fails on the duplicate-id page", PassJournal.verifyAllPages(c))
        Notifier.resetPublicationForTests()
        assertNull("the invalid page authorizes no recovery candidate", PassJournal.pendingAlert(c))
        Remediation.recover(c)
        assertNull("no recovery notification was posted", Notifier.lastAttemptedAlert)

        val before = JournalFiles.snapshot(c)
        assertTrue("START is refused while any page is invalid",
            PassJournal.startPass(c, 5_000L) is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))
    }

    @Test
    fun `h10 - an old duplicate-id page is not carried into Saved`() {
        val c = ctx()
        committed(c)
        val reserved = PassJournal.nextId(c)
        val pages = JournalFiles.pages(c)
        val dupPayload = "1:v3:${"a".repeat(64)}\n1:v3:${"b".repeat(64)}"
        val withDup = pages + (0 to dupPayload)
        val image = replaceManifest(JournalFiles.image(c)!!, manifestOf(withDup, mapOf(0 to 1)))
        JournalFiles.wipeGenerations(c)
        JournalFiles.writeGeneration(c, 1, image, withDup)
        val before = JournalFiles.snapshot(c)

        val result = PassJournal.finish(c, request(c, reserved, "carry"))
        assertTrue("a commit carrying an invalid old page is refused: $result",
            result !is PassJournal.FinishResult.Saved)
        assertEquals("the refused commit wrote nothing", before, JournalFiles.snapshot(c))
    }

    @Test
    fun `h10 - a page declaring Int MAX entries can neither START nor save`() {
        val c = ctx()
        committed(c)
        val page = JournalFiles.pages(c).keys.single()
        val image = JournalFiles.image(c)!!.replace(
            Regex("finPages=$page:\\d+:"), "finPages=$page:2147483647:"
        )
        JournalFiles.write(c, image)
        val before = JournalFiles.snapshot(c)

        assertFalse("the over-large manifest count fails the full scan", PassJournal.verifyAllPages(c))
        assertTrue("START refuses the over-large page count",
            PassJournal.startPass(c, 5_000L) is PassJournal.StartResult.Refused)
        assertEquals(before, JournalFiles.snapshot(c))
    }
}
