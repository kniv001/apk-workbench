package io.github.kniv001.apkworkbench.core.edit

import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.resources.*
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import io.github.kniv001.apkworkbench.core.workspace.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

class MethodEditsTest {
    @get:Rule val dir = TemporaryFolder()
    private val base = File("src/androidTest/assets/method-probe.apk")
    private val path = "apk/classes2.dex"
    private val cls = "Ldev/kniv001/workbench/methodprobe/Calculator;"
    private val score = methodKey(cls, "score(I)I")
    private val other = methodKey(cls, "score()I")
    private val title = methodKey(cls, "title()Ljava/lang/String;")
    private val before = ".locals 0\nadd-int/lit8 p0, p0, 2\nreturn p0"
    private val after = ".locals 1\nmul-int/lit8 v0, p0, 3\nadd-int/lit8 v0, v0, 1\nreturn v0"
    private val original get() = File(dir.root, "baseline.apk")

    private fun sample(input: File = base, run: Editing.() -> Unit) {
        val project = Project("probe", "apk:method")
        input.copyTo(original)
        val source = ApkSource.mount(project.sourceKey, { ApkHandle(original.inputStream(), "test") },
            dir.root, project.id) { false }
        val store = object : EditStore {
            var book: EditBook? = null
            override fun update(scope: EditScope, operation: (EditBook) -> EditBook): EditBook =
                operation(book ?: EditBook(scope)).also { it.verify(); book = it }
        }
        ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace.use { Editing(it, store).run() }
        assertArrayEquals(input.readBytes(), original.readBytes())
    }

    private fun Editing.inspect(key: String = score) = resources.inspect(load(), path, key).draft
    private fun Editing.stage(key: String = score, body: String = after) = checkpoint(inspect(key), body).drafts.last()
    private fun Editing.output(): File {
        val book = load()
        val report = candidate(book.head, dir.root)
        assertEquals(listOf("classes2.dex"), report.changed)
        val file = dir.root.resolve(book.scope.binding + ".apk")
        assertEquals(report, verifyCandidate(original, file, book.compiled))
        return file
    }
    private fun failure(issue: EditIssue, run: () -> Unit) {
        assertEquals(issue, assertThrows(EditFailure::class.java) { run() }.issue)
    }

    @Test fun newBodyCanGrowAndReopenWithoutChangingAnOverloadOrPrimaryDex() = sample {
        assertEquals(before, inspect().text)
        val draft = stage()
        assertEquals(before, inspect().text)
        val review = preflight(draft)
        val version = commit(review)
        assertEquals(version, commit(review))
        assertEquals(after, inspect().text)
        assertEquals(".locals 1\nconst/16 v0, 42\nreturn v0", inspect(other).text)
        val apk = output()
        ZipFile(apk).use { out ->
            val leaves = readMethods(out.part("classes2.dex"), setOf(score, other))
            assertEquals(after, leaves.getValue(score).text)
            assertEquals(inspect(other).text, leaves.getValue(other).text)
            ZipFile(original).use { src ->
                assertArrayEquals(src.part("classes.dex"), out.part("classes.dex"))
                assertFalse(src.part("classes2.dex").contentEquals(out.part("classes2.dex")))
            }
        }
        val pending = stage(other, inspect(other).text.replace("42", "35"))
        val stale = preflight(pending)
        val head = load().head
        move(head, false)
        assertEquals(before, inspect().text)
        failure(EditIssue.STALE) { candidate(head, dir.root) }
        move(load().head, true)
        failure(EditIssue.STALE) { commit(stale) }
        assertEquals(after, inspect().text)
        assertEquals(digest(apk.readBytes()), digest(output().readBytes()))
    }

