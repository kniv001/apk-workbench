package io.github.kniv001.apkworkbench.core.apk

import io.github.kniv001.apkworkbench.core.workspace.*
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32
import kotlin.concurrent.withLock

internal data class ApkStats(
    val archiveBytes: Long, val inflatedBytes: Long, val temporaryBytes: Long,
    val mappedBytes: Long, val reusedBytes: Long, val mappings: Long, val fallbacks: Long, val evictions: Long,
)

/** The workspace owns the root. APK paths never become paths on the host filesystem. */
internal class ApkSource private constructor(
    override val key: String,
    private val open: () -> ApkHandle,
    private val cache: File,
    private val scratch: File,
    private val directory: ApkDirectory,
    private val reads: AtomicLong,
    cancelled: () -> Boolean,
) : IndexedSource {
    internal val dependencyCache get() = dependencyCache(cache)
    private val folders = HashMap<String, MutableList<Child>>()
    private val contents = HashMap<String, ApkEntry>()
    private val temporary = scratchFiles()
    private val lock = ReentrantLock()
    private val epoch = AtomicLong()
    private val inflated = AtomicLong()
    private val meter = PageMeter()
    private var directStored = false
    private val pages = LinkedHashMap<ApkEntry, EntryPages>(4, 0.75f, true)
    private val invalid = HashSet<String>()
    private var checked: ApkEntry? = null
    private var through = 0L
    private val crc = CRC32()

    init {
        folders[""] = mutableListOf(Child("apk", "apk", true), Child("tmp", "tmp", true))
        folders["apk"] = mutableListOf()
        folders["tmp"] = temporary.toMutableList()
        val revision = "${directory.revision}:${directory.stamp}:${directory.length}"
        for (entry in directory.entries) {
            stopIf(cancelled)
            val path = "apk/" + entry.path.removeSuffix("/")
            var parent = "apk"
            val parts = entry.path.removeSuffix("/").split('/')
            for ((i, name) in parts.withIndex()) {
                val child = "$parent/$name"
                if (i == parts.lastIndex && !entry.path.endsWith('/')) {
                    checkApk(child !in folders && child !in contents, Problem.APK_DUPLICATE)
                    contents[path] = entry
                    folders.getValue(parent).add(Child(name, path, false, entry.size, revision))
                } else {
                    checkApk(child !in contents, Problem.APK_DUPLICATE)
                    if (child !in folders) {
                        checkApk(folders.size + contents.size < LIMITS.maxEntries, Problem.LIMIT)
                        folders.getValue(parent).add(Child(name, child, true))
                        folders[child] = mutableListOf()
                    }
                }
                parent = child
            }
        }
    }

    // The application may provide private, flat staging files. No external directory is implied.
    private fun scratchFiles(): List<Child> {
        if (!scratch.exists()) return emptyList()
        val files = mutableListOf<Child>()
        DirectorySource(scratch.toPath()).children(null) {
            checkApk(!it.directory && files.size < 256, Problem.LIMIT)
            files.add(it.copy(key = "tmp/" + it.key))
        }
        return files.sortedBy { it.name }
    }

    private fun reader(handle: ApkHandle) =
        ArchiveReader(handle) { reads.addAndGet(it.toLong()) }.also {
            checkApk(directory.matches(it), Problem.CHANGED)
        }

    override fun checkAccess() {
        open().use { reader(it) }
        checkApk(temporary == scratchFiles(), Problem.CHANGED)
    }

    override fun children(parent: String?, visit: (Child) -> Unit) {
        folders.getValue(parent.orEmpty()).forEach(visit)
    }

    override fun canReadAhead(child: Child, offset: Long) =
        offset < DeflateCursor.MAX_PREFIX || contents[child.key]?.method != 8

    override fun readFresh(child: Child, count: Int) = lock.withLock {
        // A draft must not reuse a previously inflated prefix, even for a backward seek.
        contents[child.key]?.let { remove(it) }
        readRange(child, 0, count) { false }
    }

    override fun readRange(child: Child, offset: Long, count: Int, cancelled: () -> Boolean): ByteArray {
        val generation = epoch.get()
        return lock.withLock {
            val stopped = { cancelled() || epoch.get() != generation }
            try {
                stopIf(stopped)
                if (child.key.startsWith("tmp/")) {
                    val local = child.copy(key = child.key.removePrefix("tmp/"))
                    val bytes = ByteArray(count)
                    DirectorySource(scratch.toPath()).openAt(local, offset).use {
                        java.io.DataInputStream(it).readFully(bytes)
                    }
                    return@withLock bytes
                }
                val entry = contents[child.key] ?: throw WorkspaceException(Problem.UNSAFE)
                checkApk(child.key !in invalid, Problem.APK_ENTRY)
                checkApk(offset >= 0 && count in 0..BLOCK_BYTES && offset <= entry.size - count, Problem.RANGE)
                open().use { handle ->
                    val reader = reader(handle)
                    val dex = entry.size in (512L * 1024 + 1)..DeflateCursor.MAX_PREFIX &&
                        entry.path.endsWith(".dex", ignoreCase = true)
                    val aligned = offset % BLOCK_BYTES == 0L && count.toLong() == minOf(entry.size - offset, BLOCK_BYTES.toLong())
                    fun direct() = reader.read(directory.payload(entry, reader, stopped) + offset, count, stopped)
                    if (entry.method == 8) checkApk(offset + count <= DeflateCursor.MAX_PREFIX, Problem.APK_PREFIX)
                    val bytes = if (entry.method == 8 && offset == 0L && count > 0 && count.toLong() == entry.size &&
                        entry.path.endsWith(".xml", ignoreCase = true) && entry !in pages) {
                        // The caller already requested the entire XML within one 64 KiB workspace block.
                        val start = directory.payload(entry, reader, stopped)
                        DeflateCursor(entry, start).use { it.whole(reader, stopped) }.also {
                            inflated.addAndGet(it.size.toLong())
                        }
                    } else if (entry.method == 0 && (!dex || !aligned || directStored)) {
                        direct()
                    } else try {
                        val page = cached(entry, reader, stopped, dex)
                        reserve(entry, page.growth(offset, count))
                        page.read(reader, offset, count, stopped) { inflated.addAndGet(it.toLong()) }
                    } catch (error: IOException) {
                        if (entry.method != 0) throw error
                        // A full cache volume must not disable ordinary positional ZIP reads.
                        remove(entry)
                        directStored = true
                        meter.fallbacks++
                        direct()
                    }
                    stopIf(stopped)
                    if (entry.method == 0) {
                        // Only claim an entry CRC check after a contiguous read from byte zero.
                        if (offset == 0L) {
                            checked = entry
                            through = 0
                            crc.reset()
                        }
                        if (checked == entry && through == offset) {
                            crc.update(bytes)
                            through += count
                            if (through == entry.size) checkApk(crc.value == entry.crc, Problem.APK_ENTRY)
                        }
                    }
                    bytes
                }
            } catch (error: WorkspaceException) {
                if (error.problem == Problem.APK_ENTRY) invalid.add(child.key)
                contents[child.key]?.let { remove(it) }
                throw error
            } catch (error: IOException) {
                contents[child.key]?.let { remove(it) }
                throw error
            } finally {
                if (epoch.get() != generation) discard()
            }
        }
    }

    // A strict validation (including one done at commit) can serve later read-only
    // queries on this mount. Never use a cached hash for editing, copying or export.
    private data class Proof(val epoch: Long, val sha: String)
    @Volatile private var proof: Proof? = null

    internal fun graphFingerprint(cancelled: () -> Boolean): String {
        stopIf(cancelled)
        val known = proof
        if (known != null && known.epoch == epoch.get()) {
            open().use { handle ->
                reader(handle) // reopen the grant and check identity, size and both timestamps
                if (handle.precise && known.epoch == epoch.get()) return known.sha
            }
        }
        return fingerprint(cancelled = cancelled)
    }

    internal fun fingerprint(
        output: java.io.OutputStream? = null, cancelled: () -> Boolean = { false },
    ): String {
        checkApk(directory.length <= 128L * 1024 * 1024, Problem.LIMIT)
        val hash = java.security.MessageDigest.getInstance("SHA-256")
        val generation = epoch.get()
        val precise = open().use { handle ->
            val input = reader(handle)
            var at = 0L
            val buffer = ByteArray(65536)
            while (at < directory.length) {
                val count = minOf(buffer.size.toLong(), directory.length - at).toInt()
                input.readInto(at, buffer, count, cancelled)
                hash.update(buffer, 0, count)
                output?.write(buffer, 0, count)
                at += count
            }
            handle.precise
        }
        checkAccess()
        stopIf(cancelled)
        val sha = hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        if (precise && generation == epoch.get()) proof = Proof(generation, sha)
        return sha
    }

    /** A bounded private copy for a resource transaction. Never derive a host path from the archive. */
    internal fun <T> withArchive(block: (File, String) -> T): T {
        checkApk(directory.length <= 128L * 1024 * 1024, Problem.LIMIT)
        val file = File.createTempFile("resource-", ".apk", cache)
        try {
            val sha = file.outputStream().buffered().use { fingerprint(it) }
            ApkHandle(file.inputStream(), "").use {
                val input = ArchiveReader(it) {}
                val copy = ApkDirectory.parse(input) { false }
                checkApk(copy.revision == directory.revision, Problem.CHANGED)
                checkApk(copy.entries.sumOf { row -> row.size } <= 256L * 1024 * 1024, Problem.LIMIT)
                copy.entries.forEach { row -> copy.payload(row, input) { false } }
            }
            checkAccess()
            return block(file, sha)
        } finally {
            file.delete()
        }
    }

    fun stats() = lock.withLock {
        ApkStats(reads.get(), inflated.get(), pages.values.sumOf { it.bytes }, meter.mappedBytes,
            meter.reusedBytes, meter.mappings, meter.fallbacks, meter.evictions)
    }

    private fun cached(entry: ApkEntry, reader: ArchiveReader, stopped: () -> Boolean, dex: Boolean): EntryPages {
        pages[entry]?.let { return it }
        val start = directory.payload(entry, reader, stopped)
        // Keep one ordinary cursor alongside up to three DEX entries, all sharing the disk cap.
        val group = pages.values.filter { it.dex == dex }
        val limit = if (dex) 3 else 1
        if (group.size >= limit) remove(group.first().entry, evict = true)
        return EntryPages(entry, start, cache, dex, meter).also { pages[entry] = it }
    }

    private fun reserve(entry: ApkEntry, growth: Long) {
        checkApk(growth <= DeflateCursor.MAX_PREFIX, Problem.APK_PREFIX)
        while (pages.values.sumOf { it.bytes } + growth > DeflateCursor.MAX_PREFIX) {
            val victim = pages.keys.firstOrNull { it != entry } ?: throw WorkspaceException(Problem.APK_PREFIX)
            remove(victim, evict = true)
        }
    }

    private fun remove(entry: ApkEntry, evict: Boolean = false) {
        val old = pages.remove(entry) ?: return
        if (evict) meter.evictions++
        try { old.close() } catch (_: IOException) { /* Already unlinked. */ }
    }

    private fun discard() {
        pages.keys.toList().forEach { remove(it) }
        checked = null
        directStored = false
    }

    override fun trim() {
        epoch.incrementAndGet()
        proof = null
        if (lock.tryLock()) {
            try { discard() } finally { lock.unlock() }
        }
    }

    companion object {
        fun dependencyCache(cache: File) = File(cache, "dependency-index.db")
        val LIMITS = Limits(maxEntries = 49152, maxDepth = 33)
        fun mount(
            key: String, open: () -> ApkHandle, cache: File, projectId: String, cancelled: () -> Boolean,
        ): ApkSource {
            stopIf(cancelled)
            checkApk(projectId.matches(Regex("[a-zA-Z0-9_-]+")), Problem.UNSAFE)
            val reads = AtomicLong()
            val directory = open().use { handle ->
                val reader = ArchiveReader(handle) { reads.addAndGet(it.toLong()) }
                ApkDirectory.parse(reader, cancelled)
            }
            return ApkSource(key, open, cache, File(cache, "workspaces/$projectId/tmp"), directory, reads, cancelled)
        }
    }
}
