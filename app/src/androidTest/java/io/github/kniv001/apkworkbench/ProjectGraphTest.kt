package io.github.kniv001.apkworkbench

import java.util.zip.*
import io.github.kniv001.apkworkbench.core.resources.*
import io.github.kniv001.apkworkbench.core.edit.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.ai.*
import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.session.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.data.*
import io.github.kniv001.apkworkbench.features.*
import java.io.File
import org.json.JSONObject
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ProjectGraphTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private val first = "apk/res/layout/first.xml"
    private val dimen = "base:res/dimen/notification_action_icon_size"

    /** Combine owned fixtures in a throwaway archive. No install, native loading or code execution. */
    private fun exercise(fixture: String = "edit", block: (ReadWorkspace, EditDatabase) -> Unit) {
        val app = ui.activity.application
        val apk = File.createTempFile("objects-", ".apk", app.cacheDir)
        val project = Project(apk.name, "apk:objects")
        val dbName = apk.name + ".db"
        val assets = instrumentation.context.assets
        try {
            ZipOutputStream(apk.outputStream()).use { out ->
                fun copy(name: String, filter: (String) -> Boolean) {
                    ZipInputStream(assets.open("$name-probe.apk")).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            if (filter(entry.name)) {
                                out.putNextEntry(ZipEntry(entry.name))
                                zip.copyTo(out)
                                out.closeEntry()
                            }
                        }
                    }
                }
                copy(fixture) { true }
                if (fixture == "edit") {
                    copy("links") { it.endsWith(".dex") }
                    for ((path, asset) in mapOf("classes4.dex" to "jni-probe.dex",
                        "lib/arm64-v8a/libpalette.so" to "palette64.elf",
                        "lib/armeabi-v7a/libm.so" to "palette32.elf",
                        "lib/arm64-v8a/libm.so" to "palette64.elf",
                        "lib/arm64-v8a/libbridge.so" to "jni64.elf", "lib/armeabi-v7a/libbridge.so" to "jni32.elf")) {
                        out.putNextEntry(ZipEntry(path))
                        assets.open(asset).use { it.copyTo(out) }
                        out.closeEntry()
                    }
                }
            }
            val sha = digest(apk.readBytes())
            val source = ApkSource.mount(project.sourceKey, { ApkHandle(apk.inputStream(), "v1") },
                app.cacheDir, project.id) { false }
            ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace.use { ws ->
                EditDatabase(app, dbName).use { db ->
                    try { block(ws, db) } finally {
                        ui.runOnUiThread { ui.activity.setContent {} }
                        ui.waitForIdle()
                    }
                }
            }
            assertEquals(sha, digest(apk.readBytes()))
        } finally {
            DependencyIndex.forget(ApkSource.dependencyCache(app.cacheDir), project.id)
            apk.delete()
            app.deleteDatabase(dbName)
        }
    }

    private fun index(ws: ReadWorkspace, db: EditDatabase) = ProjectIndex(ws.snapshot, overlay = db.overlay(ws.snapshot.id))

    @Test fun resourcesAreVersionedDraftsStayPrivateAndOldRefsExpire() = exercise { ws, db ->
        val editor = Editing(ws, db)
        val doc = ResourceReader(ws) { false }.open(ws.snapshot.entries.single { it.ref.path == first })
        val row = doc.table.entries.single { it.key == "dimen/notification_action_icon_size" }
        val width = doc.xml!!.attributesByKey().values.single { it.name == "layout_width" && it.value.reference == row.id }
        val original = index(ws, db)
        fun read(view: ProjectIndex = index(ws, db)) = ProjectGraphReader(ws, view).read()
        fun checkWidth(g: ProjectGraph, value: String, refs: Int): ProjectObject {
            val node = g.resolve(dimen).single()
            assertTrue(node.detail, value in node.detail)
            assertEquals(node, g.resolve("resource/" + row.id.hexId()).single())
            assertEquals(node, g.resolve("base:" + row.id.hexId()).single())
            assertEquals(node, g.resolve(row.key).single())
            assertEquals(refs, g.incoming[node.key].orEmpty().count { it.relation == Relation.ATTRIBUTE })
            return node
        }
        val oldRef = original.objectRef(checkWidth(read(original), "32dp", 4))
        val shared = editor.resources.inspect(editor.load(), TABLE_FILE, row.editKey()!!).draft
        val draft = editor.checkpoint(shared, "28dp").drafts.last()
        assertFalse(checkWidth(read(), "32dp", 4).changed)
        editor.commit(editor.preflight(draft))
        assertThrows(WorkspaceException::class.java) { read(original) }
        val active = index(ws, db)
        assertFalse(active.accepts(oldRef))
        val changed = checkWidth(read(active), "28dp", 4)
        assertTrue(changed.changed)
        val ref = active.objectRef(changed)
        val xml = editor.resources.inspect(editor.load(), first, width.editKey(doc.table)!!).draft
        editor.commit(editor.preflight(editor.checkpoint(xml, "24dp").drafts.last()))
        val combined = read()
        checkWidth(combined, "28dp", 3)
        assertTrue(combined.resolve("xml/res/layout/first.xml").single().changed)
        val restored = editor.move(editor.load().head, false)
        assertFalse(index(ws, db).accepts(ref))
        assertThrows(IllegalArgumentException::class.java) { index(ws, db).objectRef(changed) }
        checkWidth(read(), "28dp", 4)
        editor.move(restored.head, true)
        val reopened = EditDatabase(ui.activity.application, db.databaseName!!).use { db2 -> read(index(ws, db2)) }
        checkWidth(reopened, "28dp", 3)
        assertEquals(2, reopened.head.version)
        assertEquals(4L, reopened.head.epoch)
    }

    @Test fun scopedReadToolRespectsGrantAndDatabaseKeepsObjectIdentity() = exercise { ws, db ->
        val view = index(ws, db)
        val restricted = ProjectIndex(ws.snapshot, listOf(view.file(TABLE_PATH)), view.overlay)
        fun ctx(index: ProjectIndex, access: WorkspaceAccess) =
            WorkspaceContext(ws, index, "apk", WorkspaceGrant(access), emptyList())
        val args = JSONObject().put("query", dimen).put("mode", "incoming")
        assertFalse(WorkspaceTools.schema(false).toString().contains("inspect_objects"))
        assertTrue(ctx(view, WorkspaceAccess.INDEX).call("inspect_objects", args) { false }.has("error"))
        val narrowed = ctx(restricted, WorkspaceAccess.FILES)
        val local = narrowed.call("inspect_objects", args) { false }
        assertFalse(local.toString().contains("first.xml"))
        assertEquals(0, local.getJSONArray("items").length())
        assertTrue(narrowed.call("inspect_objects", args.put("path", first)) { false }.has("error"))
        args.remove("path")
        val full = ctx(view, WorkspaceAccess.FILES)
        val result = full.call("inspect_objects", args) { false }
        assertTrue(result.toString(), "first.xml" in result.toString())
        assertEquals(4, result.getJSONArray("items").length())
        val ref = full.evidence.first()
        assertNotNull(ref.address)
        val app = ui.activity.application
        val name = ws.project.id + "-sessions.db"
        try {
            SessionDatabase(app, name).use {
                it.recover("obj")
                it.saveReferences(it.load("obj").selected, listOf(ref))
            }
            SessionDatabase(app, name).use { assertEquals(ref, it.load("obj").references.single()) }
        } finally { app.deleteDatabase(name) }
        assertThrows(WorkspaceException::class.java) { ProjectGraphReader(ws, view, { true }).read() }
    }

    @Test fun crossDexAndJniEdgesDoNotConflateOverloadsOrAbis() = exercise { ws, db ->
        if (!BuildConfig.JNI_BROWSER) return@exercise
        val index = index(ws, db)
        val cold = ProjectGraphReader(ws, index).read()
        val cached = ProjectGraphReader(ws, index)
        val graph = cached.read()
        assertTrue(cached.parts.metrics.hits > 0)
        assertTrue(cached.parts.metrics.rebuilt.isEmpty())
        assertEquals(cold.nodes, graph.nodes)
        assertEquals(cold.edges, graph.edges)
        val limited = ProjectGraphReader(ws, index, allowed = { it.endsWith("/libpalette.so") }).read()
        assertTrue(limited.nodes.values.all { it.key.path.endsWith("/libpalette.so") })
        val dep = limited.edges.single { it.relation == Relation.NEEDED && it.evidence == "libm.so" }
        assertNull(dep.to)
        val worker = "Ldev/kniv001/workbench/linksprobe/Worker;->"
        fun count(address: String, kind: Relation): Int {
            val key = graph.resolve(address).single().key
            return graph.incoming[key].orEmpty().count { it.relation == kind }
        }
        assertEquals(3, count("method/${worker}scale(I)I", Relation.CALL))
        assertEquals(1, count("method/${worker}scale(J)J", Relation.CALL))
        assertEquals(2, count("field/${worker}VALUE:I", Relation.READ))
        assertEquals(2, count("field/${worker}VALUE:I", Relation.WRITE))
        val writes = graph.incoming[graph.resolve("field/${worker}VALUE:I").single().key].orEmpty()
            .filter { it.relation == Relation.WRITE }.map { graph.nodes.getValue(it.from).label }
        assertEquals(setOf("<clinit>()V", "update(I)I"), writes.toSet())
        val tone = graph.resolve("method/Ldev/probe/Bridge;->tone(I)I").single()
        val exports = graph.outgoing[tone.key].orEmpty().filter { it.relation == Relation.JNI }
        assertEquals(setOf("arm64-v8a", "armeabi-v7a"), exports.map { it.to!!.path.split('/')[2] }.toSet())
        assertEquals(2, graph.resolve("native/libbridge.so").size)
        val dependencies = graph.edges.filter { it.from.path.endsWith("/libpalette.so") && it.relation == Relation.NEEDED }
        assertEquals("apk/lib/arm64-v8a/libm.so", dependencies.single { it.evidence == "libm.so" }.to?.path)
        assertNull(dependencies.single { it.evidence == "libc.so" }.to)
        android.util.Log.i("AW.Graph", "nodes=${graph.nodes.size} edges=${graph.edges.size} JNI=${exports.size} partial=${graph.incomplete}")
    }

    @Test fun changedMethodReplacesCallsAndUndoRemovesThem() = exercise("flow") { ws, db ->
        if (!BuildConfig.DEX_BROWSER) return@exercise
        val owner = "Ldev/kniv001/workbench/flowprobe/Calculator;"
        val editor = Editing(ws, db)
        val d = editor.resources.inspect(editor.load(), "apk/classes2.dex", methodKey(owner, "choose(I)I")).draft
        fun calls(rebuilt: Set<String>? = null): List<Dependency> {
            val reader = ProjectGraphReader(ws, index(ws, db))
            val graph = reader.read()
            if (rebuilt != null) assertEquals(rebuilt, reader.parts.metrics.rebuilt)
            assertEquals(ProjectGraphReader(ws, reader.index, cacheFile = null).read().edges, graph.edges)
            val obj = graph.resolve("method/$owner->choose(I)I").single()
            return graph.outgoing[obj.key].orEmpty().filter { it.relation == Relation.CALL }
        }
        val before = calls()
        val replacement = ".locals 1\ninvoke-static {p0}, $owner->twice(I)I\nmove-result v0\nreturn v0"
        editor.commit(editor.preflight(editor.checkpoint(d, replacement).drafts.last()))
        val edge = calls(setOf(d.path)).single()
        assertTrue(edge.evidence.startsWith("Overlay"))
        assertEquals("method/$owner->twice(I)I", edge.to!!.name.local)
        val next = editor.resources.inspect(editor.load(), d.path, d.field).draft
        editor.commit(editor.preflight(editor.checkpoint(next, ".locals 0\nreturn p0").drafts.last()))
        assertTrue(calls(setOf(d.path)).isEmpty())
        editor.move(editor.load().head, false)
        assertEquals(edge, calls(emptySet()).single())
        editor.move(editor.load().head, false)
        assertEquals(before, calls(emptySet()))
    }
    @Test fun largeFileStaysBounded() {
        if (InstrumentationRegistry.getArguments().getString("graphProof") != "true" || !BuildConfig.DEX_BROWSER) return
        val app = ui.activity.application
        val apk = File(app.cacheDir, "access-probe.apk")
        if (!apk.isFile) return
        val project = Project("graph-large", "apk:graph-large")
        val source = ApkSource.mount(project.sourceKey, { ApkHandle(apk.inputStream(), "v1") },
            app.cacheDir, project.id) { false }
        ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace.use { ws ->
            val index = ProjectIndex(ws.snapshot)
            val start = System.nanoTime()
            val before = source.stats()
            val g = ProjectGraphReader(ws, index).read()
            val ms = (System.nanoTime() - start) / 1000000
            assertTrue(g.nodes.isNotEmpty() && g.nodes.size <= 4096 && g.edges.size <= 8192)
            val dex = index.dexFiles.sumOf { it.size }
            assertTrue(g.deferred.isNotEmpty())
            assertTrue(source.stats().inflatedBytes - before.inflatedBytes < 12 * 1024 * 1024)
            android.util.Log.i("AW.Graph", "dex=$dex time=${ms}ms nodes=${g.nodes.size} edges=${g.edges.size} partial=${g.incomplete} stats=${source.stats()} window=${ws.stats().bytesRead}")
            val path = g.deferred.first()
            val next = System.nanoTime()
            val focus = ProjectGraphReader(ws, index, expanded = setOf(path)).read()
            assertFalse(path in focus.deferred)
            assertTrue(focus.nodes.values.any { it.key.path == path && it.origin.dexClass != null })
            android.util.Log.i("AW.Graph", "expanded=$path time=${(System.nanoTime() - next)/1000000}ms nodes=${focus.nodes.size} edges=${focus.edges.size} stats=${source.stats()}")
        }
        if (InstrumentationRegistry.getArguments().getString("impactProbe") == "true") {
            inspectJoinedGraph(File(app.cacheDir, "impact-probe.apk"))
        }
    }

    private fun inspectJoinedGraph(apk: File) {
        val project = Project("graph-ui", "apk:graph-ui")
        val source = ApkSource.mount(project.sourceKey, { ApkHandle(apk.inputStream(), "v1") },
            ui.activity.cacheDir, project.id) { false }
        ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace.use { ws ->
            val index = ProjectIndex(ws.snapshot)
            try {
                ui.runOnUiThread {
                    ui.activity.setContent {
                        MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
                            Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                                ObjectBrowser(ws, index, null, {}, index::accepts, {}, {})
                            }
                        }
                    }
                }
                val root = "base:resource/0x7f040000"
                node("graphQuery").performTextReplacement(root)
                node("graphNode:$root").performClick()
                val tab = node("graphTab:2")
                val start = System.nanoTime()
                tab.performClick()
                node("walkStats").assertTextContains("604", substring = true)
                android.util.Log.i("AW.Impact", "ui_to_summary_ms=${(System.nanoTime() - start)/1000000}")
                proof("large")
                val row = "graphNode:base:xml/res/xml/row0.xml"
                node("graphDetail").performScrollToNode(hasTestTag(row))
                node(row).performClick()
                node("graphTab:2").performClick()
                node("walkForward").performClick()
                node("walkStats").assertTextContains("9", substring = true)
                proof("chain")
                node("graphBack").performClick()
                node("walkStats").assertTextContains("604", substring = true)
            } finally {
                ui.runOnUiThread { ui.activity.setContent {} }
                ui.waitForIdle()
            }
        }
    }

    private fun proof(label: String) {
        if (InstrumentationRegistry.getArguments().getString("graphProof") != "true") return
        ui.waitForIdle()
        // The window manager may still be fading in a new dialog after Compose is idle.
        android.os.SystemClock.sleep(240)
        instrumentation.waitForIdleSync()
        val shot = instrumentation.uiAutomation.takeScreenshot()
        try {
            File(ui.activity.cacheDir, "graph-$label.png").outputStream().use {
                check(shot.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { shot.recycle() }
    }


    private fun node(tag: String): SemanticsNodeInteraction {
        ui.waitUntil(10000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        return ui.onAllNodesWithTag(tag)[0]
    }

    @Test fun treeToGraphToChatAndBack() = exercise { ws, db ->
        val editor = Editing(ws, db)
        val table = ResourceReader(ws) { false }.open(ws.snapshot.entries.single { it.ref.path == TABLE_PATH }).table
        val key = table.entries.single { it.key == "dimen/notification_action_icon_size" }.editKey()!!
        val draft = editor.resources.inspect(editor.load(), TABLE_PATH, key).draft
        editor.commit(editor.preflight(editor.checkpoint(draft, "28dp").drafts.last()))
        val index = index(ws, db)
        val chat = ChatController(SessionDatabase(ui.activity.application, null), DemoModel(true), overlay = db::overlay)
        val obj = ProjectGraphReader(ws, index).read().resolve(dimen).single()
        val ref = index.objectRef(obj)
        try {
            chat.attach(ws)
            ui.runOnUiThread {
                ui.activity.setContent {
                    MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
                        Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                            var page by remember { mutableStateOf("tree") }
                            var selected by remember { mutableStateOf<String?>(null) }
                            when (page) {
                                "tree" -> StructureScreen(index, null, {}, {}, { _, _ -> }, { true }, {}, onGraph = { page = "graph" })
                                "graph" -> ObjectBrowser(ws, index, selected, { page = "tree" }, index::accepts, {
                                    chat.reference(checkNotNull(chat.state.value.conversation).selected, it)
                                    page = "chat"
                                }, { page = it.path!! })
                                "chat" -> ChatScreen(ws, chat, {}, {}, index) { selected = it.key; page = "graph" }
                                else -> ResourcePane(ws, ws.snapshot.entries.single { it.ref.path == page }, { error("fallback") }) { error(it.name) }
                            }
                        }
                    }
                }
            }
            node("graphOpen").performClick()
            node("graphChanges").performClick()
            proof("list")
            node("graphNode:" + obj.address).performClick()
            node("graphValue").assertTextContains("28dp", substring = true)
            node("graphTab:2").performClick()
            node("walkStats").assertIsDisplayed()
            proof("path")
            node("walkForward").performClick()
            node("walkStats").assertTextContains("1", substring = true)
            proof("forward")
            node("walkReverse").performClick()
            node("graphDetail").performScrollToNode(hasTestTag("graphNode:base:xml/res/layout/first.xml"))
            node("graphNode:base:xml/res/layout/first.xml").performClick()
            node("graphAddress").assertTextContains("first.xml", substring = true)
            node("graphBack").performClick()
            node("graphTab:1").performClick()
            node("graphNode:base:xml/res/layout/first.xml").assertExists()
            proof("references")
            node("graphNode:base:xml/res/layout/first.xml").performClick()
            node("graphAddress").assertTextContains("first.xml", substring = true)
            node("graphBack").performClick()
            node("graphCite").performClick()
            node("draft:" + ref.key).assertIsDisplayed()
            node("message").performTextInput("影响范围")
            node("send").performClick()
            node("answer").assertTextContains("28dp", substring = true)
            node("answer").assertTextContains("仅引用范围", substring = true)
            node("answer").assertTextContains("直接", substring = true)
            proof("chat")
            // Like a user revisiting the prompt, drag to suspend the timeline's auto-follow.
            node("timeline").performTouchInput { swipeDown() }
            node("sent:" + ref.key).assertIsDisplayed().performClick()
            node("graphValue").assertTextContains("28dp", substring = true)
            node("graphOrigin").performClick()
            node("resourcePane").assertIsDisplayed()
        } finally {
            chat.close()
        }
    }

    private fun stageBatch(ws: ReadWorkspace, editor: Editing): List<Draft> {
        val doc = ResourceReader(ws) { false }.open(ws.snapshot.entries.single { it.ref.path == first })
        val row = doc.table.entries.single { it.key == "dimen/notification_action_icon_size" }
        val width = doc.xml!!.attributesByKey().values.single { it.name == "layout_width" && it.value.reference == row.id }
        fun save(path: String, key: String, value: String): Draft {
            val d = editor.resources.inspect(editor.load(), path, key).draft
            return editor.checkpoint(d, value).drafts.last()
        }
        return listOf(save(TABLE_PATH, row.editKey()!!, "28dp"), save(first, width.editKey(doc.table)!!, "24dp"))
    }

    @Test fun failedSecondRowRollsBackEverythingAndRetrySurvivesReopen() = exercise { ws, db ->
        val editor = Editing(ws, db)
        val drafts = stageBatch(ws, editor)
        val ticket = editor.preflight(drafts)
        val request = GraphQuery(dimen, GraphMode.INCOMING)
        val cursor = GraphCursor(index(ws, db), request).token(0, 1)
        fun checkLayer(store: EditDatabase, applied: Boolean, rebuilt: Set<String>? = null) {
            val reader = ProjectGraphReader(ws, index(ws, store))
            val graph = reader.read()
            if (rebuilt != null) {
                assertTrue(reader.parts.metrics.hits > 0)
                assertEquals(rebuilt, reader.parts.metrics.rebuilt)
                val fresh = ProjectGraphReader(ws, reader.index, cacheFile = null).read()
                assertEquals(fresh.nodes, graph.nodes)
                assertEquals(fresh.edges, graph.edges)
            }
            val resource = graph.resolve(dimen).single()
            assertEquals(applied, resource.changed)
            assertTrue((if (applied) "28dp" else "32dp") in resource.detail)
            val xml = graph.resolve("xml/res/layout/first.xml").single()
            assertEquals(applied, xml.changed)
            // Width and height originally share the ID. Only the width becomes a literal.
            val refs = graph.incoming[resource.key].orEmpty().filter { it.from == xml.key }
            assertEquals(if (applied) 1 else 2, refs.size)
            assertTrue(refs.any { "layout_height" in it.evidence })
            assertEquals(!applied, refs.any { "layout_width" in it.evidence })
        }
        db.writableDatabase.execSQL("""CREATE TEMP TRIGGER fail_second BEFORE INSERT ON deltas
            WHEN NEW.slot > 128 BEGIN SELECT RAISE(ABORT, 'interrupted second item'); END""")
        assertThrows(android.database.sqlite.SQLiteException::class.java) { editor.commit(ticket) }
        assertEquals(Head(), editor.load().head)
        assertEquals(drafts, editor.load().drafts)
        assertNull(db.changes.value)
        checkLayer(db, false)
        assertEquals(0 to 1, GraphCursor(index(ws, db), request).position(cursor))
        db.writableDatabase.execSQL("DROP TRIGGER fail_second")
        val version = editor.commit(ticket)
        assertEquals(Head(1, 1), db.changes.value!!.head)
        val app = ui.activity.application
        EditDatabase(app, db.databaseName!!).use { again ->
            val reopened = Editing(ws, again)
            assertEquals(version, reopened.commit(ticket))
            assertEquals(drafts, reopened.load().overlay)
            checkLayer(again, true, setOf(first, TABLE_PATH))
            val undo = reopened.move(reopened.load().head, false)
            assertTrue(undo.overlay.isEmpty())
            checkLayer(again, false, emptySet())
            // An undo returns to the same contents, with a new epoch.
            assertNull(GraphCursor(index(ws, again), request).position(cursor))
            assertEquals(drafts, reopened.move(undo.head, true).overlay)
            checkLayer(again, true, emptySet())
            val report = reopened.candidate(reopened.load().head, db.candidates)
            assertEquals(setOf("resources.arsc", first.drop(4)), report.changed.toSet())
            db.candidates.resolve(reopened.load().scope.binding + ".apk").delete()
        }
    }

    @Test fun combinedDexXmlAndTableCandidateIsIndependentlyVerified() = exercise { ws, db ->
        if (!BuildConfig.DEX_BROWSER) return@exercise
        val editor = Editing(ws, db)
        val drafts = stageBatch(ws, editor)
        val key = methodKey("Ldev/kniv001/workbench/linksprobe/Calculator;", "scale(I)I")
        val method = editor.resources.inspect(editor.load(), "apk/classes2.dex", key).draft
        val saved = editor.checkpoint(method, ".locals 1\nmul-int/lit8 v0, p0, 3\nreturn v0").drafts.last()
        val version = editor.commit(editor.preflight(drafts + saved))
        assertEquals(3, version.changes.size)
        val book = editor.load()
        val report = editor.candidate(book.head, db.candidates)
        assertEquals(setOf("classes2.dex", "resources.arsc", first.drop(4)), report.changed.toSet())
        val output = db.candidates.resolve(book.scope.binding + ".apk")
        try {
            ZipFile(output).use { zip ->
                val raw = binaryXml(zip.part(first.drop(4)))
                assertEquals("24dp", raw.attr("layout_width")!!.editText())
                val table = resourceTable(zip.part("resources.arsc"))
                assertEquals("28dp", table.entries.single { it.key == "dimen/notification_action_icon_size" }.value.editText())
            }
            assertTrue(editor.move(book.head, false).overlay.isEmpty())
            assertEquals(3, editor.move(editor.load().head, true).overlay.size)
        } finally { output.delete() }
    }

    @Test fun batchFromShelfThenWholeVersionUndoAndRedo() = exercise { ws, db ->
        val editor = Editing(ws, db)
        val drafts = stageBatch(ws, editor)
        ui.runOnUiThread {
            ui.activity.setContent {
                MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
                    val scope = androidx.compose.runtime.rememberCoroutineScope()
                    val host = remember { EditHost(ws, db, scope, kotlinx.coroutines.sync.Mutex()) }
                    Surface(Modifier.fillMaxSize().safeDrawingPadding()) { EditError(host); EditsScreen(host) {} }
                }
            }
        }
        node("batchOpen").performClick()
        for (d in drafts) node("batch:${d.number}").performClick()
        proof("batch")
        node("batchPreflight").performClick()
        node("batchSummary").assertIsDisplayed()
        proof("review")
        node("batchCommit").performClick()
        node("version:1").assertExists()
        assertEquals(drafts, editor.load().overlay)
        node("undo").performClick()
        node("batchSummary").assertIsDisplayed()
        node("confirmMove").performClick()
        node("draftList").assertIsDisplayed()
        assertTrue(editor.load().overlay.isEmpty())
        node("redo").performClick()
        node("confirmMove").performClick()
        node("draftList").assertIsDisplayed()
        assertEquals(drafts, editor.load().overlay)
    }

    @Test fun exactDensityCitationsReturnToOneRowAndSurviveAddressLookup() = exercise { ws, db ->
        val entry = ws.snapshot.entries.single { it.ref.path == TABLE_PATH }
        val table = ResourceReader(ws) { false }.open(entry).table
        val low = table.select(0x7f010000, 160, 35)
        val high = table.select(low.id, 320, 35)
        val editor = Editing(ws, db)
        val proposal = editor.resources.inspect(editor.load(), TABLE_PATH, low.editKey()!!).draft
        editor.commit(editor.preflight(editor.checkpoint(proposal, "res/green").drafts.last()))
        val index = index(ws, db)
        val graph = ProjectGraphReader(ws, index).read()
        val a = graph.resolve("base:" + low.variant).single()
        val b = graph.resolve(high.variantFamily).single()
        assertNotEquals(a.address, b.address)
        assertTrue(a.changed)
        assertFalse(b.changed)
        assertTrue(a.detail.contains("res/green"))
        assertEquals("apk/res/green", graph.outgoing[a.key]!!.single().to!!.path)
        val id = graph.resolve(low.id.hexId()).single()
        assertEquals(2, graph.outgoing[id.key]!!.count { it.relation == Relation.VARIANT })
        assertTrue(id.key in graph.impact(a.key))
        val ref = index.objectRef(a)
        val scoped = ProjectIndex(ws.snapshot, listOf(ref), index.overlay)
        val data = WorkspaceContext(ws, scoped, "apk", WorkspaceGrant(WorkspaceAccess.FILES), emptyList())
            .call("inspect_objects", JSONObject()) { false }
        assertEquals(a.address, data.getJSONObject("object").getString("address"))
        ui.runOnUiThread {
            ui.activity.setContent {
                MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
                    var path by remember { mutableStateOf<String?>(null) }
                    Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                        if (path == null) ObjectBrowser(ws, index, ref.key, {}, index::accepts, {}, { path = it.address },
                            ref.path, ref.address)
                        else {
                            val scope = androidx.compose.runtime.rememberCoroutineScope()
                            val host = remember { EditHost(ws, db, scope, kotlinx.coroutines.sync.Mutex()) }
                            CompositionLocalProvider(LocalResourceAddress provides path, LocalEditHost provides host) {
                                ResourcePane(ws, entry, {}) { error(it.name) }
                            }
                        }
                    }
                }
            }
        }
        node("graphAddress").assertTextEquals(a.address)
        proof("variant")
        node("graphOrigin").performClick()
        node("resourceSearch").assertTextContains(a.address)
        val tag = "res:" + low.id.hexId()
        node(tag).assertIsDisplayed()
        ui.onAllNodesWithTag(tag).assertCountEquals(1)
        proof("resource")
    }

    @Test fun graphCursorCrossesEmptyAndPopulatedWindowsWithoutDuplicatePositions() = exercise { base, _ ->
        val table = base.snapshot.entries.single { it.ref.path == TABLE_PATH }
        val files = mutableMapOf(TABLE_PATH to base.window(table.ref, 0, table.size.toInt()).bytes)
        repeat(53) { i ->
            files["apk/res/layout/n$i.xml"] = """<item width="@0x7f040000" />""".toByteArray()
        }
        repeat(140) { i -> files["note-$i.txt"] = byteArrayOf(1) }
        ReadWorkspace.open(Project("pages", "pages"), MemorySource("pages", files)).use { ws ->
            val index = ProjectIndex(ws.snapshot)
            val ctx = WorkspaceContext(ws, index, "apk", WorkspaceGrant(WorkspaceAccess.FILES), emptyList())
            fun gather(query: String, mode: String): List<String> {
                val args = JSONObject().put("mode", mode).put("query", query)
                val found = mutableListOf<String>()
                var pages = 0
                while (true) {
                    val data = ctx.call("inspect_objects", args) { false }
                    assertFalse(data.toString(), data.has("error"))
                    val rows = data.getJSONArray("items")
                    assertTrue(rows.length() <= 12 && ++pages <= 30)
                    for (i in 0 until rows.length()) found.add(rows.getJSONObject(i).getString("path"))
                    if (!data.has("next_cursor")) break
                    args.put("cursor", data.getString("next_cursor"))
                }
                val bad = args.put("query", "different")
                assertTrue(ctx.call("inspect_objects", bad) { false }.has("error"))
                android.util.Log.i("AW.Graph", "pages=$pages mode=$mode positions=${found.size}")
                return found
            }
            assertEquals(listOf(TABLE_PATH), gather(dimen, "search"))
            assertEquals(listOf(TABLE_PATH), gather(dimen, "outgoing"))
            val incoming = gather(dimen, "incoming")
            assertEquals(53, incoming.size)
            assertEquals(53, incoming.distinct().size)
            val all = gather("note-", "search")
            assertEquals(140, all.size)
            assertEquals(140, all.distinct().size)
            val impact = gather(dimen, "impact")
            assertEquals(54, impact.size)
            assertEquals(54, impact.distinct().size)
            assertTrue(impact.containsAll(incoming))
            val answer = graphAnswer("影响范围 $dimen", index, ws, true) { false }!!
            assertTrue(answer, answer.contains("直接 54") && answer.contains("@0.7"))
            val second = ProjectGraphReader(ws, index).read(1)
            val tail = second.search("note-").last()
            assertEquals(listOf(tail.key.path), gather(tail.address, "search"))
            ui.runOnUiThread {
                ui.activity.setContent {
                    MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
                        Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                            ObjectBrowser(ws, index, null, {}, index::accepts, {}, {})
                        }
                    }
                }
            }
            val id = "base:resource/0x7f040000"
            node("graphQuery").performTextReplacement(id)
            node("graphNode:$id").performClick()
            node("graphTab:1").performClick()
            node("graphTab:1").assertTextContains("48", substring = true)
            node("graphDetail").performScrollToNode(hasTestTag("graphMore"))
            node("graphMore").performClick()
            node("graphDetail").performScrollToNode(hasTestTag("graphNextWindow"))
            node("graphNextWindow").performClick()
            node("graphPrevWindow").assertIsEnabled()
            node("graphTab:1").assertTextContains("5", substring = true)
            proof("links")
            node("graphTab:2").performClick()
            node("walkStats").assertTextContains("54", substring = true)
            proof("impact")
            node("graphBack").performClick()
            node("graphNextWindow").assertIsEnabled()
            node("graphQuery").performTextReplacement("note-")
            node("graphRows").performScrollToNode(hasTestTag("graphMore"))
            node("graphMore").performClick()
            node("graphNextWindow").performClick()
            node("graphPrevWindow").assertIsEnabled()
            node("graphRows").performScrollToNode(hasTestTag("graphNode:" + tail.address))
            node("graphNode:" + tail.address).assertIsDisplayed()
            proof("page")
        }
    }
}
