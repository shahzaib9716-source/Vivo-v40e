package com.sentra.helper

import java.io.File

/**
 * r58-A test facade over the journal's durable FILE store: byte-reading, byte-writing and
 * byte-comparing the whole durable directory — image, fin pages and witness — plus seeding
 * the PINNED PREDECESSOR's preference store for the upgrade tests (E4).
 */
object JournalFiles {

    fun dir(c: android.content.Context): File = File(c.filesDir, FileJournal.DIR_NAME)

    fun image(c: android.content.Context): String? =
        File(dir(c), FileJournal.IMAGE_NAME).takeIf { it.isFile }?.readText()

    fun witness(c: android.content.Context): String? =
        File(dir(c), FileJournal.WITNESS_NAME).takeIf { it.isFile }?.readText()

    /** Write the authoritative image bytes directly (fixture-level editing/damage, E6). */
    fun write(c: android.content.Context, text: String) {
        dir(c).mkdirs()
        File(dir(c), FileJournal.IMAGE_NAME).writeText(text)
    }

    /** The durable fin pages, name suffix → content (E6 manifest/integrity tests). */
    fun pages(c: android.content.Context): Map<Int, String> =
        dir(c).listFiles { f -> f.name.startsWith("fin_") }
            ?.mapNotNull { f ->
                f.name.removePrefix("fin_").toIntOrNull()?.let { it to f.readText() }
            }?.toMap() ?: emptyMap()

    /**
     * BYTE SNAPSHOT of the whole durable directory (image + pages + witness + debris):
     * "byte-comparing the whole durable directory before/after each fault". The advisory
     * LOCK file is structural (created empty by any session, never interpreted), so it is
     * excluded from comparisons.
     */
    fun snapshot(c: android.content.Context): Map<String, String> =
        dir(c).listFiles()?.filter { it.isFile && it.name != FileJournal.LOCK_NAME }
            ?.associate { it.name to it.readText() } ?: emptyMap()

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
