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
import androidx.compose.runtime.mutableStateOf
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
        val graph = ProjectGraphReader(ws, index(ws, db)).read()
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
        fun calls(): List<Dependency> {
            val graph = ProjectGraphReader(ws, index(ws, db)).read()
            val obj = graph.resolve("method/$owner->choose(I)I").single()
            return graph.outgoing[obj.key].orEmpty().filter { it.relation == Relation.CALL }
        }
        val before = calls()
        val replacement = ".locals 1\ninvoke-static {p0}, $owner->twice(I)I\nmove-result v0\nreturn v0"
        editor.commit(editor.preflight(editor.checkpoint(d, replacement).drafts.last()))
        val edge = calls().single()
        assertTrue(edge.evidence.startsWith("Overlay"))
        assertEquals("method/$owner->twice(I)I", edge.to!!.name.local)
        val next = editor.resources.inspect(editor.load(), d.path, d.field).draft
        editor.commit(editor.preflight(editor.checkpoint(next, ".locals 0\nreturn p0").drafts.last()))
        assertTrue(calls().isEmpty())
        editor.move(editor.load().head, false)
        assertEquals(edge, calls().single())
        editor.move(editor.load().head, false)
        assertEquals(before, calls())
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
            node("graphTab:1").performClick()
            node("graphNode:base:xml/res/layout/first.xml").assertExists()
            proof("references")
            node("graphNode:base:xml/res/layout/first.xml").performClick()
            node("graphAddress").assertTextContains("first.xml", substring = true)
            node("graphBack").performClick()
            node("graphCite").performClick()
            node("draft:" + ref.key).assertIsDisplayed()
            node("message").performTextInput("依赖图")
            node("send").performClick()
            node("answer").assertTextContains("28dp", substring = true)
            proof("chat")
            node("sent:" + ref.key).performClick()
            node("graphValue").assertTextContains("28dp", substring = true)
            node("graphOrigin").performClick()
            node("resourcePane").assertIsDisplayed()
        } finally {
            chat.close()
        }
    }
}
