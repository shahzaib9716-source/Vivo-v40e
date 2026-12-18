package com.sentra.helper

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * r61-D (H13): the authenticated, bounded FIN metadata directory.
 *
 * A large page set no longer rides the image/witness as O(pages) text. The image and witness
 * carry only a constant-size `@root:count` marker; this packed ASCII file holds sorted fixed-size
 * leaf descriptors (`page:count:sha256`, 80 hex chars each) followed by a binary SHA-256 tree
 * over those leaves. A lookup reads one binary-search path (O(log pages) fixed-size reads) and
 * verifies the Merkle proof to the authenticated root; the full scan still verifies every leaf
 * and every page. The file is ASCII-only so byte snapshots remain exact.
 */
internal class FinTree private constructor(
    private val data: ByteArray?,
    private val file: File?,
    val root: String,
    val count: Int
) {
    val padded: Int = nextPow2(count)

    /** The packed bytes when this tree has not been written to a generation yet. */
    val pendingBytes: ByteArray? get() = data

    private fun read(offset: Int, len: Int): ByteArray {
        val out = ByteArray(len)
        if (data != null) {
            System.arraycopy(data, offset, out, 0, len)
        } else {
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(offset.toLong())
                raf.readFully(out)
            }
        }
        PassJournal.Work.bytesRead.addAndGet(len.toLong())
        PassJournal.Work.reads.incrementAndGet()
        return out
    }

    private fun leafHash(idx: Int): String {
        val leaf = read(idx * LEAF, LEAF)
        return FileJournal.sha256Hex(String(leaf, StandardCharsets.US_ASCII))
    }

    private fun storedHashOffset(level: Int, idx: Int): Int {
        // level 1 hashes start right after leaves; level L counts P >> L entries.
        var prefix = 0
        var l = 1
        while (l < level) {
            prefix += (padded shr l) * HASH_LEN
            l++
        }
        return padded * LEAF + prefix + idx * HASH_LEN
    }

    /** Parse one 80-char leaf into (page, count, sha); null on malformed grammar. */
    private fun parseLeaf(raw: ByteArray): Triple<Int, Int, String>? {
        if (raw.size != LEAF) return null
        val text = String(raw, StandardCharsets.US_ASCII)
        val page = text.substring(0, 8).toLongOrNull(16)?.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
            ?: return null
        val cnt = text.substring(8, 16).toLongOrNull(16)?.takeIf { it in 0..Int.MAX_VALUE }?.toInt()
            ?: return null
        val sha = text.substring(16)
        if (!SHA256_HEX.matches(sha)) return null
        return Triple(page, cnt, sha)
    }

    private fun encodeLeaf(page: Int, count: Int, sha: String): ByteArray =
        String.format("%08x%08x%s", page, count, sha).toByteArray(StandardCharsets.US_ASCII)

    /** Descriptor for [page], with a Merkle proof verified against [root]. Null = absent. */
    fun descriptor(page: Int): Pair<Int, String>? {
        if (count <= 0) return null
        var lo = 0
        var hi = count - 1
        var hit = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val leaf = read(mid * LEAF, LEAF)
            val d = parseLeaf(leaf) ?: throw FinPageCorrupt("fin tree leaf malformed")
            if (d.first < page) lo = mid + 1
            else if (d.first > page) hi = mid - 1
            else { hit = mid; break }
        }
        if (hit < 0) return null
        val leafBytes = read(hit * LEAF, LEAF)
        val d = parseLeaf(leafBytes) ?: throw FinPageCorrupt("fin tree leaf malformed")
        var h = FileJournal.sha256Hex(String(leafBytes, StandardCharsets.US_ASCII))
        var idx = hit
        var siblingIsLeaf = true
        var level = 0
        while (padded shr (level + 1) > 0) {
            val sibling = idx xor 1
            val sh = if (siblingIsLeaf) {
                leafHash(sibling)
            } else {
                val raw = read(storedHashOffset(level, sibling), HASH_LEN)
                String(raw, StandardCharsets.US_ASCII)
            }
            h = if (idx % 2 == 0) FileJournal.sha256Hex(h + sh)
                else FileJournal.sha256Hex(sh + h)
            idx = idx ushr 1
            level++
            siblingIsLeaf = false
        }
        if (h != root) throw FinPageCorrupt("fin tree proof mismatch for page $page")
        return d.second to d.third
    }

    /** Every descriptor in page order, verifying the whole tree against [root]. */
    fun allDescriptors(): List<Triple<Int, Int, String>> {
        if (count <= 0) return emptyList()
        val leaves = read(0, padded * LEAF)
        var levelBytes: List<String> = (0 until padded).map { idx ->
            FileJournal.sha256Hex(String(leaves, idx * LEAF, LEAF, StandardCharsets.US_ASCII))
        }
        val level = 0
        var current = levelBytes
        var l = level
        while (current.size > 1) {
            val nextCount = current.size / 2
            val next = ArrayList<String>(nextCount)
            for (i in 0 until nextCount) {
                next.add(FileJournal.sha256Hex(current[i * 2] + current[i * 2 + 1]))
            }
            current = next
            l++
        }
        if (current.singleOrNull() != root) throw FinPageCorrupt("fin tree root mismatch")
        val out = ArrayList<Triple<Int, Int, String>>(count)
        var prevPage = -1
        for (i in 0 until count) {
            val d = parseLeaf(leaves.copyOfRange(i * LEAF, (i + 1) * LEAF))
                ?: throw FinPageCorrupt("fin tree leaf malformed")
            if (d.first <= prevPage) throw FinPageCorrupt("fin tree page order")
            if (d.second < 0 || d.second > PassJournal.FIN_PAGE_MAX) {
                throw FinPageCorrupt("fin tree entry count")
            }
            out.add(d)
            prevPage = d.first
        }
        return out
    }

    fun lastDescriptor(): Triple<Int, Int, String> {
        if (count <= 0) throw FinPageCorrupt("fin tree empty")
        // Read the last leaf and verify its proof through descriptor lookup.
        val raw = read((count - 1) * LEAF, LEAF)
        val d = parseLeaf(raw) ?: throw FinPageCorrupt("fin tree leaf malformed")
        descriptor(d.first)
        return d
    }

    companion object {
        const val LEAF = 80
        const val HASH_LEN = 64

        /** Pages up to this count ride inline in the image/witness (bounded metadata). */
        const val INLINE_PAGES_MAX = 128

        private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

        private fun nextPow2(n: Int): Int {
            var p = 1
            while (p < n) p = p shl 1
            return p
        }

        fun load(file: File, root: String, count: Int): FinTree {
            if (!SHA256_HEX.matches(root) || count <= 0) throw FinPageCorrupt("fin tree marker")
            val padded = nextPow2(count)
            val expectedSize = padded.toLong() * LEAF + (padded - 1L) * HASH_LEN
            if (!file.isFile || file.length() != expectedSize) {
                throw FinPageCorrupt("fin tree file missing or wrong size")
            }
            val tail = RandomAccessFile(file, "r").use { raf ->
                raf.seek(expectedSize - HASH_LEN)
                val b = ByteArray(HASH_LEN)
                raf.readFully(b)
                b
            }
            PassJournal.Work.bytesRead.addAndGet(HASH_LEN.toLong())
            PassJournal.Work.reads.incrementAndGet()
            val actual = String(tail, StandardCharsets.US_ASCII)
            if (actual != root) throw FinPageCorrupt("fin tree root mismatch")
            return FinTree(null, file, root, count)
        }

        fun fromDescriptors(descriptors: List<Triple<Int, Int, String>>): FinTree {
            require(descriptors.isNotEmpty())
            val count = descriptors.size
            val padded = nextPow2(count)
            val total = padded * LEAF + (padded - 1) * HASH_LEN
            val data = ByteArray(total) { '0'.code.toByte() }
            for ((i, d) in descriptors.withIndex()) {
                if (i > 0 && d.first <= descriptors[i - 1].first) {
                    throw FinPageCorrupt("fin tree page order")
                }
                val leaf = String.format("%08x%08x%s", d.first, d.second, d.third)
                    .toByteArray(StandardCharsets.US_ASCII)
                System.arraycopy(leaf, 0, data, i * LEAF, LEAF)
            }
            var current = ArrayList<String>(padded)
            for (i in 0 until padded) {
                current.add(FileJournal.sha256Hex(
                    String(data, i * LEAF, LEAF, StandardCharsets.US_ASCII)
                ))
            }
            var offset = padded * LEAF
            while (current.size > 1) {
                val next = ArrayList<String>(current.size / 2)
                for (i in 0 until current.size / 2) {
                    val h = FileJournal.sha256Hex(current[i * 2] + current[i * 2 + 1])
                    next.add(h)
                    val bytes = h.toByteArray(StandardCharsets.US_ASCII)
                    System.arraycopy(bytes, 0, data, offset + i * HASH_LEN, HASH_LEN)
                }
                offset += (current.size / 2) * HASH_LEN
                current = next
            }
            return FinTree(data, null, current.single(), count)
        }

        fun marker(root: String, count: Int): String = "@$root:$count"

        fun parseMarker(marker: String): Pair<String, Int>? {
            if (!marker.startsWith("@")) return null
            val rest = marker.substring(1)
            val i = rest.indexOf(':')
            if (i <= 0) return null
            val root = rest.substring(0, i)
            val count = rest.substring(i + 1).toIntOrNull() ?: return null
            if (!SHA256_HEX.matches(root) || count <= 0) return null
            return root to count
        }
    }

    /** The inline canonical grammar the existing witness/image already uses. */
    fun descriptorString(): List<String> =
        allDescriptors().map { "${it.first}:${it.second}:${it.third}" }
}

