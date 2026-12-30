package io.github.kniv001.apkworkbench.core.edit

import com.android.tools.smali.dexlib2.dexbacked.DexBackedDexFile
import com.android.tools.smali.dexlib2.immutable.ImmutableAnnotation
import com.android.tools.smali.dexlib2.immutable.ImmutableAnnotationElement
import com.android.tools.smali.dexlib2.immutable.ImmutableClassDef
import com.android.tools.smali.dexlib2.immutable.value.ImmutableIntEncodedValue
import io.github.kniv001.apkworkbench.core.dex.DexSection
import com.android.tools.smali.dexlib2.writer.io.MemoryDataStore
import com.android.tools.smali.dexlib2.writer.pool.DexPool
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

    private val dispatch = File("src/androidTest/assets/dispatch-probe.apk")
    private val calculator = "Ldev/kniv001/workbench/dispatchprobe/Calculator;"
    private val worker = "Ldev/kniv001/workbench/dispatchprobe/Worker;"
    private val route = methodKey(calculator, "route(I)J")
    private val routing = """.locals 3
packed-switch p0, 0=:divide, 1=:large, 2=:divide
sparse-switch p0, -3=:small, 99=:ratio
const-wide/16 v0, -5
return-wide v0
:small
const-wide/16 v0, 16
return-wide v0
:large
const-wide v0, 3000000000
invoke-static {v0, v1}, Ldev/kniv001/workbench/dispatchprobe/Worker;->scale(J)J
move-result-wide v0
return-wide v0
:ratio
int-to-double v0, p0
invoke-static/range {v0 .. v1}, Ldev/kniv001/workbench/dispatchprobe/Worker;->scale(D)D
move-result-wide v0
double-to-long v0, v0
return-wide v0
:divide
int-to-long v0, p0
:start
invoke-static {v0, v1}, Ldev/kniv001/workbench/dispatchprobe/Worker;->split(J)J
:end
move-result-wide v0
return-wide v0
:recover
move-exception v2
const-wide/16 v0, -99
return-wide v0
.catch Ljava/lang/ArithmeticException; {:start .. :end} :recover"""

    @Test fun decodesD8SwitchAndCatchAndReopensBothOverloadsAfterHistory() = sample(dispatch) {
        val baseline = inspect(route).text
        val legacy = methodKey(calculator, "legacy(I)J")
        val keys = methodKey(calculator, "keys(I)I")
        val caught = inspect(legacy).text
        assertTrue(caught.contains(".catch Ljava/lang/ArithmeticException;"))
        assertTrue(caught.contains("$worker->split(J)J"))
        val sparse = inspect(keys).text
        assertTrue(sparse.contains("sparse-switch"))
        commit(preflight(stage(route, routing)))
        move(load().head, false)
        assertEquals(baseline, inspect(route).text)
        move(load().head, true)
        assertEquals(routing, inspect(route).text)
        ZipFile(output()).use { zip ->
            val selected = readMethods(zip.part("classes2.dex"), setOf(route, legacy, keys), peers = PeerMethods(zip, path))
            assertEquals(caught, selected.getValue(legacy).text)
            assertEquals(sparse, selected.getValue(keys).text)
            val text = selected.getValue(route).text
            assertTrue(text.contains("packed-switch p0, 0=:L15, 1=:L6, 2=:L15"))
            assertTrue(text.contains("sparse-switch p0, -3=:L4, 99=:L10"))
            assertTrue(text.contains("$worker->scale(J)J"))
            assertTrue(text.contains("$worker->scale(D)D"))
            assertTrue(text.contains(".catch Ljava/lang/ArithmeticException; {:L16 .. :L17} :L19"))
            ZipFile(original).use { source ->
                for (file in listOf("classes.dex", "classes3.dex")) assertArrayEquals(source.part(file), zip.part(file))
            }
        }
    }

    @Test fun roundTripsPairOverlapWideOpsCatchAllRethrowAndSixWordInvoke() = sample(dispatch) {
        val copy = methodKey(calculator, "copy(J)J")
        val ratio = methodKey(calculator, "ratio(D)D")
        val wide = ".locals 4\nmove-wide v0, p0\nmove-wide v1, v0\nconst-wide/32 v3, -40000\n" +
            "mul-long v1, v1, v3\nadd-long/2addr v1, v1\nneg-long v0, v1\nreturn-wide v0"
        val double = ".locals 2\nconst-wide/high16 v0, 4607182418800017408\ndiv-double/2addr p0, v0\n" +
            "neg-double v0, p0\nreturn-wide v0"
        val range = ".locals 6\nint-to-long v0, p0\nint-to-double v2, p0\nconst-wide v4, -9223372036854775808\n" +
            ":L3\ninvoke-static/range {v0 .. v5}, $worker->combine(JDJ)J\n:L4\nmove-result-wide v0\nreturn-wide v0\n" +
            ":L6\nmove-exception p0\nthrow p0\n.catchall {:L3 .. :L4} :L6"
        val expected = mapOf(copy to wide, ratio to double, route to range)
        for ((key, text) in expected) commit(preflight(stage(key, text)))
        ZipFile(output()).use { zip ->
            val methods = readMethods(zip.part("classes2.dex"), expected.keys, true, PeerMethods(zip, path))
            assertEquals(expected, methods.mapValues { it.value.text })
            assertEquals(6, methods.getValue(route).assemble(range).outs)
        }
    }

    @Test fun rejectsInvalidCasesHandlersPairsAndPeersWithoutLosingTheDraft() = sample(dispatch) {
        val badCatch = ".locals 3\n:start\ndiv-int v0, p0, p0\n:end\nint-to-long v0, v0\nreturn-wide v0\n" +
            ":handler\nmove-exception v2\nint-to-long v0, v0\nreturn-wide v0\n.catchall {:start .. :end} :handler"
        var draft = stage(route, routing)
        for ((fault, bad) in listOf(
            CodeFault.SWITCH to routing.replace("1=:large", "0=:large"),
            CodeFault.SWITCH to routing.replace("2=:divide", "4=:divide"),
            CodeFault.SWITCH to routing.replace("99=:ratio", "-4=:ratio"),
            CodeFault.TARGET to routing.replace("99=:ratio", "99=:none"),
            CodeFault.HANDLER to routing.replace("0=:divide", "0=:recover"),
            CodeFault.HANDLER to routing.replace(":start .. :end", ":end .. :start"),
            CodeFault.HANDLER to routing.replace(":start .. :end", ":divide .. :start"),
            CodeFault.HANDLER to routing.replace("ArithmeticException", "String"),
            CodeFault.HANDLER to routing + "\n.catchall {:divide .. :end} :recover",
            CodeFault.HANDLER to routing + "\n.catchall {:start .. :end} :recover\n.catch Ljava/lang/Error; {:start .. :end} :recover",
            CodeFault.TYPE to badCatch,
            CodeFault.WIDE to routing.replace("{v0, v1}", "{v0, v2}"),
            CodeFault.WIDE to routing.replace("int-to-double", "int-to-long"),
            CodeFault.WIDE to routing.replace("const-wide/16 v0, 16", "const-wide/16 v0, 16\nconst/4 v1, 2"),
            CodeFault.WIDE to ".locals 1\nconst-wide/16 p0, 1\nreturn-wide p0",
            CodeFault.RESULT to routing.replace("move-result-wide", "move-result"),
            CodeFault.CALL to routing.replace("scale(J)J", "local(J)J"),
            CodeFault.CALL to routing.replace("scale(J)J", "scale(J)D"),
            CodeFault.CALL to routing.replace("v0 .. v1", "v0 .. v2"),
        )) {
            draft = checkpoint(draft, bad).drafts.single()
            val error = assertThrows(EditFailure::class.java) { preflight(draft) }
            assertEquals(bad, fault, error.diagnostic?.fault)
            assertTrue(error.diagnostic!!.line > 0)
            assertEquals(draft, load().drafts.single())
        }
        assertTrue(load().versions.isEmpty())
    }

    @Test fun rejectsMissingOrDuplicatePeerAndNeverResolvesByDexOrder() = sample(dispatch) {
        val draft = stage(route, routing)
        val candidate = dir.newFile()
        buildCandidate(original, candidate, listOf(draft))
        for (copies in listOf(0, 2)) {
            val other = dir.newFile()
            ZipOutputStream(other.outputStream()).use { out ->
                ZipFile(candidate).use { src ->
                    for (n in 1..2 + copies) {
                        out.putNextEntry(ZipEntry(if (n == 1) "classes.dex" else "classes$n.dex"))
                        out.write(src.part(when (n) {
                            1 -> "classes.dex"
                            2 -> "classes2.dex"
                            else -> "classes3.dex"
                        }))
                        out.closeEntry()
                    }
                }
            }
            ZipFile(other).use { zip ->
                failure(EditIssue.METHOD) {
                    readMethods(zip.part("classes2.dex"), setOf(route), peers = PeerMethods(zip, path))
                }
            }
        }
    }

    @Test fun verifiesRealSwitchArmsExceptionTypesLiteralsAndPeerSymbols() = sample(dispatch) {
        val draft = stage(route, routing)
        val file = dir.newFile()
        for (wrong in listOf(
            routing.replace("2=:divide", "2=:large"),
            routing.replace("-3=:small", "-8=:small"),
            routing.replace("ArithmeticException", "RuntimeException"),
            routing.replace("3000000000", "3000000001"),
            routing.replace("scale(J)J", "split(J)J"),
        )) {
            buildCandidate(original, file, listOf(draft.copy(text = wrong)))
            failure(EditIssue.CANDIDATE) { verifyCandidate(original, file, listOf(draft)) }
        }
    }

    @Test fun rechecksTableAlignmentArmsAndTryBoundariesEvenWhenDexChecksumsMatch() = sample(dispatch) {
        commit(preflight(stage(route, routing)))
        ZipFile(output()).use { zip ->
            val bytes = zip.part("classes2.dex")
            val at = withMethodDex(bytes) { dex -> dex.detail(0).members.single { it.signature == "route(I)J" }.codeOffset }
            val code = at + 16
            val source = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            val table = code + 2 * source.getInt(code + 2)
            val sparse = code + 6 + 2 * source.getInt(code + 8)
            val region = code + source.getInt(at + 12) * 2
            for ((offset, value) in listOf(
                code + 2 to 3, table to 512, table + 2 to 33, table + 8 to 1,
                table + 8 to ((table - code) / 2), sparse + 10 to 65535, region to 1,
                region + 4 to 0, region + 6 to 0, region + 6 to 65535,
            )) {
                val edited = bytes.copyOf()
                val buffer = java.nio.ByteBuffer.wrap(edited).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                buffer.putShort(offset, value.toShort())
                java.security.MessageDigest.getInstance("SHA-1").apply { update(edited, 32, edited.size - 32) }
                    .digest().copyInto(edited, 12)
                buffer.putInt(8, java.util.zip.Adler32().apply { update(edited, 12, edited.size - 12) }.value.toInt())
                val error = assertThrows("offset=$offset value=$value", EditFailure::class.java) {
                    readMethods(edited, setOf(route), peers = PeerMethods(zip, path))
                }
                assertEquals(EditIssue.METHOD, error.issue)
            }
        }
    }

    /** Place unrelated, real class definitions and referenced strings in a valid DEX. */
    private fun largeApk(source: File, stored: Boolean = false, change: String? = null, tag: Int = 1): File {
        val dest = dir.newFile()
        ZipFile(source).use { src ->
            val dex = DexBackedDexFile(null, src.part("classes2.dex", MAX_METHOD_DEX))
            val pool = DexPool(dex.opcodes)
            for (item in dex.classes) {
                if (!item.type.startsWith("Lpadding/")) pool.internClass(item)
            }
            repeat(2100) { n ->
                val label = if (n == 19 && change != null) change else "source"
                val marks = if (n == 19) listOf(ImmutableAnnotation(1, "Lpadding/Tag;",
                    listOf(ImmutableAnnotationElement("id", ImmutableIntEncodedValue(tag))))) else emptyList()
                pool.internClass(ImmutableClassDef("Lpadding/C$n;", 1, "Ljava/lang/Object;", emptyList(),
                    "$n-$label-" + "z".repeat(1024), marks, emptyList(), emptyList()))
            }
            val data = MemoryDataStore()
            pool.writeTo(data)
            val bytes = data.data
            assertTrue(bytes.size > 2 * 1024 * 1024)
            ZipOutputStream(dest.outputStream()).use { out ->
                for (item in src.entries().asSequence()) {
                    val target = item.name == "classes2.dex"
                    val row = ZipEntry(item.name)
                    if (stored && target) {
                        row.method = ZipEntry.STORED
                        row.size = bytes.size.toLong()
                        row.compressedSize = row.size
                        row.crc = java.util.zip.CRC32().apply { update(bytes) }.value
                    }
                    out.putNextEntry(row)
                    if (target) out.write(bytes) else src.getInputStream(item).use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
        }
        return dest
    }

    @Test fun lazyLookupAndCandidateVerificationRejectUnselectedChanges() = sample(largeApk(base)) {
        val meter = MethodMeter()
        MethodMeter.current.set(meter)
        try {
            val leaf = inspect()
            assertEquals(before, leaf.text)
            assertEquals(1, meter.decoded)
            assertTrue(meter.pages in 1 until meter.input / 2)
            val draft = checkpoint(leaf, after).drafts.single()
            val review = preflight(draft)
            val read = meter.input
            val written = meter.written
            commit(review)
            assertEquals(read, meter.input)
            assertEquals(written, meter.written)
            val good = output()
            assertTrue(meter.written > written)
            val size = ZipFile(good).use { it.getEntry("classes2.dex").size }
            assertEquals(size, written) // One dry write, followed by independent full candidate checks.
            val retagged = largeApk(good, tag = 2)
            failure(EditIssue.CANDIDATE) { verifyCandidate(original, retagged, load().compiled) }
            val different = largeApk(good, change = "unplanned")
            failure(EditIssue.CANDIDATE) { verifyCandidate(original, different, load().compiled) }
            val wrong = dir.newFile()
            buildCandidate(original, wrong, listOf(draft.copy(text = after.replace(", 3", ", 4"))))
            failure(EditIssue.CANDIDATE) { verifyCandidate(original, wrong, load().compiled) }
            assertTrue(dir.root.listFiles()!!.none { it.name.startsWith("dex-") })
        } finally {
            MethodMeter.current.remove()
        }
    }

    @Test fun largeStoredDexAndCrossDexCallsUseFreshResolversOnReopen() = sample(largeApk(dispatch, stored = true)) {
        val draft = stage(route, routing)
        commit(preflight(draft))
        ZipFile(output()).use { zip ->
            assertEquals(ZipEntry.STORED, zip.getEntry("classes2.dex").method)
            val actual = zip.inspectDex(path) {
                it.readEditable(setOf(route), true, PeerMethods(zip, path)).getValue(route).text
            }
            assertTrue(actual.contains("$worker->scale(J)J"))
            assertTrue(actual.contains("$worker->scale(D)D"))
        }
    }

    @Test fun invalidLargeInputReleasesScratchAndAnOverLimitWriteCannotExtendTheFile() {
        ZipFile(largeApk(base)).use { zip ->
            failure(EditIssue.METHOD) { zip.inspectDex(path) { throw EditFailure(EditIssue.METHOD) } }
        }
        assertTrue(dir.root.listFiles()!!.none { it.name.startsWith("dex-read-") })
        val file = dir.newFile()
        val store = LimitedDexStore(file)
        try {
            failure(EditIssue.METHOD) { store.outputAt(MAX_METHOD_DEX - 1).write(byteArrayOf(1, 2)) }
            failure(EditIssue.METHOD) { store.outputAt(MAX_METHOD_DEX).write(1) }
            assertEquals(0L, file.length())
        } finally { store.close() }
    }

    @Test fun encodedValuesRespectContainerDepthSizeAndSectionBoundaries() {
        fun check(bytes: ByteArray, end: Int = bytes.size, annotation: Boolean = false) {
            EncodedValueBudget(bytes).check(DexSection(0, end, 1), annotation)
        }
        val nested = byteArrayOf(1, 0, 1, 0, 28, 2, 31, 30)
        check(nested, annotation = true)
        failure(EditIssue.METHOD) { check(nested, nested.size - 1, true) }
        val values = ByteArray(16385) { 30 }
        check(byteArrayOf(-128, -128, 1) + values.copyOf(16384))
        failure(EditIssue.METHOD) { check(byteArrayOf(-127, -128, 1) + values) }
        val chain = ByteArray(32) { if (it % 2 == 0) 1 else 28 }
        check(chain + byteArrayOf(0))
        failure(EditIssue.METHOD) { check(chain + byteArrayOf(1, 28, 0)) }
        failure(EditIssue.METHOD) { check(byteArrayOf(1, -28, 0)) }
        failure(EditIssue.METHOD) { check(byteArrayOf(-1, -1, -1, -1, 127)) }
    }

    @Test fun deferredCodeIsBoundedAndCopiesOnlyToTheBorrowedStream() {
        val file = dir.newFile()
        val piece = ByteArray(65536) { it.toByte() }
        val out = java.io.ByteArrayOutputStream()
        CodeSpool(file).use { stream ->
            stream.write(piece)
            stream.write(42)
            stream.writeTo(out)
        }
        assertArrayEquals(piece + 42.toByte(), out.toByteArray())
        CodeSpool(file).use { stream ->
            repeat(MAX_METHOD_DEX / piece.size) { stream.write(piece) }
            failure(EditIssue.METHOD) { stream.write(1) }
            failure(EditIssue.METHOD) { stream.write(piece) }
        }
        assertEquals(MAX_METHOD_DEX.toLong(), file.length())
    }

    @Test fun heapAndDefinitionBudgetsAreIndependentAndBounded() {
        val mib = 1024L * 1024
        assertEquals(2 * mib, MethodBudget.maxBytes(24 * mib))
        assertEquals(4 * mib, MethodBudget.maxBytes(48 * mib))
        assertEquals(8 * mib, MethodBudget.maxBytes(96 * mib))
        assertEquals(16 * mib, MethodBudget.maxBytes(192 * mib))
        assertEquals(16 * mib, MethodBudget.maxBytes(512 * mib))
        assertTrue(MethodBudget.canStart(MAX_METHOD_DEX, 192 * mib, 68 * mib))
        assertFalse(MethodBudget.canStart(MAX_METHOD_DEX, 192 * mib, 68 * mib + 1))
        assertFalse(MethodBudget.canStart(MAX_METHOD_DEX + 1, 512 * mib, 0))
        assertTrue(MethodBudget.canStart(6 * mib.toInt(), 192 * mib, 100 * mib))
        assertFalse(MethodBudget.canStart(MAX_METHOD_DEX, 192 * mib, 100 * mib))
        val header = io.github.kniv001.apkworkbench.core.dex.DexHeader("039", 16384, 4096, 100, 512, 2048)
        MethodBudget.check(header, MAX_METHOD_DEX, 192 * mib)
        failure(EditIssue.METHOD) {
            MethodBudget.check(header, MAX_METHOD_DEX, 192 * mib, annotations = 65535)
        }
        failure(EditIssue.METHOD) { MethodBudget.check(header, MAX_METHOD_DEX + 1, 512 * mib) }
        failure(EditIssue.METHOD) {
            MethodBudget.check(header.copy(fields = 65535, methods = 32768), MAX_METHOD_DEX, 192 * mib)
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
