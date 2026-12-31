package io.github.kniv001.apkworkbench.core.workspace

import io.github.kniv001.apkworkbench.core.project.Project
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.DirectoryIteratorException
import java.nio.file.NoSuchFileException
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

enum class Problem {
    CLOSED, REVOKED, CHANGED, LIMIT, RANGE, CANCELLED, UNSAFE, UNAVAILABLE, NOT_SEEKABLE, STORAGE,
    APK_DIRECTORY, NOT_APK, APK_DUPLICATE, APK_ENTRY, APK_METHOD, APK_PREFIX,
}

class WorkspaceException(val problem: Problem, cause: Throwable? = null) : Exception(problem.name, cause)

data class Limits(
    val maxEntries: Int = 256,
    val maxDepth: Int = 16,
    val maxScanBytes: Long = 16L * 1024 * 1024,
    val maxReadBytes: Int = 4096,
) {
    init {
        require(maxEntries > 0 && maxDepth > 0 && maxScanBytes > 0 && maxReadBytes > 0)
    }
}

data class SnapshotId(val projectId: String, val sourceKey: String, val revision: String)
data class ObjectRef(val snapshot: SnapshotId, val path: String)
data class Entry(val ref: ObjectRef, val size: Long)
data class Snapshot(
    val id: SnapshotId,
    val entries: List<Entry>,
    val limits: Limits,
    val indexed: Boolean = false,
    val directories: List<String> = emptyList(),
)
data class ReadSlice(val ref: ObjectRef, val offset: Long, val bytes: ByteArray, val total: Long)

/**
 * A small-directory snapshot stores fingerprints, not file contents. A read rechecks
 * the bounded manifest while capturing only its requested range, in the same pass.
 */
