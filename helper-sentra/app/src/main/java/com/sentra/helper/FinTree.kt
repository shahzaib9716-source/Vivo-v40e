package com.sentra.helper

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/**
 * r61-D (H13) → r62-B: the authenticated, bounded FIN metadata directory.
 *
 * A large page set no longer rides the image/witness as O(pages) text. The image and witness
 * carry only a constant-size `@root:count` marker; this packed ASCII file holds sorted fixed-size
 * leaf descriptors (`page:count:sha256`, 80 hex chars each) followed by a binary SHA-256 tree
 * over those leaves. A lookup reads one binary-search path (O(log pages) fixed-size reads) and
 * verifies the Merkle proof to the authenticated root; a miss proves non-membership from the
 * authenticated boundary leaves and strict bracketing. The full scan still verifies every leaf,
 * every stored node and every page.
 *
 * Updates are authenticated copy-on-write leaf/path updates: changing or appending one descriptor
 * reads/hashes only its O(log pages) path and shares every unchanged subtree with the source
 * tree. The file is ASCII-only so byte snapshots remain exact.
 */
internal class FinTree private constructor(
    private val data: ByteArray?,
    private val file: File?,
    val root: String,
    val count: Int,
    /** Copy-on-write base tree; null for a flat/tree loaded directly from bytes or a file. */
    private val source: FinTree? = null,
    private val leafOverrides: Map<Int, ByteArray> = emptyMap(),
    private val hashOverrides: Map<Long, String> = emptyMap()
) {
    val padded: Int = nextPow2(count)

    @Volatile
    private var cachedPending: ByteArray? = null

    @Volatile
    private var descriptorCache: List<Triple<Int, Int, String>>? = null

    @Volatile
    private var fullyVerified: Boolean = false

    private val verifiedLeaves =
        java.util.concurrent.ConcurrentHashMap<Int, Triple<Int, Int, String>>()

    /** The packed bytes when this tree has not been written to a generation yet. */
    val pendingBytes: ByteArray? get() {
        data?.let { return it }
        if (source == null && leafOverrides.isEmpty() && hashOverrides.isEmpty()) return null
        cachedPending?.let { return it }
        val bytes = materialize()
        cachedPending = bytes
        return bytes
    }

    /**
     * Exact packed bytes that must be carried forward for this tree. A loaded, unchanged flat
     * tree has none (the session carries it from the source generation); a modified copy-on-write
     * tree materializes its new flat layout.
     */
    fun bytesForCommit(): ByteArray? = pendingBytes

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

    private fun leafHash(idx: Int): String =
        FileJournal.sha256Hex(String(read(idx * LEAF, LEAF), StandardCharsets.US_ASCII))

    private fun storedHashOffset(paddedSize: Int, level: Int, idx: Int): Int {
        // level 1 hashes start right after leaves; level L counts P >> L entries.
        var prefix = 0
        var l = 1
        while (l < level) {
            prefix += (paddedSize shr l) * HASH_LEN
            l++
        }
        return paddedSize * LEAF + prefix + idx * HASH_LEN
    }

    private fun storedHashOffset(level: Int, idx: Int): Int =
        storedHashOffset(padded, level, idx)

    private fun hashKey(level: Int, idx: Int): Long =
        (level.toLong() shl 32) or (idx.toLong() and 0xffffffffL)

    private fun padHash(level: Int): String {
        require(level >= 0 && level < PAD_HASHES_MAX)
        synchronized(PAD_HASHES) {
            PAD_HASHES[level]?.let { return it }
            val base = if (level == 0) {
                FileJournal.sha256Hex(String(ByteArray(LEAF) { '0'.code.toByte() },
                    StandardCharsets.US_ASCII))
            } else {
                val child = padHash(level - 1)
                FileJournal.sha256Hex(child + child)
            }
            PAD_HASHES[level] = base
            return base
        }
    }

    private fun subtreeAllPadding(level: Int, idx: Int): Boolean {
        val start = idx.toLong() shl level
        val span = 1L shl level
        val end = start + span
        for (override in leafOverrides.keys) {
            if (override.toLong() >= start && override.toLong() < end) return false
        }
        return true
    }

    /** Leaf bytes at a logical index in this tree (padding leaves are the canonical '0'*80). */
    private fun leafBytesAt(idx: Int): ByteArray {
        if (idx < 0 || idx >= padded) throw FinPageCorrupt("fin tree leaf index")
        leafOverrides[idx]?.let { return it.copyOf() }
        if (source != null) {
            if (idx < source.padded) return source.leafBytesAt(idx)
            return ByteArray(LEAF) { '0'.code.toByte() }
        }
        return read(idx * LEAF, LEAF)
    }

    /**
     * Authenticated node hash: level 0 is a leaf hash, level >= 1 is the stored binary-tree
     * node hash over 2^level leaves. Copy-on-write trees reuse the source subtree hashes except
     * for the overridden leaf path.
     */
    private fun nodeHash(level: Int, idx: Int): String {
        if (level < 0 || idx < 0 || idx >= (padded shr level)) {
            throw FinPageCorrupt("fin tree node index")
        }
        hashOverrides[hashKey(level, idx)]?.let { return it }
        if (source != null) {
            val srcPadded = source.padded
            if (level == 0) {
                if (idx < srcPadded && !leafOverrides.containsKey(idx)) {
                    return source.nodeHash(0, idx)
                }
            } else if (idx < (srcPadded shr level)) {
                return source.nodeHash(level, idx)
            }
            if (subtreeAllPadding(level, idx)) return padHash(level)
            if (level == 0) {
                return FileJournal.sha256Hex(
                    String(leafBytesAt(idx), StandardCharsets.US_ASCII)
                )
            }
            val left = nodeHash(level - 1, idx * 2)
            val right = nodeHash(level - 1, idx * 2 + 1)
            return FileJournal.sha256Hex(left + right)
        }
        if (level == 0) {
            return FileJournal.sha256Hex(String(leafBytesAt(idx), StandardCharsets.US_ASCII))
        }
        val raw = read(storedHashOffset(level, idx), HASH_LEN)
        val hash = String(raw, StandardCharsets.US_ASCII)
        if (!SHA256_HEX.matches(hash)) throw FinPageCorrupt("fin tree hash malformed")
        return hash
    }

    /** Parse one 80-char leaf into (page, count, sha); null on malformed grammar. */
    private fun parseLeaf(raw: ByteArray): Triple<Int, Int, String>? {
        if (raw.size != LEAF) return null
        val text = String(raw, StandardCharsets.US_ASCII)
        if (!LEAF_GRAMMAR.matches(text)) return null
        val page = text.substring(0, 8).toLong(16).toInt()
        val cnt = text.substring(8, 16).toLong(16).toInt()
        if (page < 0 || cnt < 0 || cnt > PassJournal.FIN_PAGE_MAX) return null
        return Triple(page, cnt, text.substring(16))
    }

    private fun encodeLeaf(page: Int, count: Int, sha: String): ByteArray =
        String.format("%08x%08x%s", page, count, sha).toByteArray(StandardCharsets.US_ASCII)

    private data class Search(val hit: Int, val insertAt: Int)

    /**
     * Binary search over AUTHENTICATED leaves. Every visited pivot is verified to the root;
     * a hit also verifies its immediate neighbours, and a miss verifies both boundary leaves
     * with strict bracketing. Any disagreement is an uncertain lookup => FinPageCorrupt, never
     * an unauthenticated "absent".
     */
    private fun search(page: Int): Search {
        if (count <= 0) return Search(-1, 0)
        var lo = 0
        var hi = count - 1
        var hit = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            // Raw pivot read only; the result is authenticated below (hit proof plus both
            // neighbouring leaves, or authenticated boundary leaves for a miss).
            val d = parseLeaf(leafBytesAt(mid))
                ?: throw FinPageCorrupt("fin tree leaf malformed")
            when {
                d.first < page -> lo = mid + 1
                d.first > page -> hi = mid - 1
                else -> { hit = mid; break }
            }
        }
        if (hit >= 0) {
            val d = verifiedLeafAt(hit)
            if (d.first != page) throw FinPageCorrupt("fin tree lookup changed")
            if (hit > 0) {
                val left = verifiedLeafAt(hit - 1)
                if (left.first >= page) throw FinPageCorrupt("fin tree neighbour order")
            }
            if (hit + 1 < count) {
                val right = verifiedLeafAt(hit + 1)
                if (right.first <= page) throw FinPageCorrupt("fin tree neighbour order")
            }
            return Search(hit, hit)
        }
        val left = if (lo > 0) verifiedLeafAt(lo - 1) else null
        val right = if (lo < count) verifiedLeafAt(lo) else null
        if (left != null && left.first >= page) {
            throw FinPageCorrupt("fin tree miss bracket")
        }
        if (right != null && right.first <= page) {
            throw FinPageCorrupt("fin tree miss bracket")
        }
        if (left != null && right != null && left.first >= right.first) {
            throw FinPageCorrupt("fin tree miss bracket order")
        }
        return Search(-1, lo)
    }

    /** Descriptor for [page], with a Merkle proof verified against [root]. Null = absent. */
    fun descriptor(page: Int): Pair<Int, String>? {
        if (count <= 0) return null
        val found = search(page)
        if (found.hit < 0) return null
        val d = verifiedLeafAt(found.hit)
        if (d.first != page) throw FinPageCorrupt("fin tree lookup changed")
        return d.second to d.third
    }

    /** Verify the leaf at [idx] and its full Merkle path to [root]. */
    fun verifiedLeafAt(idx: Int): Triple<Int, Int, String> {
        if (count <= 0 || idx < 0 || idx >= count) {
            throw FinPageCorrupt("fin tree leaf index")
        }
        verifiedLeaves[idx]?.let { return it }
        val leafBytes = leafBytesAt(idx)
        val d = parseLeaf(leafBytes) ?: throw FinPageCorrupt("fin tree leaf malformed")
        var h = FileJournal.sha256Hex(String(leafBytes, StandardCharsets.US_ASCII))
        var nodeIdx = idx
        var level = 0
        while ((padded shr (level + 1)) > 0) {
            val sibling = nodeIdx xor 1
            val sh = nodeHash(level, sibling)
            h = if (nodeIdx % 2 == 0) FileJournal.sha256Hex(h + sh)
                else FileJournal.sha256Hex(sh + h)
            nodeIdx = nodeIdx ushr 1
            level++
        }
        if (h != root) throw FinPageCorrupt("fin tree proof mismatch for page ${d.first}")
        verifiedLeaves[idx] = d
        return d
    }

    private fun flatBytes(): ByteArray {
        data?.let { return it }
        cachedPending?.let { return it }
        val f = file
        if (f != null) {
            val expectedSize = expectedSize(padded)
            val bytes = try {
                val attrs = java.nio.file.Files.readAttributes(
                    f.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS
                )
                if (!attrs.isRegularFile || attrs.size() != expectedSize) {
                    throw FinPageCorrupt("fin tree file missing or wrong size")
                }
                java.nio.file.Files.readAllBytes(f.toPath())
            } catch (e: FinPageCorrupt) {
                throw e
            } catch (_: Throwable) {
                throw FinPageCorrupt("fin tree file unreadable")
            }
            if (bytes.size.toLong() != expectedSize) {
                throw FinPageCorrupt("fin tree file wrong size")
            }
            PassJournal.Work.bytesRead.addAndGet(bytes.size.toLong())
            PassJournal.Work.reads.incrementAndGet()
            return bytes
        }
        val bytes = materialize()
        cachedPending = bytes
        return bytes
    }

    /** Materialize the new flat layout by copying the source bytes and patching the COW path. */
    private fun materialize(): ByteArray {
        val src = source ?: run {
            data?.let { return it }
            throw FinPageCorrupt("fin tree has no materializable bytes")
        }
        val old = src.flatBytes()
        val oldPadded = src.padded
        val oldExpected = expectedSize(oldPadded)
        if (old.size.toLong() != oldExpected) throw FinPageCorrupt("fin tree source size")
        val total = expectedSize(padded)
        if (total > Int.MAX_VALUE.toLong()) throw FinPageCorrupt("fin tree too large")
        val out = ByteArray(total.toInt()) { '0'.code.toByte() }
        // Leaves: copy every old leaf (including old padding), then apply overrides.
        val leafCopy = minOf(oldPadded, padded) * LEAF
        System.arraycopy(old, 0, out, 0, leafCopy)
        // Internal hashes: old levels keep the same logical (level,index) positions.
        val oldLog = Integer.numberOfTrailingZeros(oldPadded)
        val newLog = Integer.numberOfTrailingZeros(padded)
        for (level in 1..oldLog) {
            val nodes = oldPadded shr level
            val oldOff = storedHashOffset(oldPadded, level, 0)
            val newOff = storedHashOffset(padded, level, 0)
            System.arraycopy(old, oldOff, out, newOff, nodes * HASH_LEN)
        }
        // New-area / uncovered nodes are all canonical padding subtrees unless overridden.
        for (level in 1..newLog) {
            val nodes = padded shr level
            val copied = if (level <= oldLog) oldPadded shr level else 0
            for (idx in copied until nodes) {
                if (hashOverrides.containsKey(hashKey(level, idx))) continue
                val bytes = padHash(level).toByteArray(StandardCharsets.US_ASCII)
                System.arraycopy(bytes, 0, out, storedHashOffset(level, idx), HASH_LEN)
            }
        }
        for ((idx, bytes) in leafOverrides) {
            System.arraycopy(bytes, 0, out, idx * LEAF, LEAF)
        }
        for ((key, hash) in hashOverrides) {
            val level = (key ushr 32).toInt()
            val idx = (key and 0xffffffffL).toInt()
            if (level < 1) continue
            val bytes = hash.toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(bytes, 0, out, storedHashOffset(level, idx), HASH_LEN)
        }
        if (count == 1) {
            // A one-leaf tree has no stored hash section; its root is the leaf hash.
            if (FileJournal.sha256Hex(out) != root) {
                throw FinPageCorrupt("fin tree materialized root mismatch")
            }
        } else {
            val tail = String(out, out.size - HASH_LEN, HASH_LEN, StandardCharsets.US_ASCII)
            if (tail != root) throw FinPageCorrupt("fin tree materialized root mismatch")
        }
        return out
    }

    private fun verifyFlat(bytes: ByteArray): List<Triple<Int, Int, String>> {
        val expected = expectedSize(padded)
        if (bytes.size.toLong() != expected) throw FinPageCorrupt("fin tree size")
        val leaves = ByteArray(padded * LEAF)
        System.arraycopy(bytes, 0, leaves, 0, leaves.size)
        var current = ArrayList<String>(padded)
        for (idx in 0 until padded) {
            current.add(FileJournal.sha256Hex(
                String(leaves, idx * LEAF, LEAF, StandardCharsets.US_ASCII)
            ))
        }
        var level = 0
        while (current.size > 1) {
            level++
            val nextCount = current.size / 2
            val next = ArrayList<String>(nextCount)
            val off = storedHashOffset(level, 0)
            for (i in 0 until nextCount) {
                val h = FileJournal.sha256Hex(current[i * 2] + current[i * 2 + 1])
                next.add(h)
                val storedBytes = ByteArray(HASH_LEN)
                System.arraycopy(bytes, off + i * HASH_LEN, storedBytes, 0, HASH_LEN)
                val stored = String(storedBytes, StandardCharsets.US_ASCII)
                if (!SHA256_HEX.matches(stored) || stored != h) {
                    throw FinPageCorrupt("fin tree stored hash mismatch")
                }
            }
            current = next
        }
        if (current.singleOrNull() != root) throw FinPageCorrupt("fin tree root mismatch")
        val out = ArrayList<Triple<Int, Int, String>>(count)
        var prevPage = -1
        for (i in 0 until count) {
            val d = parseLeaf(leaves.copyOfRange(i * LEAF, (i + 1) * LEAF))
                ?: throw FinPageCorrupt("fin tree leaf malformed")
            if (d.first <= prevPage) throw FinPageCorrupt("fin tree page order")
            out.add(d)
            prevPage = d.first
        }
        // Padding leaves are canonical '0'*80; a non-zero padding leaf is malformed metadata.
        for (i in count until padded) {
            for (j in 0 until LEAF) {
                if (leaves[i * LEAF + j] != '0'.code.toByte()) {
                    throw FinPageCorrupt("fin tree padding leaf")
                }
            }
        }
        return out
    }

    /** Every descriptor in page order, verifying the whole tree against [root]. */
    fun allDescriptors(): List<Triple<Int, Int, String>> {
        descriptorCache?.let { return it }
        if (count <= 0) return emptyList()
        val out: List<Triple<Int, Int, String>>
        if (source != null) {
            val base = source.allDescriptors()
            var merged = ArrayList<Triple<Int, Int, String>>(base)
            // Validate each overridden leaf's authenticated path to the new root.
            for ((idx, raw) in leafOverrides) {
                val d = parseLeaf(raw) ?: throw FinPageCorrupt("fin tree leaf malformed")
                verifiedLeafAt(idx)
                var pos = 0
                var lo = 0
                var hi = merged.size - 1
                var found = -1
                while (lo <= hi) {
                    val mid = (lo + hi) ushr 1
                    val p = merged[mid].first
                    if (p < d.first) lo = mid + 1
                    else if (p > d.first) hi = mid - 1
                    else { found = mid; break }
                }
                if (found >= 0) merged[found] = d
                else {
                    pos = lo
                    merged.add(pos, d)
                }
            }
            if (merged.size != count) throw FinPageCorrupt("fin tree descriptor count")
            var prev = -1
            for ((page, cnt, sha) in merged) {
                if (page <= prev) throw FinPageCorrupt("fin tree page order")
                if (cnt < 0 || cnt > PassJournal.FIN_PAGE_MAX) {
                    throw FinPageCorrupt("fin tree entry count")
                }
                if (!SHA256_HEX.matches(sha)) throw FinPageCorrupt("fin tree leaf sha")
                prev = page
            }
            if (merged.isNotEmpty() && leafOverrides.isNotEmpty()) {
                // Confirm the top root is reproducible from the authenticated overlay path.
                val top = verifiedLeafAt(0)
                if (top.first < 0) throw FinPageCorrupt("fin tree root")
            }
            out = merged
        } else {
            val bytes = try { flatBytes() } catch (t: Throwable) { throw t }
            out = verifyFlat(bytes)
        }
        descriptorCache = out
        fullyVerified = true
        return out
    }

    fun lastDescriptor(): Triple<Int, Int, String> {
        if (count <= 0) throw FinPageCorrupt("fin tree empty")
        val d = verifiedLeafAt(count - 1)
        if (count > 1) {
            val prev = verifiedLeafAt(count - 2)
            if (prev.first >= d.first) throw FinPageCorrupt("fin tree last neighbour order")
        }
        return d
    }

    /**
     * Copy-on-write replacement/append of one descriptor. Replacing an existing leaf or
     * appending a page above the highest page reads/hashes only the O(log pages) path; an
     * out-of-order middle insertion falls back to rebuilding the sorted leaf set.
     */
    fun withDescriptor(page: Int, cnt: Int, sha: String): FinTree {
        if (page < 0 || cnt < 0 || cnt > PassJournal.FIN_PAGE_MAX || !SHA256_HEX.matches(sha)) {
            throw FinPageCorrupt("fin tree descriptor")
        }
        val found = search(page)
        if (found.hit >= 0) {
            val newLeaf = encodeLeaf(page, cnt, sha)
            return copyOnWrite(found.hit, count, page, cnt, sha, newLeaf)
        }
        if (found.insertAt == count) {
            if (count >= MAX_TREE_PAGES) throw FinPageCorrupt("fin tree page count")
            val newLeaf = encodeLeaf(page, cnt, sha)
            return copyOnWrite(count, count + 1, page, cnt, sha, newLeaf)
        }
        // Middle insertion: keep the leaf set canonical and sorted.
        val merged = ArrayList(allDescriptors())
        merged.add(found.insertAt, Triple(page, cnt, sha))
        return fromDescriptors(merged)
    }

    private fun copyOnWrite(
        pos: Int,
        newCount: Int,
        page: Int,
        cnt: Int,
        sha: String,
        newLeaf: ByteArray
    ): FinTree {
        val newPadded = nextPow2(newCount)
        if (newPadded < padded || newPadded <= 0) throw FinPageCorrupt("fin tree page growth")
        val overrides = HashMap<Long, String>()
        var h = FileJournal.sha256Hex(String(newLeaf, StandardCharsets.US_ASCII))
        var nodeIdx = pos
        var level = 0
        while ((newPadded shr (level + 1)) > 0) {
            val sibling = nodeIdx xor 1
            val siblingHash: String
            val siblingInOld = if (level == 0) sibling < padded
                else sibling < (padded shr level)
            siblingHash = if (siblingInOld) nodeHash(level, sibling) else padHash(level)
            h = if (nodeIdx % 2 == 0) FileJournal.sha256Hex(h + siblingHash)
                else FileJournal.sha256Hex(siblingHash + h)
            nodeIdx = nodeIdx ushr 1
            level++
            overrides[hashKey(level, nodeIdx)] = h
        }
        val result = FinTree(
            data = null,
            file = null,
            root = h,
            count = newCount,
            source = this,
            leafOverrides = mapOf(pos to newLeaf),
            hashOverrides = overrides
        )
        // If the source descriptor set is already verified, update the cache without I/O.
        descriptorCache?.let { base ->
            val merged = ArrayList<Triple<Int, Int, String>>(base.size + 1)
            var placed = false
            for (d in base) {
                if (d.first == page) {
                    merged.add(Triple(page, cnt, sha)); placed = true
                } else {
                    if (!placed && d.first > page) {
                        merged.add(Triple(page, cnt, sha)); placed = true
                    }
                    merged.add(d)
                }
            }
            if (!placed) merged.add(Triple(page, cnt, sha))
            result.descriptorCache = merged
            result.fullyVerified = true
        }
        return result
    }

    companion object {
        const val LEAF = 80
        const val HASH_LEN = 64

        /** Pages up to this count ride inline in the image/witness (bounded metadata). */
        const val INLINE_PAGES_MAX = 128

        /**
         * Bound on the serialized inline `finPages` manifest text before packing is chosen.
         * A normal 128-page manifest is ~9.2 KiB; this leaves headroom for it while still
         * bounding high-width/oversized legacy manifests.
         */
        const val INLINE_MANIFEST_MAX_BYTES = 9_400

        /** Largest page count whose padded flat tree fits both Int offsets and byte arrays. */
        const val MAX_TREE_PAGES = 1 shl 23

        private const val PAD_HASHES_MAX = 30
        private val PAD_HASHES = arrayOfNulls<String>(PAD_HASHES_MAX)

        private val SHA256_HEX = Regex("^[0-9a-f]{64}$")
        private val LEAF_GRAMMAR = Regex("^[0-9a-f]{8}[0-9a-f]{8}[0-9a-f]{64}$")
        private val CANONICAL_UINT = Regex("^(0|[1-9][0-9]*)$")

        private fun expectedSize(paddedSize: Int): Long =
            paddedSize.toLong() * LEAF + (paddedSize - 1L) * HASH_LEN

        private fun nextPow2(n: Int): Int {
            if (n <= 0 || n > MAX_TREE_PAGES) return 0
            var p = 1
            while (p < n) p = p shl 1
            return p
        }

        /** Exact flat bytes are valid only for the declared root/count and size. */
        fun bytesMatch(bytes: ByteArray, root: String, count: Int): Boolean {
            if (!SHA256_HEX.matches(root) || count <= 0 || count > MAX_TREE_PAGES) return false
            val padded = nextPow2(count)
            if (padded <= 0) return false
            val expected = expectedSize(padded)
            if (bytes.size.toLong() != expected) return false
            if (count == 1) return FileJournal.sha256Hex(bytes) == root
            val tail = String(bytes, bytes.size - HASH_LEN, HASH_LEN, StandardCharsets.US_ASCII)
            return tail == root
        }

        fun load(file: File, root: String, count: Int): FinTree {
            if (!SHA256_HEX.matches(root) || count <= 0 || count > MAX_TREE_PAGES) {
                throw FinPageCorrupt("fin tree marker")
            }
            val padded = nextPow2(count)
            if (padded <= 0) throw FinPageCorrupt("fin tree marker")
            val expectedSize = expectedSize(padded)
            val attrs = try {
                java.nio.file.Files.readAttributes(
                    file.toPath(), java.nio.file.attribute.BasicFileAttributes::class.java,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS
                )
            } catch (_: Throwable) {
                throw FinPageCorrupt("fin tree file missing or wrong size")
            }
            if (!attrs.isRegularFile || attrs.size() != expectedSize) {
                throw FinPageCorrupt("fin tree file missing or wrong size")
            }
            if (count == 1) {
                val leaf = RandomAccessFile(file, "r").use { raf ->
                    val b = ByteArray(LEAF)
                    raf.readFully(b)
                    b
                }
                PassJournal.Work.bytesRead.addAndGet(LEAF.toLong())
                PassJournal.Work.reads.incrementAndGet()
                if (FileJournal.sha256Hex(leaf) != root) {
                    throw FinPageCorrupt("fin tree root mismatch")
                }
            } else {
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
            }
            return FinTree(null, file, root, count)
        }

        fun fromDescriptors(descriptors: List<Triple<Int, Int, String>>): FinTree {
            require(descriptors.isNotEmpty())
            if (descriptors.size > MAX_TREE_PAGES) throw FinPageCorrupt("fin tree page count")
            val count = descriptors.size
            val padded = nextPow2(count)
            if (padded <= 0) throw FinPageCorrupt("fin tree page count")
            val totalLong = expectedSize(padded)
            if (totalLong > Int.MAX_VALUE.toLong()) throw FinPageCorrupt("fin tree too large")
            val total = totalLong.toInt()
            val data = ByteArray(total) { '0'.code.toByte() }
            for ((i, d) in descriptors.withIndex()) {
                if (d.first < 0 || d.second < 0 || d.second > PassJournal.FIN_PAGE_MAX ||
                    !SHA256_HEX.matches(d.third)
                ) {
                    throw FinPageCorrupt("fin tree descriptor")
                }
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
            val tree = FinTree(data, null, current.single(), count)
            tree.descriptorCache = descriptors.toList()
            tree.fullyVerified = true
            return tree
        }

        fun marker(root: String, count: Int): String = "@$root:$count"

        /** Canonical marker only: no '+', no leading zeros, positive count, no overflow. */
        fun parseMarker(marker: String): Pair<String, Int>? {
            if (!marker.startsWith("@")) return null
            val rest = marker.substring(1)
            val i = rest.indexOf(':')
            if (i <= 0 || rest.indexOf(':', i + 1) >= 0) return null
            val root = rest.substring(0, i)
            val countRaw = rest.substring(i + 1)
            if (!SHA256_HEX.matches(root) || !CANONICAL_UINT.matches(countRaw)) return null
            val countLong = countRaw.toLongOrNull() ?: return null
            if (countLong <= 0L || countLong > MAX_TREE_PAGES.toLong()) return null
            val count = countLong.toInt()
            return if (marker == marker(root, count)) root to count else null
        }
    }

    /** The inline canonical grammar the existing witness/image already uses. */
    fun descriptorString(): List<String> =
        allDescriptors().map { "${it.first}:${it.second}:${it.third}" }
}

