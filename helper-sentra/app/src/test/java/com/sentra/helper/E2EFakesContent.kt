package android.content

import android.content.pm.PackageManager

/** Bare resolver token; the Settings shadow ignores it. */
class ContentResolver

/** In-memory SharedPreferences (real interface) standing in for 'sentra_guard' storage. */
class FakePrefs : android.content.SharedPreferences {
    val data = LinkedHashMap<String, Any>()
    /**
     * r57-A (D1): the DURABLE image — only successful commits land here. `data` is the live
     * memory image (in memoryFirst mode it runs ahead of disk after a rejected commit); a cold
     * restart restores from [disk], so "an unrelated writer flushed my rejected memory" is
     * observable instead of assumed.
     */
    val disk = LinkedHashMap<String, Any>()
    var failWrites = false
    /** Keys whose presence in a staged commit makes that commit fail (storage dies per record). */
    var failWriteForKeys: Set<String> = emptySet()
    /**
     * Real platform semantics: puts land in MEMORY immediately and `commit()` only reports
     * whether DISK took them — so a rejected commit leaves the new values readable. The
     * default (false) is the older atomic double, where a rejection rolls memory back too.
     */
    var memoryFirst = false
    /** One-shot read fault on the first read AFTER any successful commit (lost read-back). */
    var failReadAfterCommitOnce = false
    /** Every commit after this many successful ones fails (start ok, finish rejected). */
    var failWritesFromWrite = Int.MAX_VALUE
    /** The read-back after a commit from this write index on is lost. */
    var failReadFromWrite = Int.MAX_VALUE
    /** Number of durable write operations (commit/apply) that actually landed. */
    var writes = 0
    /** Key whose every read throws (persistent storage fault). */
    var failReadsForKey: String? = null
    /** One-shot read fault on the NEXT read, whatever the key. */
    var failNextReadOnce = false
    /** Every read that reached storage (guard included) — "the read really happened" is assertable. */
    var reads = 0
    /**
     * r61-C (H9): asymmetric read fixtures. From the Nth per-key read on, contains() reports
     * absent (a changed second lookup) / any getter fails (a lost second read).
     */
    var containsAbsentFromCall: Map<String, Int> = emptyMap()
    var failReadFromCall: Map<String, Int> = emptyMap()
    private val readCallCounts = HashMap<String, Int>()
    private val containsCallCounts = HashMap<String, Int>()
    /**
     * Starting at this attempted-commit INDEX, every SECOND commit attempt fails (odd
     * offsets): the claim/acknowledgement alternation, so a durable claim can never be
     * confirmed. Counts ATTEMPTS — a rejected commit still burns its slot, exactly like
     * failing storage keeps its rhythm.
     */
    var failAlternateWritesFrom = Int.MAX_VALUE
    private var commitAttempts = 0

    private fun guardRead(key: String) {
        reads++
        val n = (readCallCounts[key] ?: 0) + 1
        readCallCounts[key] = n
        if (failNextReadOnce) {
            failNextReadOnce = false
            throw IllegalStateException("storage read failed")
        }
        if (key == failReadsForKey) throw IllegalStateException("storage read failed")
        val failFrom = failReadFromCall[key]
        if (failFrom != null && n >= failFrom) throw IllegalStateException("storage read failed")
    }

    private fun writable(): android.content.SharedPreferences.Editor =
        if (failWrites) throw IllegalStateException("storage unavailable") else Editor()

