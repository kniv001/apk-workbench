package io.github.kniv001.apkworkbench.core.dex

import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Test

class CrossDexTest {
    @org.junit.Before fun requireBrowser() {
        org.junit.Assume.assumeTrue(io.github.kniv001.apkworkbench.BuildConfig.DEX_BROWSER)
    }

    private val files = ZipFile(File("src/androidTest/assets/links-probe.apk")).use { zip ->
        listOf("classes.dex", "classes2.dex", "classes3.dex").associateWith { name ->
            zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
        }.toMutableMap()
    }
    private fun workspace() = ReadWorkspace.open(Project("own", "test"), MemorySource("test", files))

    @Test fun searchPreservesFileLocalIdsAndFollowsExactOverloadAndField() {
        workspace().use { ws ->
            val index = ProjectIndex(ws.snapshot)
            val cat = DexCatalog(ws, index.dexFiles)
            val source = cat.files.single { it.ref.path == "classes2.dex" }
            val reader = DexReader(ws, source)
            val def = reader.detail(0)
            val caller = def.members.single { it.signature == "linked()I" }
            val links = reader.smali(caller).lineSequence().mapNotNull { DexSymbol.instruction(it) }.toList()
            assertEquals(listOf("VALUE:I", "scale(I)I"), links.map { it.signature })
            for (ref in links) {
                val table = if (ref.method) DexIndex.METHOD else DexIndex.FIELD
                var cursor: DexCursor? = DexCursor()
                val paths = mutableListOf<String>()
                while (cursor != null) {
                    val result = cat.page(table, ref.text, cursor, 1)
                    for (hit in result.batch.hits) {
                        paths += result.entry.ref.path
                        val resolved = cat.resolve(result.entry, DexMemberId(ref.method, hit.id))
                        assertEquals(Resolution.FOUND, resolved.status)
                        val target = resolved.unique!!
                        assertEquals("classes3.dex", target.entry.ref.path)
                        val actual = DexReader(ws, target.entry).detail(target.owner)
                        assertTrue(actual.members.any {
                            it.method == ref.method && it.index == target.member!!.index && it.signature == ref.signature
                        })
                        assertEquals(ref.owner, actual.owner.descriptor)
                        assertTrue(index.accepts(index.member(target)))
                    }
                    cursor = result.next
                }
                assertEquals(listOf("classes2.dex", "classes3.dex"), paths)
            }
        }
    }

    @Test fun scopeSnapshotAndInvalidCursorsCannotBeBypassed() {
        workspace().use { ws ->
            val full = ProjectIndex(ws.snapshot)
            val scope = ProjectIndex(ws.snapshot, listOf(full.file("classes2.dex")))
            val cat = DexCatalog(ws, scope.dexFiles)
            val source = cat.files.single()
            val id = DexReader(ws, source).search(DexIndex.FIELD, "VALUE", 0).hits.single().id
            assertEquals(Resolution.MISSING, cat.resolve(source, DexMemberId(false, id)).status)
            assertThrows(DexFailure::class.java) { cat.resolve(full.dexFiles.last(), DexMemberId(false, id)) }
            assertThrows(DexFailure::class.java) { cat.page(DexIndex.CLASS, "", DexCursor(1)) }
            assertThrows(DexFailure::class.java) { cat.page(DexIndex.CLASS, "", DexCursor(0, Int.MAX_VALUE)) }
            assertEquals(Problem.CANCELLED, assertThrows(WorkspaceException::class.java) {
                cat.resolve(source, DexMemberId(false, id)) { true }
            }.problem)
            files["classes3.dex"] = files.getValue("classes3.dex").clone().also { it[0] = 0 }
            assertEquals(Problem.CHANGED, assertThrows(WorkspaceException::class.java) {
                cat.page(DexIndex.METHOD, "scale", DexCursor())
            }.problem)
        }
    }

    @Test fun ambiguousOrUnreadableSiblingsNeverAutoSelect() {
        for (duplicate in listOf(true, false)) {
            files["classes4.dex"] = if (duplicate) files.getValue("classes3.dex") else byteArrayOf(1, 2, 3)
            workspace().use { ws ->
                val cat = DexCatalog(ws, ProjectIndex(ws.snapshot).dexFiles)
                val source = cat.files.single { it.ref.path == "classes2.dex" }
                val field = DexReader(ws, source).search(DexIndex.FIELD, "VALUE", 0).hits.single()
                val result = cat.resolve(source, DexMemberId(false, field.id))
                assertEquals(if (duplicate) Resolution.AMBIGUOUS else Resolution.PARTIAL, result.status)
                assertNull(result.unique)
                assertEquals(if (duplicate) 2 else 1, result.matches.size)
                assertEquals(!duplicate, cat.page(DexIndex.METHOD, "scale", DexCursor(3)).unavailable)
            }
        }
    }

    @Test fun fileBudgetStillIncludesTheSelectedDefinitionButPreventsAutoJump() {
        repeat(32) { files["a$it.dex"] = files.getValue("classes.dex") }
        workspace().use { ws ->
            val index = ProjectIndex(ws.snapshot)
            val selected = index.dexFiles.single { it.ref.path == "classes3.dex" }
            val cat = DexCatalog(ws, index.dexFiles.filterNot { it == selected } + selected)
            val id = DexReader(ws, selected).search(DexIndex.FIELD, "VALUE:I", 0).hits.single().id
            val result = cat.resolve(selected, DexMemberId(false, id))
            assertEquals(Resolution.PARTIAL, result.status)
            assertNull(result.unique)
            assertEquals(selected, result.matches.single().entry)
        }
    }

    @Test fun stringLiteralsCommentsAndNonMemberInstructionsDoNotBecomeLinks() {
        assertNull(DexSymbol.instruction("const-string v0, \"Lfoo;->bar:I\""))
        assertNull(DexSymbol.instruction("# sget v0, Lfoo;->bar:I"))
        assertNull(DexSymbol.instruction("invoke-static {}, invalid"))
        assertEquals("bar:I", DexSymbol.instruction("iput v0, v1, Lfoo;->bar:I")!!.signature)
        assertEquals("run()V", DexSymbol.instruction("invoke-virtual/range {v0 .. v1}, Lfoo;->run()V")!!.signature)
    }
}
