package io.github.kniv001.apkworkbench.core.objects

import io.github.kniv001.apkworkbench.ai.DemoModel
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ProjectIndexTest {
    private val data = linkedMapOf(
        "res/layout-land/home.xml" to byteArrayOf(1),
        "res/drawable/home.xml" to byteArrayOf(2),
        "settings/palette.json" to "secret".toByteArray(),
        "settings/notes.md" to byteArrayOf(3),
        "other/palette.json" to byteArrayOf(4),
        "big.bin" to ByteArray(300000),
    )
    private fun open() = ReadWorkspace.browse(Project("fixture", "local"), MemorySource("local", data)).workspace

    @Test fun navigationUsesOriginalHandlesAndReadsNoPayload() {
        val workspace = open()
        val index = ProjectIndex(workspace.snapshot)
        assertEquals(listOf(Area.UI, Area.ASSETS, Area.CONFIG, Area.DOCS, Area.OTHER), index.areas)
        assertEquals(Area.CODE, Area.of("lib/arm64-v8a/libapp.so"))
        assertEquals(Area.CONFIG, Area.of("AndroidManifest.xml"))
        assertEquals(Area.DATA, Area.of("events.CSV"))
        assertSame(workspace.snapshot, index.listing(null))
        val ui = index.listing(Area.UI)
        assertEquals(setOf("res", "res/layout-land"), ui.directories.toSet())
        assertSame(workspace.snapshot.entries.single { it.ref.path.endsWith("layout-land/home.xml") }, ui.entries.single())
        assertEquals(index.members(Area.CONFIG), index.listing(Area.CONFIG).entries)
        assertEquals(0L, workspace.stats().bytesRead)
        workspace.close()
    }

    @Test fun rejectsWrongProjectSourceRevisionGroupAndMissingPath() {
        val workspace = open()
        val index = ProjectIndex(workspace.snapshot)
        val ref = index.file("settings/palette.json")
        assertTrue(index.accepts(ref))
        assertNotEquals("local", ref.source)
        for (invalid in listOf(ref.copy(project = "different"), ref.copy(source = "other"),
            ref.copy(revision = "old"), ref.copy(area = Area.DATA), ref.copy(path = "gone.json"))) {
            assertFalse(index.accepts(invalid))
            assertThrows(IllegalArgumentException::class.java) { ProjectIndex(workspace.snapshot, listOf(invalid)) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            ProjectIndex(workspace.snapshot, List(MAX_LINKS + 1) { ref })
        }
        workspace.close()
    }

    @Test fun overlappingSelectionsAreAUnionAndEveryResultLinksToTheSameVersion() = runBlocking {
        val workspace = open()
        val index = ProjectIndex(workspace.snapshot)
        val group = index.group(Area.CONFIG)
        val file = index.file("other/palette.json")
        val query = ProjectIndex(workspace.snapshot, listOf(group, file))
        val result = DemoModel(false).stream("largest", query).toList().joinToString("")
        assertEquals(2, query.count)
        assertTrue(result.contains("settings/palette.json"))
        assertFalse(result.contains("big.bin"))
        assertFalse(result.contains("secret"))
        assertEquals(listOf(index.file("settings/palette.json")), query.evidence)
        assertEquals(index.members(Area.CONFIG).map { it.ref.path }, query.list().map { it.path })
        assertEquals(index.areas, index.outline().map { it.first })
        assertEquals(index.areas.map(index::group), index.evidence)
        assertEquals(0L, workspace.stats().bytesRead)
        workspace.close()
    }
}
