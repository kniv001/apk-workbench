package io.github.kniv001.apkworkbench.core.workspace

import io.github.kniv001.apkworkbench.core.project.Project
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.InputStream
import java.nio.file.Files

class RangeWindowTest {
    @get:Rule val folder = TemporaryFolder()

    /** No backing allocation. Each byte is a deterministic function of its absolute offset. */
    private class CountingSource(val size: Long = 128L shl 20) : ReadSource {
        override val key = "test"
        var version = "one"
        var allowed = true
        var bytes = 0L
        var duringRead: () -> Unit = {}
        val offsets = mutableListOf<Long>()

        override fun checkAccess() {
            if (!allowed) throw SecurityException()
        }

        override fun children(parent: String?, visit: (Child) -> Unit) {
            visit(Child("main", "a", false, size, version))
            visit(Child("unused", "b", false, 16L shl 20, "zero"))
        }

        override fun stream(child: Child): InputStream = error("Unexpected sequential scan")

        override fun openAt(child: Child, offset: Long): InputStream {
            check(child.key == "a")
            offsets += offset
            return object : InputStream() {
                var pos = offset
                override fun read(): Int = error("Bulk reads expected")
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    val n = minOf(size - pos, len.toLong(), 3701L).toInt()
                    if (n == 0) return -1
                    repeat(n) { b[off + it] = (pos++ % 251).toByte() }
                    bytes += n
                    duringRead()
                    return n
                }
            }
        }
    }

    private fun browse(source: ReadSource) =
        ReadWorkspace.browse(Project("Sample", source.key), source).also { assertNull(it.firstPage) }.workspace

    private fun failure(problem: Problem, task: () -> Unit) {
        assertEquals(problem, assertThrows(WorkspaceException::class.java) { task() }.problem)
    }

    @Test fun rangeAcrossBlocksReverseAndTailAreExact() {
        val s = CountingSource()
        val w = browse(s)
        val ref = w.snapshot.entries.first().ref
        assertTrue(w.snapshot.indexed)
        assertEquals(0L, s.bytes)
        fun verify(at: Long, n: Int, dir: Int, expected: Int = n) {
            val page = w.window(ref, at, n, dir)
            assertArrayEquals(ByteArray(expected) { ((at + it) % 251).toByte() }, page.bytes)
            assertEquals(s.bytes, w.stats().bytesRead)
        }
        verify(0, 12800, 1)
        assertEquals(131072L, s.bytes)
        assertEquals(65536L, w.stats().prefetched)
        verify(65530, 128, -1)
        verify(72, 4096, -1)
        assertEquals(131072L, s.bytes)
        assertEquals(3L, w.stats().hits)
        verify(s.size - 71, 800, 1, 71)
        verify(s.size, 8192, 1, 0)
        assertEquals(listOf(0L, 65536L, s.size - 65536), s.offsets)
        verify(s.size - 71, 32, -1)
        assertEquals(s.size - 131072, s.offsets.last())
        failure(Problem.LIMIT) { w.window(ref, 0, 65537) }
        failure(Problem.RANGE) { w.window(ref, Long.MAX_VALUE, 1) }
    }

    @Test fun cacheEvictionTrimAndClose() {
        val s = CountingSource(2L shl 30)
        val w = browse(s)
        val ref = w.snapshot.entries.first().ref
        repeat(70) { w.window(ref, it * 65536L, 10) }
        assertEquals(4 * 1024 * 1024, w.stats().resident)
        w.window(ref, 0, 1)
        assertEquals(71L, w.stats().loads)
        assertEquals(((s.size - 1) % 251).toByte(), w.window(ref, s.size - 1, 10).bytes.single())
        w.trim()
        assertEquals(0, w.stats().resident)
        w.window(ref, 0, 1)
        w.close()
        assertEquals(0, w.stats().resident)
        failure(Problem.CLOSED) { w.window(ref, 0, 1) }
        failure(Problem.LIMIT) { browse(CountingSource(s.size + 1)) }
    }

    @Test fun revalidateOnHitDuringMissAndAfterRevocation() {
        for (case in 0..2) {
            val s = CountingSource()
            val w = browse(s)
            val ref = w.snapshot.entries.first().ref
            w.window(ref, 0, 512)
            when (case) {
                0 -> s.version = "two"
                1 -> s.duringRead = { s.version = "two" }
                2 -> s.allowed = false
            }
            failure(if (case == 2) Problem.REVOKED else Problem.CHANGED) {
                w.window(ref, if (case == 1) 65536 else 0, 512)
            }
            assertEquals(0, w.stats().resident)
            s.allowed = true
            s.version = "one"
            failure(Problem.CHANGED) { w.window(ref, 0, 1) }
        }
    }

    @Test fun cancelledReadDoesNotPolluteCache() {
        val s = CountingSource()
        val w = browse(s)
        val ref = w.snapshot.entries.first().ref
        failure(Problem.CANCELLED) { w.window(ref, 0, 512, 1) { s.bytes > 0 } }
        assertEquals(3701L, s.bytes)
        assertEquals(s.bytes, w.stats().bytesRead)
        assertEquals(0, w.stats().resident)
        assertEquals(512, w.window(ref, 0, 512).bytes.size)
    }

    @Test fun actualAdaptersKeepIndependentFileBlocksAndRejectRandomAccessToPipes() {
        val data = ByteArray(350000) { (it % 251).toByte() }
        val files = mapOf("data" to data, "small" to byteArrayOf(99))
        files.forEach { (name, bytes) -> Files.write(folder.root.toPath().resolve(name), bytes) }
        for (source in listOf(DirectorySource(folder.root.toPath()), MemorySource("memory", files))) {
            val w = browse(source)
            val (large, small) = w.snapshot.entries
            assertArrayEquals(data.copyOfRange(65500, 66000), w.window(large.ref, 65500, 500).bytes)
            assertArrayEquals(byteArrayOf(99), w.window(small.ref, 0, 8).bytes)
            assertEquals(131073L, w.stats().bytesRead)
        }
        val pipe = object : ReadSource {
            override val key = "pipe"
            override fun checkAccess() {}
            override fun children(parent: String?, visit: (Child) -> Unit) = visit(Child("pipe", "p", false, 350000))
            override fun stream(child: Child) = error("No replay")
        }
        val w = browse(pipe)
        failure(Problem.NOT_SEEKABLE) { w.window(w.snapshot.entries.single().ref, 300000, 1) }
    }
}
