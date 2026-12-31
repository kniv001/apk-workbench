package io.github.kniv001.apkworkbench

import android.os.Debug
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.ai.*
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.data.TABLE_PATH
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.data.ProjectGraphReader
import java.io.File
import java.util.zip.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CrossSegmentTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val cache get() = instrumentation.targetContext.cacheDir
    private val expand get() = InstrumentationRegistry.getArguments().getString("expandCode") == "true"
    private val dimen = "base:resource/0x7f040000"
    private val first = "base:xml/res/layout/first.xml"
    private fun row(i: Int) = "base:xml/res/xml/row$i.xml"

    /** Keep the default device suite independent of the optional 80 MiB fixture. */
    private fun smallFixture(apk: File) {
        ZipOutputStream(apk.outputStream()).use { out ->
            ZipInputStream(instrumentation.context.assets.open("edit-probe.apk")).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    out.putNextEntry(ZipEntry(entry.name))
                    zip.copyTo(out)
                    out.closeEntry()
                }
            }
            repeat(120) { i ->
                val ref = if (i < 100) "0x7f050000" else "0x7f030000"
                out.putNextEntry(ZipEntry("res/xml/row$i.xml"))
                out.write("""<item a="@$ref" b="@$ref" />""".toByteArray())
                out.closeEntry()
            }
        }
    }

    @Test fun verifyBothDirectionsAgainstKnownPositions() {
        val large = InstrumentationRegistry.getArguments().getString("impactProbe") == "true"
        val apk = if (large) File(cache, "impact-probe.apk") else File.createTempFile("impact-", ".apk", cache)
        try {
            if (!large) smallFixture(apk)
            val project = Project("graph-trace", "apk:graph-trace")
            val source = ApkSource.mount(project.sourceKey, { ApkHandle(apk.inputStream(), "test") },
                cache, project.id) { false }
            ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace.use { ws ->
                val index = ProjectIndex(ws.snapshot)
                val n = if (large) 600 else 100
                val graph = measure(ws, source, index)
                assertTrue(graph.segments > 1)
                assertFalse(graph.truncated)
                val root = graph.resolve(dimen).single().key
                val impact = graph.traverse(root, false)
                // The table owns this group. Two layouts use it twice each. Each layout
                // also has a variant and an ID. Positive XMLs reach it after four hops.
                val fixed = setOf("base:arsc/resources.arsc", first, "base:xml/res/layout/second.xml",
                    "base:resource/0x7f050000", "base:resource/0x7f050001")
                val expected = fixed + (0 until n).map(::row)
                val found = impact.steps.map { it.key.name.toString() }
                val variants = found.filter { it.startsWith("base:variant/") }
                assertEquals(2, variants.size)
                assertEquals(setOf("0x7f050000", "0x7f050001"), variants.map { it.split('/')[1] }.toSet())
                assertEquals(expected + variants, found.toSet())
                assertEquals(n + 7, found.size)
                assertEquals(3, impact.direct)
                assertEquals(4, impact.depth)
                assertEquals(n, impact.steps.count { it.depth == 4 && it.via.name.local == "resource/0x7f050000" })
                val tail = row(n - 1)
                val closure = graph.traverse(graph.resolve(tail).single().key, true)
                val depths = closure.steps.associate { it.key.name.toString() to it.depth }
                assertEquals(1, depths["base:resource/0x7f050000"])
                assertEquals(3, depths[first])
                assertEquals(4, depths[dimen])
                assertEquals(6, depths["base:file/res/blue"])
                assertEquals(6, depths["base:file/res/green"])
                assertEquals(10, closure.steps.size)
                assertTrue(closure.steps.none { it.key.name.local.endsWith("second.xml") })
                Log.i("AW.Impact", "segments=${graph.segments} impact=${found.size} forward=${depths.size} direct=${impact.direct} expected=$n")
                val local = ProjectGraphReader(ws, index).read()
                assertFalse(local.impact(local.resolve(dimen).single().key).any { it.path.startsWith("apk/res/xml/row") })
                if (large && BuildConfig.DEX_BROWSER) {
                    val worker = "method/Ldev/kniv001/workbench/linksprobe/Worker;->scale(I)I"
                    val calls = graph.incoming[graph.resolve(worker).single().key].orEmpty().filter { it.relation == Relation.CALL }
                    assertEquals(3, calls.size)
                    assertTrue(calls.all { it.from.path == "apk/classes2.dex" })
                    assertNull(local.resolve("dex/classes2.dex").singleOrNull())
                    assertTrue("apk/classes7.dex" in graph.deferred)
                    assertEquals(!expand, "apk/classes8.dex" in graph.deferred)
                    if (expand) assertTrue(graph.nodes.values.any {
                        it.key.path == "apk/classes8.dex" && it.origin.dexClass != null
                    })
                    Log.i("AW.Impact", "crossDexCalls=${calls.size} deferred=${graph.deferred.size}")
                }
                checkTool(ws, index, tail, found)
            }
        } finally { if (!large) apk.delete() }
    }

    private fun checkTool(ws: ReadWorkspace, index: ProjectIndex, tail: String, expected: List<String>) {
        val ctx = WorkspaceContext(ws, index, "apk", WorkspaceGrant(WorkspaceAccess.FILES), emptyList())
        val args = JSONObject().put("query", dimen).put("mode", "impact")
        val rows = mutableListOf<String>()
        var pages = 0
        val start = System.nanoTime()
        var afterFirst = 0L
        while (true) {
            val result = ctx.call("inspect_objects", args) { false }
            assertFalse(result.has("error"))
            assertEquals(expected.size, result.getInt("total"))
            assertEquals(3, result.getInt("direct"))
            val items = result.getJSONArray("items")
            for (i in 0 until items.length()) {
                val row = items.getJSONObject(i)
                assertTrue(row.has("via") && row.getInt("depth") in 1..4)
                rows.add(row.getString("address"))
            }
            assertTrue(++pages <= 140)
            if (pages == 1) afterFirst = ws.stats().bytesRead
            if (!result.has("next_cursor")) break
            args.put("cursor", result.getString("next_cursor"))
        }
        val elapsed = (System.nanoTime() - start) / 1000
        assertEquals(expected, rows)
        assertEquals(afterFirst, ws.stats().bytesRead)
        Log.i("AW.Impact", "pages=$pages rows=${rows.size} us=$elapsed onward_read=0")
        args.put("mode", "closure")
        assertTrue(ctx.call("inspect_objects", args) { false }.has("error"))
        args.remove("cursor")
        args.put("query", tail)
        assertEquals(10, ctx.call("inspect_objects", args) { false }.getInt("total"))
        val reply = graphAnswer("依赖闭包 $tail", index, ws, true) { false }!!
        assertTrue(reply, reply.contains("间接 9") && reply.contains("最深 6"))
        val scope = ProjectIndex(ws.snapshot, listOf(index.file(TABLE_PATH)))
        val narrow = WorkspaceContext(ws, scope, "apk", WorkspaceGrant(WorkspaceAccess.FILES), emptyList())
        args.put("mode", "impact").put("query", dimen)
        assertEquals(1, narrow.call("inspect_objects", args) { false }.getInt("total"))
        val denied = WorkspaceContext(ws, index, "apk", WorkspaceGrant(WorkspaceAccess.INDEX), emptyList())
        assertTrue(denied.call("inspect_objects", args) { false }.has("error"))
    }

    private fun measure(ws: ReadWorkspace, source: ApkSource, index: ProjectIndex): ProjectGraph {
        val runtime = Runtime.getRuntime()
        fun heap() = (runtime.totalMemory() - runtime.freeMemory()) / 1024
        val before = source.stats()
        val delivered = ws.stats().bytesRead
        val request = GraphQuery(dimen, GraphMode.IMPACT)
        val memory = InstrumentationRegistry.getArguments().getString("sampleMemory") == "true"
        // Keep the process in its normal GC state in both passes.
        val baseHeap = heap()
        val basePss = Debug.getPss()
        var topHeap = baseHeap
        var topPss = basePss
        var count = 0
        fun sample() {
            topHeap = maxOf(heap(), topHeap)
            topPss = maxOf(Debug.getPss(), topPss)
            count++
        }
        // Sample a separate run so that polling /proc does not distort the timing pass.
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val sampler = if (!memory) null else kotlin.concurrent.thread {
            while (!stop.get()) { sample(); Thread.sleep(6) }
        }
        val start = System.nanoTime()
        val graph: ProjectGraph
        val built: Long
        val firstPage: Long
        try {
            val selected = if (expand) setOf("apk/classes8.dex") else emptySet()
            graph = ProjectGraphReader(ws, index, expanded = selected).readAcross()
            built = System.nanoTime()
            graph.page(request, 0, 12)
            firstPage = System.nanoTime()
        } finally {
            stop.set(true)
            sampler?.join()
        }
        sample()
        val stats = source.stats()
        val times = (0 until 51).map {
            val t = System.nanoTime()
            graph.page(request, it % 8 * 12, 12)
            (System.nanoTime() - t) / 1000
        }.sorted()
        Log.i("AW.Impact", "expanded=$expand memory=$memory build_us=${(built-start)/1000} first_us=${(firstPage-start)/1000} " +
            "warm_p50_us=${times[25]} warm_p95_us=${times[48]} heapKiB=$baseHeap..$topHeap pssKiB=$basePss..$topPss samples=$count " +
            "read=${ws.stats().bytesRead-delivered} inflated=${stats.inflatedBytes-before.inflatedBytes} bytes=${stats.archiveBytes-before.archiveBytes} " +
            "nodes=${graph.nodes.size} edges=${graph.edges.size}")
        return graph
    }
}