    override fun getAll(): MutableMap<String, *> {
        reads++
        if (failNextReadOnce) {
            failNextReadOnce = false
            throw IllegalStateException("storage read failed")
        }
        val out = LinkedHashMap<String, Any>()
        val broken = failReadsForKey
        for ((k, v) in data) {
            // A persistent per-key fault is an UNREADABLE raw value for that key only.
            out[k] = if (k == broken) Any() else v
        }
        if (broken != null && broken !in out) out[broken] = Any()
        return out
    }
    override fun getString(key: String, def: String?): String? {
        guardRead(key)
        val stored = data[key] ?: return def
        return stored as? String ?: throw ClassCastException("wrong type for $key")
    }
    override fun getStringSet(key: String, def: MutableSet<String>?): MutableSet<String>? = def
    override fun getInt(key: String, def: Int): Int {
        guardRead(key)
        val stored = data[key] ?: return def
        return stored as? Int ?: throw ClassCastException("wrong type for $key")
    }
    override fun getLong(key: String, def: Long): Long {
        guardRead(key)
        val stored = data[key] ?: return def
        return stored as? Long ?: throw ClassCastException("wrong type for $key")
    }
    override fun getFloat(key: String, def: Float): Float = (data[key] as? Float) ?: def
    override fun getBoolean(key: String, def: Boolean): Boolean {
        guardRead(key)
        val stored = data[key] ?: return def
        return stored as? Boolean ?: throw ClassCastException("wrong type for $key")
    }
    override fun contains(key: String): Boolean {
        guardRead(key)
        val n = (containsCallCounts[key] ?: 0) + 1
        containsCallCounts[key] = n
        val absentFrom = containsAbsentFromCall[key]
        if (absentFrom != null && n >= absentFrom) return false
        return data.containsKey(key)
    }
    override fun edit(): android.content.SharedPreferences.Editor = writable()
    override fun registerOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: android.content.SharedPreferences.OnSharedPreferenceChangeListener?) {}

    inner class Editor : android.content.SharedPreferences.Editor {
        val ops = LinkedHashMap<String, Any>()
        /** Keys removed in this transaction, applied after [ops] so a remove wins. */
        val removed = LinkedHashSet<String>()
        override fun putString(k: String, v: String?) = apply {
            if (v != null) { ops[k] = v; if (memoryFirst) data[k] = v }
        }
        override fun putStringSet(k: String, v: MutableSet<String>?) = apply {
            if (v != null) { ops[k] = v; if (memoryFirst) data[k] = v }
        }
        override fun putInt(k: String, v: Int) = apply { ops[k] = v; if (memoryFirst) data[k] = v }
        override fun putLong(k: String, v: Long) = apply { ops[k] = v; if (memoryFirst) data[k] = v }
        override fun putFloat(k: String, v: Float) = apply { ops[k] = v; if (memoryFirst) data[k] = v }
        override fun putBoolean(k: String, v: Boolean) = apply { ops[k] = v; if (memoryFirst) data[k] = v }
        override fun remove(k: String) = apply {
            removed.add(k); ops.remove(k); if (memoryFirst) data.remove(k)
        }
        override fun clear() = apply { ops.clear() }
        override fun commit(): Boolean {
            commitAttempts++
            if (failsNow()) return false
            applyStaged(); return true
        }
        override fun apply() { commitAttempts++; if (!failsNow()) applyStaged() }
        private fun failsNow() = failWrites || writes + 1 > failWritesFromWrite ||
            ops.keys.any { it in failWriteForKeys } ||
            (commitAttempts > failAlternateWritesFrom &&
                (commitAttempts - failAlternateWritesFrom) % 2 == 1)
        private fun applyStaged() {
            // In memory-first mode the values are already in memory; only disk lags.
            if (!memoryFirst) data.putAll(ops)
            removed.forEach { if (!memoryFirst) data.remove(it) }
            // r57-A (D1): real platform semantics — a successful commit rewrites the WHOLE file
            // from memory, so whatever any writer staged in memory becomes durable with the
            // NEXT successful commit of that store (the flush vector the journal must not share).
            disk.clear()
            disk.putAll(data)
            writes++
            if (failReadAfterCommitOnce) {
                failReadAfterCommitOnce = false
                failNextReadOnce = true
            } else if (writes >= failReadFromWrite) {
                failNextReadOnce = true
            }
        }
    }

    /** r57-A (D1): a cold store restored from the durable image — process memory is gone. */
    fun coldImage(): FakePrefs {
        val p = FakePrefs()
        p.data.putAll(disk)
        p.disk.putAll(disk)
        return p
    }
}

class Intent {
    /** r60-B (G12): the tap destination is inspectable (settings action vs. activity class). */
    var action: String? = null
    var targetClass: Class<*>? = null
    constructor()
    constructor(pkgContext: Context?, cls: Class<*>) { targetClass = cls }
    constructor(action: String) { this.action = action }
    fun putExtra(name: String, value: String?): Intent = this
    fun addFlags(flags: Int): Intent = this
    companion object { const val FLAG_ACTIVITY_NEW_TASK = 0x10000000 }
}