class ReadWorkspace private constructor(
    val project: Project,
    private val source: ReadSource,
    private val limits: Limits,
) : Closeable {
    private val closed = AtomicBoolean()
    private val stale = AtomicBoolean()
    private val cache = WindowCache()
    private var files: Map<String, Child> = emptyMap()
    private lateinit var baseline: Snapshot
    val snapshot: Snapshot get() = baseline
    internal val indexedSource: IndexedSource? get() = source as? IndexedSource

    data class Opened(val workspace: ReadWorkspace, val firstPage: ReadSlice?)

    companion object {
        fun open(
            project: Project,
            source: ReadSource,
            limits: Limits = Limits(),
            cancelled: () -> Boolean = { false },
        ): ReadWorkspace = initialize(project, source, limits, cancelled, byteArrayOf())

        /**
         * Only the browser may use index-only revisions. Keep the original content
         * contract for small projects and for callers of open/openWithPreview.
         */
        fun browse(
            project: Project,
            source: ReadSource,
            limits: Limits = Limits(),
            cancelled: () -> Boolean = { false },
        ): Opened {
            if (project.sourceKey != source.key) throw WorkspaceException(Problem.CHANGED)
            val ws = ReadWorkspace(project, source, limits)
            val index = mutableMapOf<String, Child>()
            val manifest = try {
                ws.scan(cancelled, index = index)
            } catch (_: UnknownSize) {
                // Legacy, byte-counted fallback only. Never materialize an unbounded stream.
                return openWithPreview(project, source, limits, cancelled)
            }
            if (source !is IndexedSource && manifest.entries.sumOf { it.size } <= minOf(256L * 1024, limits.maxScanBytes)) {
                return openWithPreview(project, source, limits, cancelled)
            }
            ws.files = index
            ws.baseline = manifest
            return Opened(ws, null)
        }

        /** Capture the first sorted file in the manifest pass, even for unordered providers. */
        fun openWithPreview(
            project: Project,
            source: ReadSource,
            limits: Limits = Limits(),
            cancelled: () -> Boolean = { false },
        ): Opened {
            val buffer = ByteArray(minOf(limits.maxReadBytes.toLong(), limits.maxScanBytes).toInt())
            val workspace = initialize(project, source, limits, cancelled, buffer)
            val page = workspace.snapshot.entries.firstOrNull()?.let { entry ->
                val count = minOf(buffer.size.toLong(), entry.size).toInt()
                ReadSlice(entry.ref, 0, buffer.copyOf(count), entry.size)
            }
            return Opened(workspace, page)
        }

        private fun initialize(
            project: Project,
            source: ReadSource,
            limits: Limits,
            cancelled: () -> Boolean,
            preview: ByteArray,
        ): ReadWorkspace {
            if (project.sourceKey != source.key) throw WorkspaceException(Problem.CHANGED)
            val workspace = ReadWorkspace(project, source, limits)
            workspace.baseline = workspace.scan(cancelled, output = preview)
            return workspace
        }
    }

    override fun close() {
        closed.set(true)
        trim()
    }

    // Attach bounded, typed derived state to this mount only. Dropping the slot also
    // prevents a query that started before trim from republishing into the new one.
    private val derived = mutableMapOf<Class<*>, Any>()
    internal fun <T : Any> memo(type: Class<T>, create: () -> T): T = synchronized(derived) {
        checkState { false }
        type.cast(derived.getOrPut(type) { create() })!!
    }

    fun trim() {
        synchronized(derived) { derived.clear() }
        cache.clear()
        indexedSource?.trim()
    }
    fun stats() = cache.stats()

    private class UnknownSize : Exception()

    /** Return a private window, bounded independently of the length of the file. */
    fun window(
        ref: ObjectRef,
        offset: Long,
        length: Int,
        direction: Int = 0,
        cancelled: () -> Boolean = { false },
    ): ReadSlice = getWindow(ref, offset, length, direction, cancelled, borrow = false)

    // WindowBytes exposes indexed reads only. No cache-owned array reaches a public ReadSlice.
    internal fun decoderBytes(entry: Entry, cancelled: () -> Boolean, before: () -> Unit) =
        WindowBytes(entry.size, BLOCK_BYTES, { start, count ->
            val part = getWindow(entry.ref, start.toLong(), count, 0, cancelled, borrow = true)
            if (part.total != entry.size) throw WorkspaceException(Problem.CHANGED)
            part.bytes
        }, before)

    private fun getWindow(
        ref: ObjectRef, offset: Long, length: Int, direction: Int, cancelled: () -> Boolean, borrow: Boolean,
    ): ReadSlice {
        checkState(cancelled)
        if (ref.snapshot != snapshot.id) throw WorkspaceException(Problem.CHANGED)
        val entry = snapshot.entries.firstOrNull { it.ref == ref } ?: throw WorkspaceException(Problem.UNSAFE)
        if (offset !in 0..entry.size || length < 0) throw WorkspaceException(Problem.RANGE)
        if (length > BLOCK_BYTES) throw WorkspaceException(Problem.LIMIT)
        val count = minOf(entry.size - offset, length.toLong()).toInt()
        if (!snapshot.indexed) return strictSlice(entry, offset, count, cancelled)
        try {
            verifyIndex(cancelled)
            val file = files.getValue(ref.path)
            val mounted = indexedSource
            if (mounted != null && entry.size == 0L) mounted.readRange(file, 0L, 0, cancelled)
            val next = ((offset + count - 1) / BLOCK_BYTES + 1) * BLOCK_BYTES
            val prefetch = if (direction > 0 && mounted?.canReadAhead(file, next) == false) 0 else direction
            val bytes = cache.read(entry, offset, count, prefetch, borrow) { start, size, record ->
                checkState(cancelled)
                if (mounted != null) {
                    val data = mounted.readRange(file, start, size) { closed.get() || cancelled() }
                    record(data.size)
                    checkState(cancelled)
                    return@read data
                }
                val data = ByteArray(size)
                source.openAt(file, start).use { input ->
                    var used = 0
                    while (used < size) {
                        checkState(cancelled)
                        val n = input.read(data, used, minOf(8192, size - used))
                        if (n <= 0) throw WorkspaceException(Problem.CHANGED)
                        record(n)
                        used += n
                    }
                }
                checkState(cancelled)
                data
            }
            verifyIndex(cancelled)
            return ReadSlice(ref, offset, bytes, entry.size)
        } catch (e: Exception) {
            val problem = when (e) {
                is SecurityException -> Problem.REVOKED
                is UnknownSize, is FileNotFoundException, is NoSuchFileException -> Problem.CHANGED
                is WorkspaceException -> e.problem
                is IOException -> Problem.UNAVAILABLE
                else -> throw e
            }
            if (problem == Problem.APK_ENTRY) cache.clear()
            if (problem == Problem.CHANGED || problem == Problem.REVOKED) {
                stale.set(true)
                trim()
            }
            throw WorkspaceException(problem, e)
        }
    }

    /** Editing requires the entire small original, independent of the viewer cache. */
    internal fun freshBytes(entry: Entry): ByteArray {
        if (entry !in snapshot.entries) throw WorkspaceException(Problem.CHANGED)
        if (entry.size !in 0L..BLOCK_BYTES.toLong()) throw WorkspaceException(Problem.LIMIT)
        val count = entry.size.toInt()
        if (!snapshot.indexed) return strictSlice(entry, 0, count) { false }.bytes
        verifySnapshot()
        val file = files.getValue(entry.ref.path)
        val bytes = indexedSource?.readFresh(file, count) ?: source.stream(file).use { input ->
            val buffer = ByteArray(count)
            java.io.DataInputStream(input).readFully(buffer)
            if (input.read() != -1) throw WorkspaceException(Problem.CHANGED)
            buffer
        }
        verifySnapshot()
        if (bytes.size != count) throw WorkspaceException(Problem.CHANGED)
        return bytes
    }

    /** Revalidate an index-only query without exposing the source or a mutable workspace. */
    internal fun verifySnapshot(cancelled: () -> Boolean = { false }) {
        checkState(cancelled)
        try {
            if (snapshot.indexed) verifyIndex(cancelled)
            else if (scan(cancelled).id != snapshot.id) throw WorkspaceException(Problem.CHANGED)
        } catch (failure: Exception) {
            if (failure is WorkspaceException && failure.problem == Problem.CANCELLED) throw failure
            stale.set(true)
            trim()
            when (failure) {
                is SecurityException -> throw WorkspaceException(Problem.REVOKED, failure)
                is UnknownSize, is IOException -> throw WorkspaceException(Problem.CHANGED, failure)
                else -> throw failure
            }
        }
    }

    private fun verifyIndex(cancelled: () -> Boolean) {
        if (source is IndexedSource) {
            checkState(cancelled)
            source.checkAccess()
            checkState(cancelled)
            return
        }
        val fresh = scan(cancelled, index = mutableMapOf())
        if (fresh.id != snapshot.id) throw WorkspaceException(Problem.CHANGED)
        checkState(cancelled)
    }

    fun read(
        ref: ObjectRef,
        offset: Long = 0,
        length: Int = limits.maxReadBytes,
        cancelled: () -> Boolean = { false },
    ): ReadSlice {
        checkState(cancelled)
        if (ref.snapshot != snapshot.id) throw WorkspaceException(Problem.CHANGED)
        val entry = snapshot.entries.firstOrNull { it.ref == ref } ?: throw WorkspaceException(Problem.UNSAFE)
        if (offset !in 0..entry.size || length < 0) throw WorkspaceException(Problem.RANGE)
        if (length > limits.maxReadBytes) throw WorkspaceException(Problem.LIMIT)
        if (snapshot.indexed) return window(ref, offset, length, cancelled = cancelled)
        return strictSlice(entry, offset, minOf(length.toLong(), entry.size - offset).toInt(), cancelled)
    }

    private fun strictSlice(entry: Entry, offset: Long, length: Int, cancelled: () -> Boolean): ReadSlice {
        val ref = entry.ref
        val result = ByteArray(length)
        val actual = scan(cancelled, ref.path, offset, result)
        if (actual.id != snapshot.id) {
            stale.set(true)
            throw WorkspaceException(Problem.CHANGED)
        }
        checkState(cancelled)
        return ReadSlice(ref, offset, result, entry.size)
    }

    private fun checkState(cancelled: () -> Boolean) {
        if (closed.get()) throw WorkspaceException(Problem.CLOSED)
        if (cancelled()) throw WorkspaceException(Problem.CANCELLED)
        if (stale.get()) throw WorkspaceException(Problem.CHANGED)
    }

    private fun scan(
        cancelled: () -> Boolean,
        target: String? = null,
        offset: Long = 0,
        output: ByteArray = byteArrayOf(),
        index: MutableMap<String, Child>? = null,
    ): Snapshot {
        checkState(cancelled)
        val manifest = sortedMapOf<String, ByteArray>()
        val sizes = sortedMapOf<String, Long>()
        val identityHash = MessageDigest.getInstance("SHA-256")
        val directories = mutableListOf<String>()
        val buffer = ByteArray(8192)
        var remaining = limits.maxScanBytes

        fun walk(parent: String?, prefix: String, depth: Int) {
            source.children(parent) { child ->
                checkState(cancelled)
                if (manifest.size >= limits.maxEntries || depth > limits.maxDepth) {
                    throw WorkspaceException(Problem.LIMIT)
                }
                val name = child.name
                if (name.isBlank() || name == "." || name == ".." ||
                    name.any { it == '/' || it == '\\' || it.isISOControl() }
                ) throw WorkspaceException(Problem.UNSAFE)
                val path = prefix + name
                if (path.length > 1024 || manifest.put(path, byteArrayOf()) != null) {
                    throw WorkspaceException(Problem.UNSAFE)
                }
                if (child.directory) {
                    directories += path
                    walk(child.key, "$path/", depth + 1)
                } else if (index != null) {
                    val size = child.size ?: throw UnknownSize()
                    if (size !in 0..(2L shl 30)) throw WorkspaceException(Problem.LIMIT)
                    index[path] = child
                    sizes[path] = size
                    // Length-delimited identity, size and provider version. No file reads.
                    val identity = "${child.key.length}:${child.key}:${size}:${child.version}"
                    manifest[path] = identityHash.digest(identity.toByteArray())
                } else {
                    if (child.size != null && child.size > remaining) throw WorkspaceException(Problem.LIMIT)
                    val hash = MessageDigest.getInstance("SHA-256")
                    val capture = if (target != null) path == target else {
                        output.isNotEmpty() && (sizes.isEmpty() || path < sizes.firstKey())
                    }
                    var pos = 0L
                    source.stream(child).use { input ->
                        while (true) {
                            checkState(cancelled)
                            val request = if (remaining < buffer.size) remaining.toInt() + 1 else buffer.size
                            val count = input.read(buffer, 0, request)
                            if (count < 0) break
                            if (count == 0) throw WorkspaceException(Problem.UNAVAILABLE)
                            if (count > remaining) throw WorkspaceException(Problem.LIMIT)
                            remaining -= count
                            hash.update(buffer, 0, count)
                            if (capture) {
                                val start = maxOf(offset, pos)
                                val end = minOf(offset + output.size, pos + count)
                                if (end > start) {
                                    buffer.copyInto(output, (start - offset).toInt(), (start - pos).toInt(), (end - pos).toInt())
                                }
                            }
                            pos += count
                        }
                    }
                    manifest[path] = hash.digest()
                    sizes[path] = pos
                }
            }
        }

        try {
            source.checkAccess()
            walk(null, "", 1)
            source.checkAccess()
        } catch (error: SecurityException) {
            throw WorkspaceException(Problem.REVOKED, error)
        } catch (error: DirectoryIteratorException) {
            throw WorkspaceException(Problem.UNAVAILABLE, error)
        } catch (error: IOException) {
            val missing = error is FileNotFoundException || error is NoSuchFileException
            throw WorkspaceException(if (missing && target != null) Problem.CHANGED else Problem.UNAVAILABLE, error)
        }

        checkState(cancelled)
        val hash = MessageDigest.getInstance("SHA-256")
        if (index != null) hash.update("index-v1".toByteArray())
        for ((path, fingerprint) in manifest) {
            checkState(cancelled)
            hash.update(path.toByteArray(Charsets.UTF_8))
            hash.update(0.toByte())
            hash.update(fingerprint.size.toByte())
            hash.update(fingerprint)
        }
        val revision = hash.digest().joinToString("") { "%02x".format(it) }
        val id = SnapshotId(project.id, source.key, revision)
        val entries = sizes.map { (path, size) -> Entry(ObjectRef(id, path), size) }
        return Snapshot(
            id, Collections.unmodifiableList(entries), limits, indexed = index != null,
            directories = Collections.unmodifiableList(directories.sorted()),
        )
    }
}