    @Test fun methodAndResourceChangesShareOneVerifiedCandidate() {
        val mixed = dir.newFile()
        ZipOutputStream(mixed.outputStream()).use { out ->
            ZipFile("src/androidTest/assets/edit-probe.apk").use { resource ->
                for (entry in resource.entries().asSequence()) {
                    if (entry.name.endsWith(".dex")) continue
                    out.putNextEntry(ZipEntry(entry.name))
                    resource.getInputStream(entry).use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
            ZipFile(base).use { methods ->
                for (name in listOf("classes.dex", "classes2.dex")) {
                    out.putNextEntry(ZipEntry(name))
                    out.write(methods.part(name))
                    out.closeEntry()
                }
            }
        }
        sample(mixed) {
            val size = ZipFile(original).use { zip -> ResourceSet(zip, emptyList()).table.entries.single {
                it.name == "notification_action_icon_size"
            }.editKey()!! }
            val resource = resources.inspect(load(), TABLE_FILE, size).draft
            commit(preflight(checkpoint(resource, "28dp").drafts.single()))
            commit(preflight(stage()))
            stage(other, inspect(other).text.replace("42", "41"))
            val book = load()
            val verified = candidate(book.head, dir.root)
            assertEquals(setOf("classes2.dex", "resources.arsc"), verified.changed.toSet())
            ZipFile(dir.root.resolve(book.scope.binding + ".apk")).use { zip ->
                val table = ResourceSet(zip, emptyList()).table
                assertEquals("28dp", table.entries.single { it.editKey() == size }.value.editText())
                val leaves = readMethods(zip.part("classes2.dex"), setOf(score, other))
                assertEquals(after, leaves.getValue(score).text)
                assertEquals(inspect(other).text, leaves.getValue(other).text)
            }
        }
    }

    @Test fun multipleTargetsAndStringPoolReordering() = sample {
        commit(preflight(stage()))
        val label = ".locals 1\nconst-string v0, \"AAA 新标题, 版本 2\"\nreturn-object v0"
        commit(preflight(stage(title, label)))
        commit(preflight(stage(body = after.replace(", 3", ", 4"))))
        ZipFile(output()).use {
            val values = readMethods(it.part("classes2.dex"), setOf(title, score, other))
            assertEquals(label, values.getValue(title).text)
            assertEquals(inspect().text, values.getValue(score).text)
            assertEquals(inspect(other).text, values.getValue(other).text)
        }
    }

    @Test fun rejectsBadCodeButKeepsTheDraftAndRejectsStaleReview() = sample {
        var draft = stage()
        val review = preflight(draft)
        for (bad in listOf(".locals 1\nreturn v0", ".locals 1\nconst/4 v0, 8\nreturn v0",
            ".locals 0\nreturn p1", ".locals 0\nreturn-object p0", ".locals 0\nreturn-void",
            ".locals 0\nreturn p0\nreturn p0", ".locals 0\ngoto :x\nreturn p0",
            ".locals 1\nadd-int v0, v0, p0\nreturn v0", ".locals 16\nreturn p0",
            ".locals 0\nconst-string p0, \"ok\"\nreturn p0", after.replace("mul-int", "sub-int"))) {
            draft = checkpoint(draft, bad).drafts.single()
            failure(EditIssue.INSTRUCTIONS) { preflight(draft) }
            assertEquals(draft, load().drafts.single())
        }
        failure(EditIssue.STALE) { commit(review) }
        assertTrue(load().versions.isEmpty())
        failure(EditIssue.UNCHANGED) { preflight(checkpoint(draft, before + "\n").drafts.single()) }
    }

    @Test fun rejectsAmbiguousOrUnsupportedTargetsAndInvalidChecksums() = sample {
        for (sig in listOf("score", "score(I)V", "external()I", "<init>()V", "choose(I)I")) {
            failure(EditIssue.METHOD) { inspect(methodKey(cls, sig)) }
        }
        for (name in listOf("classes.dex", "classes02.dex", "assets/classes2.dex")) {
            failure(EditIssue.METHOD) { resources.inspect(load(), "apk/$name", score) }
        }
        val old = ZipFile(original).use { it.part("classes2.dex") }
        old[8] = (old[8].toInt() xor 1).toByte()
        failure(EditIssue.METHOD) { readMethods(old, setOf(score)) }
        val draft = stage()
        failure(EditIssue.METHOD) { buildCandidate(original, dir.newFile(), listOf(draft, draft)) }
    }

    @Test fun detectsValidButUnexpectedCodeAndExtraEditsWithCorrectDexChecksums() = sample {
        val one = stage()
        val two = stage(other, inspect(other).text.replace("42", "41"))
        val expected = listOf(one)
        val wrong = dir.newFile()
        buildCandidate(original, wrong, listOf(one.copy(text = after.replace(", 3", ", 4"))))
        failure(EditIssue.CANDIDATE) { verifyCandidate(original, wrong, expected) }
        buildCandidate(original, wrong, listOf(one, two))
        failure(EditIssue.CANDIDATE) { verifyCandidate(original, wrong, expected) }
    }
}
