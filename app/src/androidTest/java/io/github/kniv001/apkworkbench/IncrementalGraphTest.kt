package io.github.kniv001.apkworkbench

import android.database.sqlite.SQLiteDatabase
import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.resources.*
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.data.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class IncrementalGraphTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = instrumentation.targetContext
    private val cache get() = app.cacheDir
    private val args get() = InstrumentationRegistry.getArguments()
    private val large get() = args.getString("impactProbe") == "true"
    private val extra get() = if (large) setOf("apk/classes8.dex") else emptySet()
    private val first = "apk/res/layout/first.xml"
    private val dimen = "base:resource/0x7f040000"
    private val project = Project("impact", "apk:impact", "8d409779-20fc-4846-b640-52bafaa18a57")
    private val file get() = ApkSource.dependencyCache(cache)

    private fun mounted(apk: File, block: (ReadWorkspace, ApkSource) -> Unit) {
        val source = ApkSource.mount(project.sourceKey, { ApkHandle(apk.inputStream(), "probe") },
            cache, project.id) { false }
        ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace.use { block(it, source) }
    }

    private fun checkImpact(graph: ProjectGraph, changed: Boolean) {
        val root = graph.resolve(dimen).single().key
        val impact = graph.traverse(root, false)
        val expected = mutableSetOf("arsc/resources.arsc", "xml/res/layout/second.xml", "resource/0x7f050001")
        if (!changed) {
            expected += "xml/res/layout/first.xml"
            expected += "resource/0x7f050000"
            if (large) repeat(600) { expected += "xml/res/xml/row$it.xml" }
        }
        val names = impact.steps.map { it.key.name.local }
        val variants = names.filter { it.startsWith("variant/") }
        assertEquals(if (changed) 1 else 2, variants.size)
        assertEquals(expected.filter { it.startsWith("resource/") }.map { it.substringAfter('/') }.toSet(),
            variants.map { it.split('/')[1] }.toSet())
        assertEquals(expected + variants, names.toSet())
        assertEquals(expected.size + variants.size, names.size)
        assertEquals(if (changed) 2 else 4, graph.incoming[root].orEmpty().count { it.relation == Relation.ATTRIBUTE })
        assertFalse(graph.truncated)
        if (large && BuildConfig.DEX_BROWSER) {
            val worker = graph.resolve("method/Ldev/kniv001/workbench/linksprobe/Worker;->scale(I)I").single().key
            assertEquals(3, graph.incoming[worker].orEmpty().count { it.relation == Relation.CALL })
            assertTrue(graph.nodes.values.any { it.key.path in extra && it.origin.dexClass != null })
        }
    }

    private fun measure(ws: ReadWorkspace, source: ApkSource, db: EditDatabase, phase: String) {
        val memory = args.getString("sampleMemory") == "true"
        val before = source.stats()
        val delivered = ws.stats().bytesRead
        val runtime = Runtime.getRuntime()
        fun heap() = (runtime.totalMemory() - runtime.freeMemory()) / 1024
        val baseHeap = heap()
        val basePss = Debug.getPss()
        var topHeap = baseHeap
        var topPss = basePss
        var samples = 0
        fun sample() {
            topHeap = maxOf(topHeap, heap())
            topPss = maxOf(topPss, Debug.getPss())
            samples++
        }
        val stop = AtomicBoolean(false)
        val sampler = if (!memory) null else kotlin.concurrent.thread {
            while (!stop.get()) { sample(); Thread.sleep(6) }
        }
        val reader: ProjectGraphReader
        val graph: ProjectGraph
        val impact: Int
        val start = System.nanoTime()
        val elapsed: Long
        try {
            reader = ProjectGraphReader(ws, ProjectIndex(ws.snapshot, overlay = db.overlay(ws.snapshot.id)), expanded = extra)
            graph = reader.readAcross()
            impact = graph.traverse(graph.resolve(dimen).single().key, false).steps.size
            elapsed = (System.nanoTime() - start) / 1000
        } finally {
            stop.set(true)
            sampler?.join()
        }
        sample()
        val stats = source.stats()
        val m = reader.parts.metrics
        Log.i("AW.Index", "phase=$phase mem=$memory us=$elapsed hit=${m.hits} rebuilt=${m.rebuilt.size} written=${m.written} " +
            "read=${ws.stats().bytesRead - delivered} archive=${stats.archiveBytes - before.archiveBytes} inflated=${stats.inflatedBytes - before.inflatedBytes} " +
            "heap=$baseHeap..$topHeap pss=$basePss..$topPss samples=$samples nodes=${graph.nodes.size} edges=${graph.edges.size} impact=$impact")
        assertFalse(m.unavailable)
        assertEquals(m.rebuilt.size, m.written)
        when (phase) {
            "cold" -> { assertEquals(0, m.hits); assertTrue(m.written >= if (large) 724 else 4) }
            "changed", "repair" -> { assertEquals(setOf(first), m.rebuilt); assertTrue(m.hits >= 3) }
            else -> {
                assertTrue("unexpected rebuild ${m.rebuilt.take(4)}", m.rebuilt.isEmpty())
                assertTrue(m.hits >= if (large) 724 else 4)
                assertEquals(delivered, ws.stats().bytesRead)
            }
        }
        if (phase == "repair") assertEquals(1, m.corrupt)
        val changed = phase in setOf("changed", "redo")
        checkImpact(graph, changed)
        if (phase == "redo" || phase == "repair") {
            // Reference path bypasses the dependency database. Compare every declaration,
            // ordered edge (including unresolved targets), skipped file and coverage flag.
            val reference = ProjectGraphReader(ws, reader.index, expanded = extra, cacheFile = null).readAcross()
            assertEquals(reference.nodes, graph.nodes)
            assertEquals(reference.edges, graph.edges)
            assertEquals(reference.deferred, graph.deferred)
            assertEquals(reference.incomplete, graph.incomplete)
            assertEquals(reference.segments, graph.segments)
        }
    }

    /** Run cold and resume as separate instrumentation processes for the large probe. */
    @Test fun reopenChangeUndoAndRepair() {
        val phase = args.getString("phase") ?: "all"
        val apk = if (large) File(cache, "impact-probe.apk") else File.createTempFile("increment-", ".apk", cache)
        val dbName = "increment-graph-test.db"
        try {
            if (!large) instrumentation.context.assets.open("edit-probe.apk").use { input ->
                apk.outputStream().use { input.copyTo(it) }
            }
            if (phase != "resume") {
                DependencyIndex.forget(file, project.id)
                app.deleteDatabase(dbName)
            }
            EditDatabase(app, dbName).use { db ->
                fun run(stage: String) = mounted(apk) { ws, source -> measure(ws, source, db, stage) }
                if (phase != "resume") run("cold")
                if (phase == "cold") return
                run("warm")
                val repeats = args.getString("repeats")?.toIntOrNull()?.coerceIn(1, 50) ?: 1
                repeat(repeats) { run("repeat") }
                mounted(apk) { ws, source ->
                    val old = ProjectIndex(ws.snapshot, overlay = db.overlay(ws.snapshot.id))
                    val editor = Editing(ws, db)
                    val doc = ResourceReader(ws) { false }.open(ws.snapshot.entries.single { it.ref.path == first })
                    val drafts = doc.xml!!.attributesByKey().values.filter { it.value.reference == 0x7f040000 }.map {
                        val draft = editor.resources.inspect(editor.load(), first, it.editKey(doc.table)!!).draft
                        editor.checkpoint(draft, "24dp").drafts.last()
                    }
                    assertEquals(2, drafts.size)
                    measure(ws, source, db, "draft")
                    val ticket = editor.preflight(drafts)
                    val start = System.nanoTime()
                    editor.commit(ticket)
                    Log.i("AW.Index", "commit_us=${(System.nanoTime()-start)/1000}")
                    assertThrows(WorkspaceException::class.java) { ProjectGraphReader(ws, old).readAcross() }
                }
                run("changed")
                fun move(redo: Boolean) = mounted(apk) { ws, _ ->
                    val editor = Editing(ws, db)
                    editor.move(editor.load().head, redo)
                }
                move(false)
                run("undo")
                SQLiteDatabase.openOrCreateDatabase(file, null).use {
                    it.execSQL("UPDATE parts SET payload=X'01' WHERE project=? AND path=? AND token LIKE '%/base'",
                        arrayOf(project.id, first))
                }
                run("repair")
                move(true)
                run("redo")
            }
        } finally {
            if (phase != "cold") {
                DependencyIndex.forget(file, project.id)
                app.deleteDatabase(dbName)
            }
            if (!large) apk.delete()
        }
    }

    @Test fun cacheHonorsScopeRollbackForgettingAndEviction() {
        val scratch = File.createTempFile("index-", ".db", cache)
        val id = SnapshotId(project.id, project.sourceKey, "v1")
        val original = ProjectOverlay.original(id)
        val empty = MarkupPart(emptyList(), false, false)
        val size = markupCodec.encode(empty)!!.size.toLong()
        val second = "apk/res/layout/second.xml"
        fun rows(layer: ProjectOverlay = original, budget: Long = 1024, check: () -> Unit = {}) =
            DependencyIndex(scratch, layer, check, budget)
        fun DependencyIndex.get(path: String) = part(path, markupCodec) { empty }
        try {
            var checksLeft = Int.MAX_VALUE
            rows(check = { if (--checksLeft == 0) throw WorkspaceException(Problem.CANCELLED) }).use {
                it.get(first)
                it.get(second)
                // Cancel after one insert, then verify that the whole transaction rolled back.
                checksLeft = 2
                assertThrows(WorkspaceException::class.java) { it.publish() }
            }
            rows(budget = size).use {
                it.get(first)
                it.get(second)
                assertEquals(0, it.metrics.hits)
                it.publish()
            }
            rows().use {
                it.prefetchXml(listOf(first, second))
                it.get(first)
                it.get(second)
                assertEquals(setOf(first), it.metrics.rebuilt)
                assertEquals(1, it.metrics.hits)
                DependencyIndex.forget(scratch, project.id)
                it.publish()
                assertEquals(0, it.metrics.written)
            }
            rows().use {
                it.get(first)
                it.get(second)
                assertEquals(0, it.metrics.hits)
                it.publish()
            }
            for (other in listOf(id.copy(revision = "v2"), id.copy(projectId = "other"), id.copy(sourceKey = "apk:other"))) {
                rows(ProjectOverlay.original(other)).use {
                    it.get(first)
                    assertEquals(0, it.metrics.hits)
                }
            }
            val missing = File(scratch, "child.db")
            DependencyIndex(missing, original, {}).use {
                assertEquals(empty, it.get(first))
                assertTrue(it.metrics.unavailable)
                it.publish()
                assertEquals(0, it.metrics.written)
            }
        } finally {
            SQLiteDatabase.deleteDatabase(scratch)
        }
    }
}
