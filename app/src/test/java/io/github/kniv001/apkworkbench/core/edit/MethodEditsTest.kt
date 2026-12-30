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

    private val flow = File("src/androidTest/assets/flow-probe.apk")
    private val owner = "Ldev/kniv001/workbench/flowprobe/Calculator;"
    private val choose = methodKey(owner, "choose(I)I")
    private val branch = ".locals 1\nif-lez p0, :low\ninvoke-static {p0}, $owner->twice(I)I\n" +
        "move-result v0\ngoto :end\n:low\nneg-int v0, p0\n:end\nreturn v0"

    @Test fun readsExistingCallsAndRebuildsBranchesThroughHistory() = sample(flow) {
        val before = inspect(choose).text
        assertTrue(before.contains("if-gez p0, :L3"))
        assertTrue(before.contains("invoke-static {p0}, $owner->score(I)I"))
        val initial = inspect(methodKey(owner, "both(I)I")).text
        assertTrue(initial.contains("invoke-virtual {p0, p1}"))
        assertTrue(initial.contains("invoke-direct {p0, p1}"))
        val saved = stage(choose, branch)
        commit(preflight(saved))
        val canonical = branch.replace(":low", ":L4").replace(":end", ":L5")
        val renamed = stage(choose, canonical)
        failure(EditIssue.UNCHANGED) { preflight(renamed) }
        val prior = load().head
        move(prior, false)
        assertEquals(before, inspect(choose).text)
        move(load().head, true)
        assertEquals(branch, inspect(choose).text)
        ZipFile(output()).use { zip ->
            val both = methodKey(owner, "both(I)I")
            val parsed = readMethods(zip.part("classes2.dex"), setOf(choose, both))
            assertEquals(canonical, parsed.getValue(choose).text)
            assertEquals(initial, parsed.getValue(both).text)
        }
    }

    @Test fun allConditionsAndJumpWidthsRoundTripWithLoopAndSeveralReturns() = sample(flow) {
        for (op in listOf("eq", "ne", "lt", "ge", "gt", "le")) {
            for (reg in listOf("z p0", " v0, p0")) {
                val body = ".locals 1\nconst/4 v0, 0\nif-$op$reg, :L3\nreturn v0\n:L3\nreturn p0"
                val draft = stage(choose, body)
                commit(preflight(draft))
                ZipFile(output()).use { zip ->
                    assertEquals(body, readMethods(zip.part("classes2.dex"), setOf(choose)).getValue(choose).text)
                }
            }
        }
        for (op in listOf("goto", "goto/16", "goto/32")) {
            val loop = ".locals 1\nconst/4 v0, 0\n:L1\nif-lez p0, :L5\nadd-int/2addr v0, p0\n" +
                "add-int/lit8 p0, p0, -1\n$op :L1\n:L5\nreturn v0"
            commit(preflight(stage(choose, loop)))
            ZipFile(output()).use { zip ->
                assertEquals(loop, readMethods(zip.part("classes2.dex"), setOf(choose)).getValue(choose).text)
            }
        }
    }

    @Test fun staticVirtualDirectRangeAndObjectResultsKeepTheirSignatures() = sample(flow) {
        val both = methodKey(owner, "both(I)I")
        val title = methodKey(owner, "title()Ljava/lang/String;")
        val body = ".locals 1\ninvoke-virtual/range {p0 .. p1}, $owner->next(I)I\nmove-result p1\n" +
            "invoke-direct {p0, p1}, $owner->prior(I)I\nmove-result v0\nreturn v0"
        val label = ".locals 1\nconst-string v0, \"hello\"\ninvoke-static {v0}, $owner->echo(Ljava/lang/String;)Ljava/lang/String;\n" +
            "move-result-object v0\nreturn-object v0"
        val zero = ".locals 1\ninvoke-static {}, $owner->noop()V\ninvoke-static {}, $owner->score()I\nmove-result v0\nreturn v0"
        val expected = mapOf(both to body, title to label, choose to zero)
        for ((key, text) in expected) commit(preflight(stage(key, text)))
        ZipFile(output()).use { zip ->
            val actual = readMethods(zip.part("classes2.dex"), expected.keys, rewritten = true)
            assertEquals(expected, actual.mapValues { it.value.text })
        }
    }

    @Test fun rejectsInvalidEdgesMergesAndLoopCarriedTypesWithoutCommitting() = sample(flow) {
        var draft = stage(choose, branch)
        for ((fault, bad) in listOf(
            CodeFault.TARGET to branch.replace(":low\nneg", ":end\nneg"),
            CodeFault.TARGET to branch.replace("goto :end", "goto :missing"),
            CodeFault.TARGET to ".locals 0\n:loop\ngoto :loop",
            CodeFault.TARGET to branch.replace("move-result v0", ":result\nmove-result v0").replace("goto :end", "goto :result"),
            CodeFault.FLOW to ".locals 0\ngoto :ok\nreturn p0\n:ok\nreturn p0",
            CodeFault.FLOW to ".locals 0\nif-lez p0, :exit\ngoto :exit\n:exit\nneg-int p0, p0",
            CodeFault.FLOW to ".locals 0\nif-lez p0, :exit\n:loop\nneg-int p0, p0\ngoto :loop\n:exit\nreturn p0",
            CodeFault.TYPE to ".locals 1\nif-eqz p0, :join\nconst/4 v0, 1\n:join\nreturn v0",
            CodeFault.TYPE to branch.replace("neg-int v0, p0", "const-string v0, \"bad\""),
            CodeFault.TYPE to ".locals 1\nconst/4 v0, 1\n:loop\nif-eqz p0, :exit\nconst-string v0, \"x\"\ngoto :loop\n:exit\nreturn v0",
        )) {
            draft = checkpoint(draft, bad).drafts.single()
            val error = assertThrows(EditFailure::class.java) { preflight(draft) }
            assertEquals(bad, fault, error.diagnostic?.fault)
            assertTrue(error.diagnostic!!.line > 0)
            assertEquals(draft, load().drafts.single())
        }
        assertTrue(load().versions.isEmpty())
    }

    @Test fun checksReceiverDispatchArgumentsAndResultAdjacency() = sample(flow) {
        for (bad in listOf(
            branch.replace("twice", "unknown"), branch.replace("twice", "next"),
            branch.replace("twice(I)I", "external()I").replace("{p0}", "{}"),
            branch.replace("twice(I)I", "score()I"), branch.replace("{p0}", "{v0}"),
            branch.replace("invoke-static", "invoke-virtual"), branch.replace("invoke-static", "invoke-direct"),
            branch.replace("move-result", "move-result-object"),
            branch.replace("move-result", "const/4 v0, 0\nmove-result"),
            branch.replace("{p0}, $owner->twice(I)I", "{}, $owner->noop()V"),
            branch.replace("if-lez", "move-result v0\nif-lez"),
            branch.replace("invoke-static", "const-string p0, \"x\"\ninvoke-static"),
            branch.replace("invoke-static {p0}", "invoke-static/range {p0 .. v0}"),
        )) {
            val draft = stage(choose, bad)
            failure(EditIssue.INSTRUCTIONS) { preflight(draft) }
            discard(draft)
        }
        val both = methodKey(owner, "both(I)I")
        val original = inspect(both).text
        for (bad in listOf(original.replace("p0, p1", "p1, p0"),
            original.replace("invoke-direct", "invoke-virtual"), original.replace("invoke-virtual", "invoke-direct"))) {
            failure(EditIssue.INSTRUCTIONS) { preflight(stage(both, bad)) }
        }
    }

    @Test fun verifiesRealBranchDestinationsAndCallTargetsAfterReopening() = sample(flow) {
        val planned = stage(choose, branch)
        val wrong = dir.newFile()
        for (bad in listOf(branch.replace("twice", "score"), branch.replace("if-lez", "if-ltz"),
            branch.replace("goto :end", "goto :low"))) {
            buildCandidate(original, wrong, listOf(planned.copy(text = bad)))
            failure(EditIssue.CANDIDATE) { verifyCandidate(original, wrong, listOf(planned)) }
        }
        val bytes = ZipFile(original).use { it.part("classes2.dex") }
        val p = Project("malformed", "dex:malformed")
        val at = ReadWorkspace.open(p, MemorySource(p.sourceKey, mapOf("classes2.dex" to bytes))).use { ws ->
            val dex = io.github.kniv001.apkworkbench.core.dex.DexReader(ws, ws.snapshot.entries.single())
            dex.detail(0).members.single { it.signature == "choose(I)I" }.codeOffset
        }
        // Corrupt only the branch destination, outs_size or method ID and recompute both DEX checksums.
        for ((offset, value) in listOf(18 to 1, 18 to 5, 18 to 7, 18 to 9, 18 to 65535, 4 to 0, 26 to 65535)) {
            val edited = bytes.copyOf()
            val buffer = java.nio.ByteBuffer.wrap(edited).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            buffer.putShort(at + offset, value.toShort())
            java.security.MessageDigest.getInstance("SHA-1").apply { update(edited, 32, edited.size - 32) }
                .digest().copyInto(edited, 12)
            buffer.putInt(8, java.util.zip.Adler32().apply { update(edited, 12, edited.size - 12) }.value.toInt())
            failure(EditIssue.METHOD) { readMethods(edited, setOf(choose)) }
        }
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
        for (sig in listOf("score", "score(I)V", "external()I", "<init>()V")) {
            failure(EditIssue.METHOD) { inspect(methodKey(cls, sig)) }
        }
        assertTrue(inspect(methodKey(cls, "choose(I)I")).text.contains("if-gez"))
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
