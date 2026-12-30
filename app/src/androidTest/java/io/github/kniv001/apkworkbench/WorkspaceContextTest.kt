package io.github.kniv001.apkworkbench

import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.kniv001.apkworkbench.ai.*
import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.session.*
import io.github.kniv001.apkworkbench.core.workspace.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceContextTest {
    private val project = Project("fixture", "test")
    private val grant = WorkspaceGrant(WorkspaceAccess.FILES)

    @Test fun largeDirectoryIsPagedAndAllResultsUseWorkspaceRelativePaths() {
        val rows = (1..100).associate { "docs/item$it.txt" to "payload$it".toByteArray() }
        ReadWorkspace.open(project, MemorySource("test", rows)).use { ws ->
            val ctx = WorkspaceContext(ws, ProjectIndex(ws.snapshot), "directory", grant, emptyList())
            val body = ctx.messages("ask", "test").toString()
            assertFalse("item100.txt" in body)
            assertFalse("payload" in body)
            val seen = mutableListOf<String>()
            var offset = 0
            do {
                val page = ctx.call("list_directory", JSONObject().put("path", "./docs/").put("offset", offset)) { false }
                val items = page.getJSONArray("items")
                assertTrue(items.length() in 1..24)
                for (i in 0 until items.length()) seen += items.getJSONObject(i).getString("path")
                offset = page.optInt("next_offset", -1)
                assertTrue(offset == -1 || offset == seen.size)
            } while (offset != -1)
            assertEquals(rows.keys.sorted(), seen)
            assertTrue(ctx.evidence.size <= 8)
        }
    }

    @Test fun historyIsBoundedAndRestorationRequiresTheSameVersion() {
        val entries = mutableMapOf("file" to byteArrayOf(1))
        ReadWorkspace.open(project, MemorySource("test", entries)).use { ws ->
            val turns = (1..12).map { i ->
                Turn("q-$i-" + "x".repeat(3500), ws.snapshot.id.revision, answer = "y".repeat(12000),
                    status = ReplyState.COMPLETE, goModel = "test", contextId = grant.id)
            }
            val ctx = WorkspaceContext(ws, ProjectIndex(ws.snapshot), "directory", grant, turns)
            val messages = ctx.messages("now", "test")
            assertEquals(15, messages.length())
            assertTrue(messages.toString().length < 8000)
            assertFalse("q-6-" in messages.toString())
            assertTrue("q-7-" in messages.toString())
            assertTrue("q-12-" in messages.toString())
            entries["file"] = byteArrayOf(2)
            assertThrows(WorkspaceException::class.java) { ctx.verify { false } }
            ReadWorkspace.open(project, MemorySource("test", entries)).use { changed ->
                val fresh = WorkspaceContext(changed, ProjectIndex(changed.snapshot), "directory", grant, turns)
                assertNotEquals(ctx.sessionScope, fresh.sessionScope)
                assertFalse("q-12-" in fresh.messages("now", "test").toString())
                assertFalse(ProjectIndex(changed.snapshot).accepts(ProjectIndex(ws.snapshot).file("file")))
            }
        }
    }
}
