package io.github.kniv001.apkworkbench.core.workspace

import io.github.kniv001.apkworkbench.core.project.Project
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.security.MessageDigest

@RunWith(Parameterized::class)
class WorkspaceContractTest(private val adapter: String) {
    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun adapters() = listOf("memory", "directory")
    }

    @get:Rule val folder = TemporaryFolder()
    private var allowed = true
    private val files = linkedMapOf(
        "nested/data.bin" to ByteArray(20000) { (it % 251).toByte() },
        "readme.txt" to "hello".toByteArray(),
        "empty.txt" to byteArrayOf(),
    )
    private val memory get() = adapter == "memory"

    private fun source(): ReadSource {
        if (memory) return MemorySource("fixture", files) { allowed }
        return DirectorySource(folder.root.toPath()) { allowed }
    }

    private fun seed(): Project {
        if (!memory) files.forEach { (name, bytes) ->
            val path = folder.root.toPath().resolve(name)
            Files.createDirectories(path.parent)
            Files.write(path, bytes)
        }
        return Project("Fixture", source().key)
    }

    private fun digest(): List<List<Byte>> = files.map { (name, bytes) ->
        val actual = if (memory) bytes else folder.root.resolve(name).readBytes()
        MessageDigest.getInstance("SHA-256").digest(actual).toList()
    }

    @Test fun reopenAndReadExactRangeAcrossBufferBoundary() {
        val project = seed()
        val before = digest()
        val first = ReadWorkspace.open(project, source())
        val snapshot = first.snapshot
        val ref = snapshot.entries.single { it.ref.path == "nested/data.bin" }.ref
        assertEquals(files.keys.sorted(), snapshot.entries.map { it.ref.path })
        first.close()
        expect(Problem.CLOSED) { first.read(ref) }

        ReadWorkspace.open(project.copy(), source()).use { reopened ->
            assertEquals(snapshot, reopened.snapshot)
            val chunk = reopened.read(ref, 8190, 30)
            assertArrayEquals(files.getValue(ref.path).copyOfRange(8190, 8220), chunk.bytes)
            assertEquals(20000L, chunk.total)
            assertEquals(2, reopened.read(ref, 19998).bytes.size)
            assertTrue(reopened.read(ref, 20000).bytes.isEmpty())
            assertTrue(reopened.read(snapshot.entries.first().ref).bytes.isEmpty())
        }
        assertEquals(before, digest())
    }

    @Test fun firstPageIsSortedBoundedAndCapturedInOnePass() {
        files["a.txt"] = "abc".toByteArray()
        val project = seed()
        val actual = source()
        var opens = 0
        val counting = object : ReadSource by actual {
            override fun stream(child: Child) = actual.stream(child).also { opens++ }
        }
        val (workspace, first) = ReadWorkspace.openWithPreview(project, counting, Limits(maxReadBytes = 2))
        assertEquals(files.size, opens)
        assertEquals(workspace.snapshot.entries.first().ref, first!!.ref)
        assertEquals("a.txt", first.ref.path)
        assertEquals(3L, first.total)
        assertArrayEquals("ab".toByteArray(), first.bytes)
        assertArrayEquals(first.bytes, workspace.read(first.ref).bytes)
        workspace.close()
    }

    @Test fun siblingChangeInvalidatesTheWholeView() {
        val project = seed()
        val (workspace, first) = ReadWorkspace.openWithPreview(project, source())
        assertTrue(first!!.bytes.isEmpty())
        if (memory) files.remove("readme.txt") else Files.delete(folder.root.toPath().resolve("readme.txt"))
        expect(Problem.CHANGED) { workspace.read(first.ref) }
    }

    @Test fun rejectUntrustedOrForeignReference() {
        val project = seed()
        val workspace = ReadWorkspace.open(project, source())
        val ref = workspace.snapshot.entries.first().ref
        expect(Problem.UNSAFE) { workspace.read(ref.copy(path = "../outside")) }
        expect(Problem.CHANGED) { workspace.read(ref.copy(snapshot = ref.snapshot.copy(projectId = "other"))) }
        expect(Problem.CHANGED) { ReadWorkspace.open(project.copy(sourceKey = "other"), source()) }
        expect(Problem.RANGE) { workspace.read(ref, -1) }
        expect(Problem.RANGE) { workspace.read(ref, Long.MAX_VALUE) }
        expect(Problem.RANGE) { workspace.read(ref, length = -1) }
        expect(Problem.LIMIT) { workspace.read(ref, length = 4097) }
    }

    @Test fun boundedScanAndCancellationPreserveOriginals() {
        val project = seed()
        val original = digest()
        for (limits in listOf(Limits(maxDepth = 1), Limits(maxEntries = 3), Limits(maxScanBytes = 20004))) {
            expect(Problem.LIMIT) { ReadWorkspace.open(project, source(), limits) }
        }
        expect(Problem.CANCELLED) { ReadWorkspace.open(project, source()) { true } }
        val workspace = ReadWorkspace.open(project, source(), Limits(maxScanBytes = 20005))
        var calls = 0
        val ref = workspace.snapshot.entries.last().ref
        expect(Problem.CANCELLED) { workspace.read(ref) { ++calls > 5 } }
        assertArrayEquals(files.getValue(ref.path), workspace.read(ref).bytes)
        assertEquals(original, digest())
    }

    @Test fun sameSizeReplacementInvalidatesOldSnapshot() {
        val project = seed()
        val original = ReadWorkspace.open(project, source())
        val old = original.snapshot.entries.last().ref
        val replacement = "world".toByteArray()
        if (memory) files[old.path] = replacement else {
            val path = folder.root.toPath().resolve(old.path)
            val time = Files.getLastModifiedTime(path)
            Files.write(path, replacement)
            Files.setLastModifiedTime(path, time)
        }
        expect(Problem.CHANGED) { original.read(old) }
        val refreshed = ReadWorkspace.open(project, source())
        expect(Problem.CHANGED) { refreshed.read(old) }
        assertArrayEquals(replacement, refreshed.read(refreshed.snapshot.entries.last().ref).bytes)
    }

    @Test fun revokeBeforeOpenAndDuringRead() {
        val project = seed()
        val workspace = ReadWorkspace.open(project, source())
        val ref = workspace.snapshot.entries.last().ref
        var calls = 0
        expect(Problem.REVOKED) {
            workspace.read(ref) {
                if (++calls == 4) allowed = false
                false
            }
        }
        expect(Problem.REVOKED) { ReadWorkspace.open(project, source()) }
    }
}

class SourceBoundaryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun emptyWorkspaceHasNoPreview() {
        val (workspace, page) = ReadWorkspace.openWithPreview(Project("P", "m"), MemorySource("m", emptyMap()))
        assertNull(page)
        assertTrue(workspace.snapshot.entries.isEmpty())
    }

    @Test fun rejectInvalidAndAmbiguousPaths() {
        for (path in listOf("../notes", "/root", "a//b", "a\\b", "a/./b", "a/b")) {
            val source = MemorySource("m", mapOf(path to byteArrayOf(), "a" to byteArrayOf()))
            expect(Problem.UNSAFE) { ReadWorkspace.open(Project("P", "m"), source) }
        }
    }

    @Test fun actualBytesEnforceQuotaAndStreamIsClosed() {
        var closed = false
        val source = object : ReadSource {
            override val key = "unknown"
            override fun checkAccess() = Unit
            override fun children(parent: String?, visit: (Child) -> Unit) = visit(Child("x", "x", false, 1))
            override fun stream(child: Child) = object : ByteArrayInputStream(ByteArray(100)) {
                override fun close() { closed = true }
            }
        }
        expect(Problem.LIMIT) {
            ReadWorkspace.open(Project("P", source.key), source, Limits(maxScanBytes = 10))
        }
        assertTrue(closed)
    }

    @Test fun rejectSymbolicLink() {
        val root = folder.newFolder("root").toPath()
        val other = folder.newFile("outside.txt")
        try {
            Files.createSymbolicLink(root.resolve("link"), other.toPath())
        } catch (e: java.nio.file.FileSystemException) {
            org.junit.Assume.assumeNoException("Host does not allow symbolic links", e)
        }
        val source = DirectorySource(root)
        expect(Problem.UNSAFE) { ReadWorkspace.open(Project("P", source.key), source) }
    }
}

private fun expect(problem: Problem, block: () -> Unit) {
    assertEquals(problem, assertThrows(WorkspaceException::class.java) { block() }.problem)
}