/** Shadow of android.content.Context exposing only what the pass pipeline touches. */
open class Context(
    private val store: FakePrefs = FakePrefs(),
    /** r57-A (D1): pre-seeded per-file stores (used by [coldRestart]). */
    private val seededFiles: Map<String, FakePrefs>? = null,
    /**
     * r58-A: the app-private FILES area for the real journal store. Defaults to a directory
     * bound to the STORE IMAGE (a second `Context(other.prefs)` is a second process on the
     * same durable storage, so it shares the journal directory; a cold restart restores from
     * the same directory too).
     */
    explicitFilesDir: java.io.File? = null
) {
    open val applicationContext: Context get() = this
    open val packageName = "com.sentra.helper.e2e"
    open val contentResolver = ContentResolver()
    /** The 'sentra_guard' store every legacy reader/writer shares. */
    val prefs = store
    /** r57-A (D1): the journal's ISOLATED store — unrelated writers cannot touch it. */
    val journal: FakePrefs
        get() = getSharedPreferences(com.sentra.helper.PassJournal.JOURNAL_FILE, MODE_PRIVATE) as FakePrefs

    /** r58-A: the private files area the transactional journal store lives under. */
    open val filesDir: java.io.File = explicitFilesDir ?: companionDirs.getOrCreate(store)

    private val files = Context.filesFor(store).also { seededFiles?.forEach { (name, p) -> it.putIfAbsent(name, p) } }

    open val packageManager = PackageManager()
    val dpm = android.app.admin.DevicePolicyManagerShadow()

    /** Explicit allow-list; empty means "everything not explicitly denied is granted". */
    var grantedPermissions: Set<String> = emptySet()

    /** Permission names reported DENIED by [checkSelfPermission] (these win over the allow-list). */
    var deniedPermissions: Set<String> = emptySet()

    /** Notification service (null = the platform has none, as on a dead ROM). */
    var notifications: android.app.NotificationManager? = null
    /** The notification service lookup throws (unreadable notification state). */
    var notificationServiceThrows = false

    /** Set to simulate the DPM service being unavailable (getSystemService throws). */
    var dpmLookupThrows = false

    open fun checkSelfPermission(permission: String): Int = when {
        permission in deniedPermissions -> -1
        grantedPermissions.isNotEmpty() -> if (permission in grantedPermissions) 0 else -1
        else -> 0
    }

    open fun getSystemService(name: String): Any? {
        if (name == "device_policy") {
            if (dpmLookupThrows) throw IllegalStateException("simulated DPM lookup failure")
            return dpm
        }
        if (name == "notification") {
            if (notificationServiceThrows) throw IllegalStateException("notification service unavailable")
            return notifications
        }
        return null // connectivity / power / accessibility: absent in tests
    }

    open fun getSystemService(serviceClass: Class<*>): Any? = when (serviceClass) {
        android.app.admin.DevicePolicyManager::class.java -> getSystemService("device_policy")
        android.app.NotificationManager::class.java -> getSystemService("notification")
        else -> null
    }

    open fun startActivity(intent: Intent) {}
    open fun getSharedPreferences(file: String, mode: Int): android.content.SharedPreferences =
        synchronized(files) { files.getOrPut(file) { FakePrefs() } }
    open fun startService(intent: Intent): Any? = null
    open fun registerReceiver(receiver: Any?, filter: Any?): Any? = null
    open fun getResources(): Any = Any()

    /**
     * r57-A (D1): a COLD restart — every store is replaced by a fresh instance restored from
     * the durable disk image, so values that only ever existed in memory disappear exactly
     * like they would when the process dies. The journal DIRECTORY survives a restart (the
     * durable file store does too), so the same directory is handed on explicitly.
     */
    fun coldRestart(): Context {
        val images = synchronized(files) { files.mapValues { it.value.coldImage() } }
        val cold = Context(images[GUARD_FILE]!!, null, filesDir)
        synchronized(cold.files) { images.forEach { (name, p) -> cold.files.putIfAbsent(name, p) } }
        return cold
    }

    companion object {
        const val MODE_PRIVATE = 0
        const val GUARD_FILE = "sentra_guard"

        /**
         * r57-A (D1/D9): the per-file stores belong to the STORE IMAGE, not to the Context —
         * `Context(other.prefs)` is a second process on the SAME image, so it must share every
         * file of that image (the journal store included), while each fresh image gets its own.
         */
        private val filesByStore = java.util.WeakHashMap<FakePrefs, LinkedHashMap<String, FakePrefs>>()

        private fun filesFor(store: FakePrefs): LinkedHashMap<String, FakePrefs> =
            synchronized(filesByStore) {
                filesByStore.getOrPut(store) {
                    LinkedHashMap<String, FakePrefs>().apply { put(GUARD_FILE, store) }
                }
            }

        /**
         * r58-A: the journal DIRECTORY likewise belongs to the store image (one durable volume
         * per image), created lazily under a per-JVM temp root.
         */
        private class JournalDirs {
            val dirs = java.util.WeakHashMap<FakePrefs, java.io.File>()
            fun getOrCreate(store: FakePrefs): java.io.File = synchronized(dirs) {
                dirs.getOrPut(store) {
                    java.io.File(
                        java.nio.file.Files.createTempDirectory("sentra-journal-test").toFile(),
                        "files"
                    ).apply { mkdirs() }
                }
            }
        }

        private val companionDirs = JournalDirs()
    }
}
