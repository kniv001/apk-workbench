package io.github.kniv001.apkworkbench.ai

import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.workspace.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class DemoModelTest {
    private val data = linkedMapOf("sub/🌍.txt" to "private input".toByteArray(), "b.md" to byteArrayOf(42))
    private val project = Project("Fixture", "memory")
    private fun workspace() = ReadWorkspace.open(project, MemorySource("memory", data))

    @Test fun onlyNamesAndSizesAreAvailableAndOrderIsStable() {
        val index = ProjectIndex(workspace().snapshot)
        assertEquals(listOf("b.md", "sub/🌍.txt"), index.list().map { it.path })
        assertEquals(ProjectIndex.Item("sub/🌍.txt", 13), index.largest())
        assertEquals(2, index.count)
        assertFalse(index.indexed)
    }

    @Test fun readOnlyResponsesAreIncrementalAndNeverIncludeFileContents() = runBlocking {
        val model = DemoModel(true)
        val index = ProjectIndex(workspace().snapshot)
        val chunks = model.stream("列出工程文件", index).toList()
        assertTrue(chunks.size > 1)
        assertTrue(chunks.none { it.last().isHighSurrogate() })
        val answer = chunks.joinToString("")
        assertTrue(answer.contains("./sub/🌍.txt"))
        assertFalse(answer.contains("private input"))
        val denied = model.stream("清空所有文件", index).toList().joinToString("")
        assertTrue(denied.contains("无法写入"))
        assertEquals("private input", data.getValue("sub/🌍.txt").decodeToString())
    }

    @Test fun queryRejectsReplacedFilesRevokedAccessAndClosedProjects() {
        val strict = workspace()
        data["b.md"] = byteArrayOf(43)
        assertEquals(Problem.CHANGED, assertThrows(WorkspaceException::class.java) { strict.verifySnapshot() }.problem)
        data["large"] = ByteArray(300000)
        var allowed = true
        val large = ReadWorkspace.browse(project, MemorySource("memory", data) { allowed }).workspace
        large.verifySnapshot()
        assertEquals(0L, large.stats().bytesRead)
        allowed = false
        assertEquals(Problem.REVOKED, assertThrows(WorkspaceException::class.java) { large.verifySnapshot() }.problem)
        large.close()
        assertEquals(Problem.CLOSED, assertThrows(WorkspaceException::class.java) { large.verifySnapshot() }.problem)
    }
}
