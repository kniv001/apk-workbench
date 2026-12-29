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

enum class Problem { CLOSED, REVOKED, CHANGED, LIMIT, RANGE, CANCELLED, UNSAFE, UNAVAILABLE, STORAGE }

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
data class Snapshot(val id: SnapshotId, val entries: List<Entry>, val limits: Limits)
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
    private lateinit var baseline: Snapshot
    val snapshot: Snapshot get() = baseline

    data class Opened(val workspace: ReadWorkspace, val firstPage: ReadSlice?)

    companion object {
        fun open(
            project: Project,
            source: ReadSource,
            limits: Limits = Limits(),
            cancelled: () -> Boolean = { false },
        ): ReadWorkspace = initialize(project, source, limits, cancelled, byteArrayOf())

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
        val result = ByteArray(minOf(length.toLong(), entry.size - offset).toInt())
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
    ): Snapshot {
        checkState(cancelled)
        val manifest = sortedMapOf<String, ByteArray>()
        val sizes = sortedMapOf<String, Long>()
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
                    walk(child.key, "$path/", depth + 1)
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
        for ((path, fingerprint) in manifest) {
            hash.update(path.toByteArray(Charsets.UTF_8))
            hash.update(0.toByte())
            hash.update(fingerprint.size.toByte())
            hash.update(fingerprint)
        }
        val revision = hash.digest().joinToString("") { "%02x".format(it) }
        val id = SnapshotId(project.id, source.key, revision)
        val entries = sizes.map { (path, size) -> Entry(ObjectRef(id, path), size) }
        return Snapshot(id, Collections.unmodifiableList(entries), limits)
    }
}
