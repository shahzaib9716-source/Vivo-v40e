package com.sentra.helper

import java.io.File

/**
 * r58-A test facade over the journal's durable FILE store: byte-reading, byte-writing and
 * byte-comparing the whole durable directory — image, fin pages and witness — plus seeding
 * the PINNED PREDECESSOR's preference store for the upgrade tests (E4).
 */
object JournalFiles {

    /** The flat journal directory (generation 0 / predecessor layout). */
    fun dir(c: android.content.Context): File = File(c.filesDir, FileJournal.DIR_NAME)

    /**
     * r59-A: published GENERATIONS, oldest first. `gen_<n>` only counts once published —
     * `gen_<n>.staging` debris is not a generation.
     */
    fun generations(c: android.content.Context): List<File> =
        dir(c).listFiles { f -> f.isDirectory && Regex("^gen_\\d+$").matches(f.name) }
            ?.sortedBy { it.name.removePrefix("gen_").toLong() } ?: emptyList()

    /** The directory the store actually reads: the newest published generation, else flat. */
    fun live(c: android.content.Context): File = generations(c).lastOrNull() ?: dir(c)

    fun image(c: android.content.Context): String? =
        File(live(c), FileJournal.IMAGE_NAME).takeIf { it.isFile }?.readText()

    fun witness(c: android.content.Context): String? =
        File(live(c), FileJournal.WITNESS_NAME).takeIf { it.isFile }?.readText()

    /** Write the image bytes ONLY (witness left stale — an integrity damage). */
    fun writeRaw(c: android.content.Context, text: String) {
        live(c).mkdirs()
        File(live(c), FileJournal.IMAGE_NAME).writeText(text)
    }

    /**
     * Write the image bytes and re-vouch them: the generation's witness is recomputed over
     * the new image and the pages on disk, so a fixture edit tests the RECORD GRAMMAR rather
     * than a witness mismatch.
     */
    fun write(c: android.content.Context, text: String) {
        writeRaw(c, text)
        val gens = generations(c)
        if (gens.isNotEmpty()) {
            val gen = gens.last().name.removePrefix("gen_").toLong()
            File(live(c), FileJournal.WITNESS_NAME).writeText(witnessFor(gen, text, pages(c)))
        }
    }

    /** The durable fin pages of the live generation, page number → content. */
    fun pages(c: android.content.Context): Map<Int, String> =
        live(c).listFiles { f -> f.name.startsWith("fin_") }
            ?.mapNotNull { f ->
                f.name.removePrefix("fin_").toIntOrNull()?.let { it to f.readText() }
            }?.toMap() ?: emptyMap()

    /**
     * BYTE SNAPSHOT of the whole durable journal directory, every generation included
     * (relative path → exact bytes as UTF-8): "the committed generation is untouched".
     * The advisory LOCK file is structural and excluded.
     */
    fun snapshot(c: android.content.Context): Map<String, String> {
        val root = dir(c)
        if (!root.isDirectory) return emptyMap()
        val out = HashMap<String, String>()
        root.walkTopDown().forEach { f ->
            // r60-B (G9): owners/ holds OS liveness locks, not journal evidence — a token
            // file may legitimately appear between two snapshots of identical evidence.
            if (f.isDirectory && f.name == "owners" && f.parentFile == root) return@forEach
            if (f.isFile && f.name != FileJournal.LOCK_NAME && f.parentFile?.name != "owners") {
                out[f.relativeTo(root).path] = f.readText()
            } else if (f.isDirectory && f != root) {
                out[f.relativeTo(root).path + "/"] = ""
            }
        }
        return out.toSortedMap()
    }

    /** Exact-BYTE snapshot (base64 values) for malformed-UTF-8 fixtures. */
    fun snapshotBytes(c: android.content.Context): Map<String, String> {
        val root = dir(c)
        if (!root.isDirectory) return emptyMap()
        val out = HashMap<String, String>()
        root.walkTopDown().forEach { f ->
            if (f.isDirectory && f.name == "owners" && f.parentFile == root) return@forEach
            if (f.isFile && f.name != FileJournal.LOCK_NAME && f.parentFile?.name != "owners") {
                out[f.relativeTo(root).path] =
                    java.util.Base64.getEncoder().encodeToString(f.readBytes())
            } else if (f.isDirectory && f != root) {
                out[f.relativeTo(root).path + "/"] = ""
            }
        }
        return out.toSortedMap()
    }

    /** The witness payload for one generation, in the store's own v2 format. */
    fun witnessFor(generation: Long, image: String, pages: Map<Int, String>): String {
        val marker = Regex("(?m)^finPages=@([0-9a-f]{64}:[0-9]+)$").find(image)
        val head = buildString {
            append("witness v2\n")
            append("gen=").append(generation).append('\n')
            append("rev=").append(generation).append('\n')
            append("image=").append(FileJournal.sha256Hex(image)).append('\n')
            if (marker != null) {
                append("index=").append(marker.groupValues[1]).append('\n')
            } else {
                for ((page, payload) in pages.toSortedMap()) {
                    append("page=").append(page).append(':')
                        .append(FileJournal.sha256Hex(payload)).append('\n')
                }
            }
        }
        return head + "end=" + FileJournal.sha256Hex(head)
    }

