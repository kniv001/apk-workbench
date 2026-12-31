package io.github.kniv001.apkworkbench.core.dex

import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import java.io.File
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Test

class DexUsagesTest {
    @org.junit.Before fun requireBrowser() {
        org.junit.Assume.assumeTrue(io.github.kniv001.apkworkbench.BuildConfig.DEX_BROWSER)
    }

    private val files = ZipFile(File("src/androidTest/assets/links-probe.apk")).use { zip ->
        listOf("classes.dex", "classes2.dex", "classes3.dex").associateWith { name ->
            zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
        }.toMutableMap()
    }
    private fun workspace() = ReadWorkspace.open(Project("own", "test"), MemorySource("test", files))

    private fun ReadWorkspace.query(method: Boolean, signature: String): DexUsages {
        val files = ProjectIndex(snapshot).dexFiles
        val target = files.single { it.ref.path == "classes3.dex" }
        val member = DexReader(this, target).detail(0).members.single { it.signature == signature }
        return DexUsages(DexCatalog(this, files), target, DexMemberId(method, member.index))
    }

    private fun DexUsages.all(limit: Int): List<DexUsage> = buildList {
        var cursor: UsageCursor? = UsageCursor()
        val seen = mutableSetOf<UsageCursor>()
        while (cursor != null) {
            check(seen.add(cursor))
            assertEquals(cursor, UsageCursor.parse(cursor.token))
            val page = page(cursor, limit)
            assertEquals(0, page.skipped)
            addAll(page.hits)
            cursor = page.next
        }
    }

    @Test fun actualInvokeOffsetsSurvivePagingAndMapToDifferentLines() {
        workspace().use { ws ->
            val scan = ws.query(true, "scale(I)I")
            val usages = scan.all(1)
            assertEquals(scan.all(24), usages)
            assertEquals(3, usages.size)
            assertTrue(usages.all { it.address.entry.ref.path == "classes2.dex" && it.opcode == "invoke-static" })
            val update = usages.filter { it.caller.endsWith("->update(I)I") }
            assertEquals(2, update.size)
            val lines = update.map { usage ->
                val addr = usage.address
                val dex = DexReader(ws, addr.entry)
                val caller = dex.detail(addr.owner).members.single { it.method && it.index == addr.member!!.index }
                val marker = SmaliMarker(addr.site!!)
                val text = dex.smali(caller, marker = marker)
                assertEquals(dex.smali(caller), text)
                assertTrue(text.lines()[marker.line].contains("Worker;->scale(I)I"))
                marker.line
            }
            assertTrue(lines[0] < lines[1])
            assertTrue(ws.query(true, "scale(J)J").all(1).single().caller.endsWith("other(J)J"))
        }
    }

    @Test fun fieldAccessAndCallersAreDistinctFromStringsAndMethodIds() {
        workspace().use { ws ->
            val fields = ws.query(false, "VALUE:I").all(1)
            assertEquals(2, fields.count { it.address.site!!.kind == UsageKind.READ && it.opcode == "sget" })
            assertEquals(2, fields.count { it.address.site!!.kind == UsageKind.WRITE && it.opcode == "sput" })
            assertTrue(fields.single { it.address.entry.ref.path == "classes3.dex" }.caller.endsWith("<clinit>()V"))
            assertEquals(listOf("iget", "iput"), ws.query(false, "count:I").all(1).map { it.opcode })
        }
    }

    @Test fun payloadAndOperandBytesAreNeverInstructions() {
        fun body(vararg words: Int) = DexBody(2, 0, 1, words.size, words.toList(), 0, 0)
        val field = DexMemberId(false, 1)
        val data = body(0x26, 4, 0, 0x0e, 0x300, 2, 2, 0, 0x60, 1)
        assertTrue(data.uses("038", field, 8, 4) { false }.isEmpty())
        val constant = body(0x14, 0x60, 1, 0x60, 1, 0x0e)
        assertEquals(3, constant.uses("038", field, 1, 4) { false }.single().first.pc)
        assertThrows(DexFailure::class.java) { body(0x60).uses("038", field, 0, 1) { false } }
        val range = body(0x0177, 5, 0, 0x0e)
        assertEquals("invoke-static/range", range.uses("038", DexMemberId(true, 5), 0, 1) { false }.single().second)
    }

    @Test fun rejectsAmbiguityUnscopedCallersCancelledStaleAndForgedPositions() {
        workspace().use { ws ->
            val index = ProjectIndex(ws.snapshot)
            val target = index.dexFiles.single { it.ref.path == "classes3.dex" }
            val scan = ws.query(true, "scale(I)I")
            val id = scan.resolution.unique!!.member!!
            assertTrue(DexUsages(DexCatalog(ws, listOf(target)), target, id).all(1).isEmpty())
            assertThrows(DexFailure::class.java) { scan.page(UsageCursor(9)) }
            assertNull(UsageCursor.parse("0:0:0:-1"))
            assertNull(UsageCursor.parse("0:0:0:16384"))
            assertEquals(Problem.CANCELLED, assertThrows(WorkspaceException::class.java) {
                scan.page(UsageCursor()) { true }
            }.problem)
            files["classes4.dex"] = files.getValue("classes3.dex")
            assertEquals(Problem.CHANGED, assertThrows(WorkspaceException::class.java) {
                scan.page(UsageCursor())
            }.problem)
        }
        workspace().use { ws ->
            val scan = ws.query(false, "VALUE:I")
            assertEquals(Resolution.AMBIGUOUS, scan.resolution.status)
            assertThrows(DexFailure::class.java) { scan.page(UsageCursor()) }
        }
    }
}