/**
 * r61-D (H13): the bounded per-generation page authentication sidecar (`finstat`).
 * One line per page: `page:count:size:mtimeNanos:sha256`. Every page written by this store is
 * validated before publication, so a hot-path trust check can verify the manifest declaration
 * AND the page file's stat identity (size + mtime) without reading the page bytes again. Any
 * stat/declaration disagreement falls back to materializing and hash-verifying that page; a
 * hand-authored generation without this sidecar falls back to the full scan.
 */
internal class PageTrust(private val dir: File, private val file: File) {
    data class Entry(val count: Int, val size: Long, val mtime: Long, val sha: String)

    @Volatile
    private var loaded: Map<Int, Entry>? = null

    fun load(): Map<Int, Entry>? {
        loaded?.let { return it }
        if (!file.isFile) return null
        val text = try { file.readText(Charsets.US_ASCII) } catch (_: Throwable) { return null }
        val map = HashMap<Int, Entry>()
        for (line in text.split('\n')) {
            if (line.isEmpty()) continue
            val p = line.split(':')
            if (p.size != 5) return null
            val page = p[0].toIntOrNull() ?: return null
            val count = p[1].toIntOrNull() ?: return null
            val size = p[2].toLongOrNull() ?: return null
            val mtime = p[3].toLongOrNull() ?: return null
            val sha = p[4]
            if (!SHA256_HEX.matches(sha)) return null
            map[page] = Entry(count, size, mtime, sha)
        }
        loaded = map
        return map
    }

    fun matches(page: Int, declaredCount: Int, declaredSha: String): Boolean {
        if (loaded == null && file.isFile) {
            // Keep the read instrumentation honest about the sidecar itself.
            try { PassJournal.Work.bytesRead.addAndGet(file.length()) } catch (_: Throwable) {}
            PassJournal.Work.reads.incrementAndGet()
        }
        val map = try { load() } catch (_: Throwable) { null } ?: return false
        val e = map[page] ?: return false
        if (e.count != declaredCount || e.sha != declaredSha) return false
        return try {
            val attrs = java.nio.file.Files.readAttributes(
                File(dir, FileJournal.pageName(page)).toPath(),
                java.nio.file.attribute.BasicFileAttributes::class.java
            )
            if (!attrs.isRegularFile) return false
            attrs.size() == e.size && attrs.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS) == e.mtime
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        private val SHA256_HEX = Regex("^[0-9a-f]{64}$")

        fun of(dir: File): PageTrust? {
            val file = File(dir, STAT_NAME)
            return if (file.isFile) PageTrust(dir, file) else null
        }

        const val STAT_NAME = "finstat"
    }
}
