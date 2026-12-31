package io.github.kniv001.apkworkbench.core.edit

import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.resources.*
import io.github.kniv001.apkworkbench.core.workspace.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class CompiledEditsTest {
    @get:Rule val dir = TemporaryFolder()
    private val original = File("src/androidTest/assets/edit-probe.apk")
    private val xml = "apk/res/layout/first.xml"
    private val key = "notification_action_icon_size"
    private val id = 0x7f040000
    private val baseline = ZipFile(original).use { ResourceSet(it, emptyList()).table }
    private val width = ZipFile(original).use { zip ->
        binaryXml(zip.part(xml.drop(4))).attributes.single { it.name == "layout_width" }.editKey(baseline)!!
    }
    private val size = baseline.entries.single { it.name == key }.editKey()!!

    private fun runEdit(block: Editing.(File) -> Unit) {
        val apk = original.copyTo(File(dir.root, "base.apk"))
        val project = Project("probe", "apk:demo")
        val source = ApkSource.mount(project.sourceKey, { ApkHandle(apk.inputStream(), "base") }, dir.root, project.id) { false }
        val memory = object : EditStore {
            var book: EditBook? = null
            override fun update(scope: EditScope, operation: (EditBook) -> EditBook): EditBook {
                return operation(book ?: EditBook(scope)).also { it.verify(); book = it }
            }
        }
        ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace.use { ws ->
            Editing(ws, memory).block(apk)
        }
    }

    private fun Editing.stage(path: String, field: String, text: String) =
        checkpoint(resources.inspect(load(), path, field).draft, text).drafts.last()

    private fun Editing.output(): File {
        val book = load()
        val report = candidate(book.head, dir.root)
        return File(dir.root, book.scope.binding + ".apk").also { assertEquals(report.sha256, digest(it.readBytes())) }
    }

    private fun values(apk: File): List<String> = ZipFile(apk).use { zip ->
        val table = resourceTable(zip.part("resources.arsc"))
        listOf("first", "second").flatMap { layout ->
            val node = binaryXml(zip.part("res/layout/$layout.xml"))
            listOf("layout_width", "layout_height").map { name ->
                val value = node.attr(name)!!
                (value.reference?.let { table.select(it, 320, 35).value } ?: value).editText()
            }
        }
    }

    @Test fun twoDraftsDifferentEffectsAndNoOriginalMutation() = runEdit { apk ->
        val local = stage(xml, width, "28dp")
        val a = preflight(local)
        val shared = stage(TABLE_FILE, size, "28dp")
        val b = preflight(shared)
        assertEquals(4, resources.inspect(load(), TABLE_FILE, size).references.size)
        commit(b)
        val output = output()
        assertEquals(List(4) { "28dp" }, values(output))
        assertEquals(EditIssue.STALE, assertThrows(EditFailure::class.java) { commit(a) }.issue)
        move(load().head, false)
        assertEquals("32dp", resources.inspect(load(), TABLE_FILE, size).draft.text)
        assertEquals(List(4) { "28dp" }, values(output))
        assertThrows(EditFailure::class.java) { commit(a) }
        commit(preflight(fork(local, load().head).drafts.last()))
        assertEquals(listOf("28dp", "32dp", "32dp", "32dp"), values(output()))
        assertEquals(3, resources.inspect(load(), TABLE_FILE, size).references.size)
        assertArrayEquals(original.readBytes(), apk.readBytes())
    }

    @Test fun combinesIndependentFieldsAndKeepsUnselectedDensity() = runEdit {
        commit(preflight(stage(xml, width, "27.5dp")))
        commit(preflight(stage(TABLE_FILE, size, "30dp")))
        val color = baseline.entries.single { it.name == "accent" }.editKey()!!
        commit(preflight(stage(TABLE_FILE, color, "#ff336699")))
        val image = baseline.select(0x7f010000, 160, 35).editKey()!!
        commit(preflight(stage(TABLE_FILE, image, "res/green")))
        val file = output()
        assertEquals(listOf("27.5dp", "30dp", "30dp", "30dp"), values(file))
        ZipFile(file).use { zip ->
            val table = resourceTable(zip.part("resources.arsc"))
            assertEquals("res/green", table.select(0x7f010000, 160, 35).value.text)
            assertEquals("res/blue", table.select(0x7f020000, 160, 35).value.text)
            assertEquals(baseline.select(0x7f010000, 320, 35), table.select(0x7f010000, 320, 35))
            assertEquals("#ff336699", table.select(0x7f030000, 320, 35).value.label)
        }
    }

    @Test fun wrongValuesOrOffsetsCannotBecomeChanges() = runEdit {
        for (bad in listOf("28", "1.2dp", "9000000dp", "12%", "#ffffffff", "../path", "32dp")) {
            val draft = stage(TABLE_FILE, size, bad)
            assertThrows(EditFailure::class.java) { preflight(draft) }
            discard(draft)
        }
        val invalid = stage(xml, width, "28dp").copy(field = "android:layout_width #8")
        assertThrows(EditFailure::class.java) { preflight(invalid) }
        assertTrue(load().versions.isEmpty())
    }

    @Test fun independentReadRejectsOtherPayloadEvenWithSameSizeAndOldOutputSurvives() = runEdit { originalCopy ->
        commit(preflight(stage(TABLE_FILE, size, "28dp")))
        val valid = output()
        val saved = valid.readBytes()
        val extra = stage(xml, width, "20dp")
        val wrong = dir.newFile("wrong.apk")
        buildCandidate(originalCopy, wrong, load().compiled + extra)
        assertThrows(EditFailure::class.java) { verifyCandidate(originalCopy, wrong, load().compiled) }
        val another = stage(TABLE_FILE, baseline.entries.single { it.name == "accent" }.editKey()!!, "#FF000000")
        buildCandidate(originalCopy, wrong, load().compiled + another)
        assertThrows(EditFailure::class.java) { verifyCandidate(originalCopy, wrong, load().compiled) }
        originalCopy.writeBytes(originalCopy.readBytes().apply { this[32] = (this[32].toInt() xor 1).toByte() })
        assertThrows(Exception::class.java) { candidate(load().head, dir.root) }
        assertArrayEquals(saved, valid.readBytes())
    }

    @Test fun combinedTableAndXmlPreflightVerifiesEveryTargetAndNeverPublishesHalf() = runEdit { apk ->
        val a = stage(TABLE_FILE, size, "28dp")
        val bad = stage(xml, width, "not a dimension")
        assertEquals(EditIssue.RESOURCE, assertThrows(EditFailure::class.java) { preflight(listOf(a, bad)) }.issue)
        assertTrue(load().versions.isEmpty())
        assertEquals(listOf(a, bad), load().drafts)
        val b = checkpoint(bad, "24dp").drafts.last()
        val height = ZipFile(apk).use {
            binaryXml(it.part(xml.drop(4))).attributes.single { attr -> attr.name == "layout_height" }.editKey(baseline)!!
        }
        val c = stage(xml, height, "26dp")
        val ticket = preflight(listOf(b, c, a))
        assertEquals(3, commit(ticket).changes.size)
        assertEquals(listOf("24dp", "26dp", "28dp", "28dp"), values(output()))
        move(load().head, false)
        assertTrue(load().overlay.isEmpty())
        move(load().head, true)
        assertEquals(listOf("24dp", "26dp", "28dp", "28dp"), values(output()))
        assertEquals(List(4) { "32dp" }, values(apk))
    }
}
