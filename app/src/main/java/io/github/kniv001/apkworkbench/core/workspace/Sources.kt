package io.github.kniv001.apkworkbench.core.workspace

import java.io.InputStream
import java.io.ByteArrayInputStream
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** Each child is valid during a scan. Only the adapter knows how to reopen it. */
data class Child(val name: String, val key: String, val directory: Boolean, val size: Long? = null, val version: String? = null)

interface ReadSource {
    val key: String
    fun checkAccess()
    fun children(parent: String?, visit: (Child) -> Unit)
    fun stream(child: Child): InputStream
    fun openAt(child: Child, offset: Long): InputStream {
        if (offset == 0L) return stream(child)
        throw WorkspaceException(Problem.NOT_SEEKABLE)
    }
}

/** An already indexed mount validates its backing object without rescanning all virtual nodes. */
internal interface IndexedSource : ReadSource {
    fun readRange(child: Child, offset: Long, count: Int, cancelled: () -> Boolean): ByteArray
    fun readFresh(child: Child, count: Int): ByteArray = readRange(child, 0, count) { false }
    fun canReadAhead(child: Child, offset: Long): Boolean
    fun trim()
    override fun stream(child: Child): InputStream = throw WorkspaceException(Problem.NOT_SEEKABLE)
}

class MemorySource(
    override val key: String,
    private val files: Map<String, ByteArray>,
    private val permitted: () -> Boolean = { true },
) : ReadSource {
    override fun checkAccess() {
        if (!permitted()) throw WorkspaceException(Problem.REVOKED)
    }

    override fun children(parent: String?, visit: (Child) -> Unit) {
        val prefix = if (parent == null) "" else "$parent/"
        val folders = mutableSetOf<String>()
        for ((path, bytes) in files) {
            if (!path.startsWith(prefix)) continue
            val rest = path.removePrefix(prefix)
            val name = rest.substringBefore('/')
            if ('/' !in rest) {
                visit(Child(name, path, false, bytes.size.toLong(), System.identityHashCode(bytes).toString()))
            } else if (folders.add(name)) {
                visit(Child(name, prefix + name, true))
            }
        }
    }

    override fun openAt(child: Child, offset: Long): InputStream {
        val bytes = files[child.key] ?: throw WorkspaceException(Problem.CHANGED)
        if (offset !in 0..bytes.size.toLong()) throw WorkspaceException(Problem.CHANGED)
        return ByteArrayInputStream(bytes, offset.toInt(), bytes.size - offset.toInt())
    }

    override fun stream(child: Child): InputStream =
        files[child.key]?.inputStream() ?: throw WorkspaceException(Problem.CHANGED)
}

/** For app-owned directories. User-selected Android trees use document IDs instead. */
class DirectorySource(root: Path, private val permitted: () -> Boolean = { true }) : ReadSource {
    private val root = root.toAbsolutePath().normalize()
    override val key = "dir:$root"

    override fun checkAccess() {
        if (!permitted()) throw WorkspaceException(Problem.REVOKED)
        if (!Files.isDirectory(root, NOFOLLOW_LINKS)) throw WorkspaceException(Problem.UNAVAILABLE)
    }

    private fun resolve(key: String?): Path {
        checkAccess()
        if (key == null) return root
        val path = root.resolve(key).normalize()
        if (!path.startsWith(root)) throw WorkspaceException(Problem.UNSAFE)
        var cursor = root
        for (part in root.relativize(path)) {
            cursor = cursor.resolve(part)
            if (Files.isSymbolicLink(cursor)) throw WorkspaceException(Problem.UNSAFE)
        }
        return path
    }

    override fun children(parent: String?, visit: (Child) -> Unit) {
        Files.newDirectoryStream(resolve(parent)).use { children ->
            for (path in children) {
                val stat = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (!stat.isDirectory && !stat.isRegularFile) throw WorkspaceException(Problem.UNSAFE)
                visit(Child(path.fileName.toString(), root.relativize(path).toString(), stat.isDirectory, stat.size(),
                    "${stat.fileKey()}:${stat.lastModifiedTime()}"))
            }
        }
    }

    override fun openAt(child: Child, offset: Long): InputStream {
        val channel = Files.newByteChannel(resolve(child.key), NOFOLLOW_LINKS)
        try {
            if (channel.size() != child.size) throw WorkspaceException(Problem.CHANGED)
            return Channels.newInputStream(channel.position(offset))
        } catch (e: Exception) {
            channel.close()
            throw e
        }
    }

    override fun stream(child: Child): InputStream = Files.newInputStream(resolve(child.key), NOFOLLOW_LINKS)
}