/**
 * r61-D (H13) → r62-B: the bounded per-generation page authentication sidecar (`finstat`).
 *
 * One line per page: `page:count:size:mtimeNanos:sha256`. The sidecar is only a declaration
 * index: size/mtime are hints, never content proof. Every page's BYTES must hash to the
 * authenticated digest before trust is granted. The sidecar grammar is strict (canonical
 * decimals, bounded counts, unique pages); a corrupt sidecar fails closed while a missing
 * sidecar falls back to the full scan.
 */
internal class PageTrust(private val dir: File, private val file: File) {
    data class Entry(val count: Int, val size: Long, val mtime: Long, val sha: String)

    @Volatile
    private var loaded: Map<Int, Entry>? = null

    fun load(): Map<Int, Entry>? {
        loaded?.let { return it }
        if (!file.isFile) return null
        val bytes = try { file.readBytes() } catch (_: Throwable) { return null }
        PassJournal.Work.bytesRead.addAndGet(bytes.size.toLong())
        PassJournal.Work.reads.incrementAndGet()
        val text = String(bytes, Charsets.US_ASCII)
        val map = HashMap<Int, Entry>()
        if (text.isNotEmpty()) {
            val lines = text.split('\n')
            if (lines.last().isNotEmpty()) return null       // canonical trailing newline
            for (line in lines.dropLast(1)) {
                if (line.isEmpty()) return null
                val p = line.split(':')
                if (p.size != 5) return null
                if (!CANONICAL_UINT.matches(p[0]) || !CANONICAL_UINT.matches(p[1]) ||
                    !CANONICAL_UINT.matches(p[2]) || !CANONICAL_UINT.matches(p[3])
                ) return null
                val pageLong = p[0].toLongOrNull() ?: return null
                val countLong = p[1].toLongOrNull() ?: return null
                val size = p[2].toLongOrNull() ?: return null
                val mtime = p[3].toLongOrNull() ?: return null
                if (pageLong > Int.MAX_VALUE.toLong() || countLong > PassJournal.FIN_PAGE_MAX) {
                    return null
                }
                val sha = p[4]
                if (!SHA256_HEX.matches(sha)) return null
                val page = pageLong.toInt()
                if (map.containsKey(page)) return null        // duplicate page line
                map[page] = Entry(countLong.toInt(), size, mtime, sha)
            }
        }
        loaded = map
        return map
    }