    /**
     * Write one complete published generation directly (hand-authored record, e.g. a semantic
     * counterexample the codec itself would never produce). r61-D: a scale fixture gets the
     * production packed metadata tree, stat sidecar and clean page backups so hot-path budgets
     * measure the real store shape.
     */
    fun writeGeneration(
        c: android.content.Context,
        generation: Long,
        image: String,
        pages: Map<Int, String> = emptyMap(),
        witness: String? = null
    ) {
        val g = File(dir(c), "gen_$generation")
        g.mkdirs()
        for ((page, payload) in pages) File(g, "fin_$page").writeText(payload)
        val useTree = pages.size > FinTree.INLINE_PAGES_MAX
        var finalImage = image
        val treeBytes: ByteArray?
        if (useTree) {
            val descs = pages.toSortedMap().map { (page, payload) ->
                Triple(page, payload.lines().count { it.isNotEmpty() },
                    FileJournal.sha256Hex(payload))
            }
            val tree = FinTree.fromDescriptors(descs)
            val marker = FinTree.marker(tree.root, tree.count)
            finalImage = image.replace(Regex("(?m)^finPages=.*$"), "finPages=$marker")
            treeBytes = tree.pendingBytes
            File(g, PassJournal.FIN_TREE_FILE).writeBytes(treeBytes!!)
        } else treeBytes = null
        File(g, FileJournal.IMAGE_NAME).writeText(finalImage)
        val finWitness = witness ?: witnessFor(generation, finalImage, pages)
        File(g, FileJournal.WITNESS_NAME).writeText(finWitness)
        // The bounded stat authentication sidecar, computed from the exact written files.
        val stat = buildString {
            for ((page, payload) in pages.toSortedMap()) {
                val f = File(g, "fin_$page")
                val attrs = java.nio.file.Files.readAttributes(
                    f.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java
                )
                val sha = FileJournal.sha256Hex(payload)
                append(page).append(':').append(payload.lines().count { it.isNotEmpty() })
                    .append(':').append(attrs.size()).append(':')
                    .append(attrs.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS))
                    .append(':').append(sha).append('\n')
                val backupDir = File(dir(c), "pagebackup")
                backupDir.mkdirs()
                val backup = File(backupDir, sha)
                if (!backup.isFile) backup.writeText(payload)
            }
        }
        File(g, PageTrust.STAT_NAME).writeText(stat)
    }

    /** Remove every generation/decoy generation directory and flat file (keep the lock). */
    fun wipeGenerations(c: android.content.Context) {
        dir(c).listFiles()?.forEach { if (it.name != FileJournal.LOCK_NAME) it.deleteRecursively() }
    }

    /**
     * Seed the PINNED PREDECESSOR's authoritative store: the `journal_v2` blob plus its fixed
     * fin-shard keys, written durably into the predecessor's isolated preference file, with
     * the new file store left UNINITIALIZED (no image, no witness) — the exact upgrade (E4)
     * starting point. Optionally also seeds flat keys into a different store.
     */
    fun seedPredecessor(
        c: android.content.Context,
        blob: String,
        shardKeys: Map<Int, String> = emptyMap(),
        file: String = PassJournal.JOURNAL_FILE
    ) {
        // The new file store has never run: no durable bytes at all.
        dir(c).deleteRecursively()
        val prefs = c.getSharedPreferences(file, android.content.Context.MODE_PRIVATE)
            as android.content.FakePrefs
        prefs.data.clear()
        prefs.disk.clear()
        prefs.data[PassJournal.KEY_BLOB] = blob
        prefs.disk[PassJournal.KEY_BLOB] = blob
        for ((shard, payload) in shardKeys) {
            prefs.data[PassJournal.finPageName(shard)] = payload
            prefs.disk[PassJournal.finPageName(shard)] = payload
        }
    }

    /** Delete the whole durable journal directory (back to "genuinely uninitialized"). */
    fun wipe(c: android.content.Context) {
        dir(c).deleteRecursively()
    }

    /* -------- fault knobs (file-store equivalents of the old FakePrefs journal knobs) ----- */

    /** Reject the next N commit attempts outright (storage full). */
    fun rejectNextCommit() {
        FileJournal.faults.failCommitAttempts = 1
    }

    /** Reject every commit whose staged image matches (the old per-key rejection). */
    fun rejectCommitsMatching(predicate: (String) -> Boolean) {
        FileJournal.faults.commitPredicate = predicate
    }

    /** Completion commits only (the old `failWriteForKeys = {KEY_DONE_ID}`). */
    fun rejectDoneCommits() = rejectCommitsMatching { it.contains("\ndoneId=") }

    /** START-marker commits only (the old `failWriteForKeys = {KEY_START_ID, KEY_START_MS}`). */
    fun rejectStartCommits() = rejectCommitsMatching { Regex("\npending=[1-9]").containsMatchIn(it) }

    /** Clear commit-rejection faults. */
    fun allowCommits() {
        FileJournal.faults.commitPredicate = null
        FileJournal.faults.failCommitAttempts = 0
        FileJournal.faults.failCommitsFromSuccess = Int.MAX_VALUE
    }
}