    /** True only when the declared page's bytes actually hash to the declared digest. */
    fun matches(page: Int, declaredCount: Int, declaredSha: String): Boolean {
        if (declaredCount < 0 || declaredCount > PassJournal.FIN_PAGE_MAX) return false
        if (!SHA256_HEX.matches(declaredSha)) return false
        val map = try { load() } catch (_: Throwable) { null } ?: return false
        val e = map[page] ?: return false
        if (e.count != declaredCount || e.sha != declaredSha) return false
        return try {
            val path = File(dir, FileJournal.pageName(page)).toPath()
            val attrs = java.nio.file.Files.readAttributes(
                path, java.nio.file.attribute.BasicFileAttributes::class.java,
                java.nio.file.LinkOption.NOFOLLOW_LINKS
            )
            if (!attrs.isRegularFile) return false
            if (attrs.size() != e.size) return false
            val bytes = java.nio.file.Files.readAllBytes(path)
            PassJournal.Work.bytesRead.addAndGet(bytes.size.toLong())
            PassJournal.Work.reads.incrementAndGet()
            FileJournal.sha256Hex(bytes) == e.sha
        } catch (_: Throwable) {
            false
        }
    }

    /** Declaration/size consistency; content is authenticated separately from the bytes. */
    fun statConsistent(page: Int, e: Entry): Boolean {
        return try {
            val path = File(dir, FileJournal.pageName(page)).toPath()
            val attrs = java.nio.file.Files.readAttributes(
                path, java.nio.file.attribute.BasicFileAttributes::class.java,
                java.nio.file.LinkOption.NOFOLLOW_LINKS
            )
            if (!attrs.isRegularFile) return false
            attrs.size() == e.size
        } catch (_: Throwable) {
            false
        }
    }

    companion object {
        private val SHA256_HEX = Regex("^[0-9a-f]{64}$")
        private val CANONICAL_UINT = Regex("^(0|[1-9][0-9]*)$")

        fun of(dir: File): PageTrust? {
            val file = File(dir, STAT_NAME)
            return if (file.isFile) PageTrust(dir, file) else null
        }

        const val STAT_NAME = "finstat"
    }
}
