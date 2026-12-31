package io.github.kniv001.apkworkbench

import android.database.sqlite.SQLiteDatabase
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
class CrossDexNavigationTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private val worker = "Ldev/kniv001/workbench/linksprobe/Worker;->"
    private val src = "apk/classes2.dex"
    private val dst = "apk/classes3.dex"
    private var citation: IndexRef? = null

    private fun exercise(block: (ReadWorkspace, ProjectIndex, SmaliTasks) -> Unit) {
        if (!BuildConfig.DEX_BROWSER) return
        val app = ui.activity.application
        val apk = File.createTempFile("links-", ".apk", app.cacheDir)
        val db = File.createTempFile("sections-", ".db", app.cacheDir)
        val store = SmaliStore(app, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val project = Project("links", "apk:links")
        try {
            instrumentation.context.assets.open("links-probe.apk").use { input ->
                apk.outputStream().use { input.copyTo(it) }
            }
            val source = ApkSource.mount(project.sourceKey, { ApkHandle(apk.inputStream(), "v1") },
                app.cacheDir, project.id) { false }
            ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace.use { ws ->
                try {
                    block(ws, ProjectIndex(ws.snapshot), SmaliTasks(store, scope))
                } finally {
                    ui.runOnUiThread { ui.activity.setContent {} }
                    ui.waitForIdle()
                    runBlocking { scope.coroutineContext.job.cancelAndJoin() }
                }
            }
        } finally {
            scope.cancel()
            store.close()
            SQLiteDatabase.deleteDatabase(db)
            apk.delete()
        }
    }

    private fun show(ws: ReadWorkspace, index: ProjectIndex, tasks: SmaliTasks, target: IndexRef? = null) {
        val entry = index.dexFiles.single { it.ref.path == (target?.path ?: src) }
        val links = DexLinks(index, target, { true }) { citation = it }
        ui.runOnUiThread {
            ui.activity.setContent {
                MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
                    Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                        val owner = remember(target) { mutableStateOf(target?.dexClass) }
                        CompositionLocalProvider(LocalSmali provides tasks, LocalDexLinks provides links) {
                            DexPane(ws, entry, owner.value, { owner.value = it }, { error("Open as") }, { error("$it") })
                        }
                    }
                }
            }
        }
    }

    private fun node(tag: String): SemanticsNodeInteraction {
        ui.waitUntil(10000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        return ui.onAllNodesWithTag(tag).onLast()
    }

    private fun proof(label: String) {
        if (InstrumentationRegistry.getArguments().getString("crossProof") != "true") return
        ui.waitForIdle()
        // The window manager may still be fading in a new dialog after Compose is idle.
        android.os.SystemClock.sleep(240)
        instrumentation.waitForIdleSync()
        val shot = instrumentation.uiAutomation.takeScreenshot()
        try {
            File(ui.activity.cacheDir, "cross-$label.png").outputStream().use {
                check(shot.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
        } finally { shot.recycle() }
    }

    private fun hit(ws: ReadWorkspace, index: ProjectIndex, path: String, table: DexIndex, signature: String) =
        DexReader(ws, index.dexFiles.single { it.ref.path == path }).search(table, worker + signature, 0).hits.single().id

    private fun assertMember(signature: String) {
        val matches = ui.onAllNodesWithText(worker + signature, substring = true)
        ui.waitUntil(10000) { matches.fetchSemanticsNodes().isNotEmpty() }
        matches.onLast().assertIsDisplayed()
        node("dexDestination").assertTextEquals("./$dst")
    }

    @Test fun searchOpensExactOverloadAndFieldAndRestoresQuery() = exercise { ws, index, tasks ->
        show(ws, index, tasks)
        node("dexMethods").performClick()
        node("dexScope").performClick()
        for ((table, sig) in listOf(DexIndex.METHOD to "scale(I)I", DexIndex.FIELD to "VALUE:I")) {
            val method = table == DexIndex.METHOD
            if (!method) node("dexFields").performClick()
            val query = "Worker;->$sig"
            node("dexSearch").performTextReplacement(query)
            val sourceId = hit(ws, index, src, table, sig)
            val destId = hit(ws, index, dst, table, sig)
            node("dexRow:$dst:$destId").assertIsDisplayed()
            if (method) proof("search")
            node("dexRow:$src:$sourceId").performClick()
            assertMember(sig)
            node("citeMember").performClick()
            val ref = ui.runOnIdle { checkNotNull(citation) }
            assertEquals(dst, ref.path)
            assertEquals(0, ref.dexClass)
            assertEquals(DexMemberId(method, destId), ref.dexMember)
            assertNull(ref.dexMethod)
            if (method) {
                proof("method")
                node("methodSmali").performClick()
                node("smaliText").assertIsDisplayed()
                proof("body")
                node("smaliClose").performClick()
            } else {
                ui.onNodeWithTag("methodSmali").assertDoesNotExist()
                proof("field")
                node("dexPopupClose").performClick()
            }
            node("dexJumpBack").performClick()
            node("dexSearch").assertTextContains(query)
            node("dexRow:$src:$sourceId").assertIsDisplayed()
        }
    }

    @Test fun smaliInstructionsOpenDeclarationsAndKeepTheCaller() = exercise { ws, index, tasks ->
        val dex = DexReader(ws, index.dexFiles.single { it.ref.path == src })
        val id = dex.detail(0).members.single { it.signature == "linked()I" }.index
        show(ws, index, tasks, index.file(src).copy(dexClass = 0))
        node("method:$id").performClick()
        node("methodSmali").performClick()
        val fieldLink = "smaliLink:${worker}VALUE:I"
        val methodLink = "smaliLink:${worker}scale(I)I"
        node(fieldLink).assertIsDisplayed()
        node(methodLink).assertIsDisplayed()
        proof("caller")
        node(fieldLink).performClick()
        assertMember("VALUE:I")
        node("dexPopupClose").performClick()
        node("dexJumpBack").performClick()
        node(methodLink).performClick()
        assertMember("scale(I)I")
        node("methodSmali").performClick()
        val body = ui.onAllNodesWithText("mul-int/lit8 v0, v0, 2", substring = true)
        ui.waitUntil(10000) { body.fetchSemanticsNodes().isNotEmpty() }
        body.onLast().assertIsDisplayed()
        proof("nested")
        node("smaliClose").performClick()
        node("dexJumpBack").performClick()
        node(fieldLink).assertIsDisplayed()
        node(methodLink).assertIsDisplayed()
    }

    @Test fun duplicateDeclarationsRequireAChoiceAndMissingTargetsStayUnresolved() = exercise { _, _, tasks ->
        val files = mutableMapOf<String, ByteArray>()
        java.util.zip.ZipInputStream(instrumentation.context.assets.open("links-probe.apk")).use { zip ->
            while (true) {
                val item = zip.nextEntry ?: break
                if (item.name.endsWith(".dex")) files["apk/" + item.name] = zip.readBytes()
            }
        }
        val copy = "apk/classes4.dex"
        files[copy] = files.getValue(dst)
        for (duplicate in listOf(true, false)) {
            if (!duplicate) { files.remove(dst); files.remove(copy) }
            val project = Project("own", "test")
            ReadWorkspace.open(project, MemorySource("test", files)).use { ws ->
                val index = ProjectIndex(ws.snapshot)
                val id = hit(ws, index, src, DexIndex.FIELD, "VALUE:I")
                show(ws, index, tasks)
                node("dexFields").performClick()
                node("dexRow:$id").performClick()
                val label = if (duplicate) R.string.dex_ambiguous else R.string.dex_reference_only
                val title = ui.activity.getString(label)
                ui.waitUntil(10000) { ui.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
                ui.onNodeWithTag("dexDestination").assertDoesNotExist()
                if (duplicate) {
                    node("dexCandidate:1").assertTextContains(copy, substring = true)
                    proof("duplicate")
                    node("dexCandidate:0").performClick()
                    assertMember("VALUE:I")
                } else {
                    ui.onNodeWithTag("dexCandidate:0").assertDoesNotExist()
                    proof("missing")
                }
                ui.runOnUiThread { ui.activity.setContent {} }
                ui.waitForIdle()
            }
        }
    }

    private fun declaration(ws: ReadWorkspace, index: ProjectIndex, method: Boolean, sig: String): IndexRef {
        val table = if (method) DexIndex.METHOD else DexIndex.FIELD
        return index.file(dst).copy(dexClass = 0, dexMember = DexMemberId(method, hit(ws, index, dst, table, sig)))
    }

    private fun checkHighlight(text: String) {
        node("usageHighlight").assertIsDisplayed().assertTextContains(text, substring = true)
    }

    @Test fun usageListSelectsTheSecondCallAndReturnsToDeclaration() = exercise { ws, index, tasks ->
        val target = declaration(ws, index, true, "scale(I)I")
        show(ws, index, tasks, target)
        node("dexUsages").performClick()
        node("usageRow:2").assertIsDisplayed().assertTextContains("update(I)I", substring = true)
        proof("calls")
        node("usageRow:2").performClick()
        checkHighlight("invoke-static")
        proof("invoke")
        node("citeMember").performClick()
        val second = ui.runOnIdle { checkNotNull(citation) }
        assertEquals(src, second.path)
        assertEquals(UsageKind.CALL, second.dexSite!!.kind)
        node("smaliClose").performClick()
        node("usageRow:1").performClick()
        checkHighlight("Worker;->scale(I)I")
        node("citeMember").performClick()
        val first = ui.runOnIdle { checkNotNull(citation) }
        assertEquals(first.dexMember, second.dexMember)
        assertNotEquals(first.key, second.key)
        assertTrue(first.dexSite!!.pc < second.dexSite.pc)
        node("smaliClose").performClick()
        node("usagesClose").performClick()
        node("methodSmali").performClick()
        node("smaliText").assertIsDisplayed()
        node("dexUsages").performClick()
        node("usageRow:2").assertIsDisplayed()
    }

    @Test fun readsAndWritesJumpToDifferentOriginalInstructions() = exercise { ws, index, tasks ->
        show(ws, index, tasks, declaration(ws, index, false, "VALUE:I"))
        node("dexUsages").performClick()
        node("usageRow:3").assertTextContains("<clinit>", substring = true)
        proof("fields")
        for ((position, op) in listOf(1 to "sput", 2 to "sget")) {
            node("usageRow:$position").performClick()
            checkHighlight(op)
            node("usageLocation").assertTextContains(src, substring = true)
            proof(op)
            node("smaliClose").performClick()
        }
        node("usagesClose").performClick()
        node("dexPopupClose").assertIsDisplayed()
    }

    @Test fun unusedDeclarationAndScopedReadWriteQuestions() = exercise { ws, index, tasks ->
        val field = declaration(ws, index, false, "VALUE:I")
        fun ask(command: String, count: Int, kind: UsageKind, refs: List<IndexRef>) {
            val view = ProjectIndex(ws.snapshot, refs)
            val reply = usageAnswer(command, view, ws, true) { false }!!
            assertEquals(reply, count, view.evidence.size)
            assertTrue(reply, view.evidence.all { it.dexSite?.kind == kind })
        }
        ask("谁读取了这个字段？", 2, UsageKind.READ, listOf(field, index.group(Area.CODE)))
        ask("谁写入 Worker;->VALUE:I", 2, UsageKind.WRITE, emptyList())
        ask("谁写入了这个字段？", 1, UsageKind.WRITE, listOf(field))
        val unused = declaration(ws, index, true, "<init>()V")
        show(ws, index, tasks, unused)
        node("dexUsages").performClick()
        node("usageEmpty").assertIsDisplayed()
        proof("empty")
    }

    @Test fun usageToolRespectsScopeAndRestoresSitesAfterDatabaseReopen() = exercise { ws, index, tasks ->
        val target = declaration(ws, index, false, "VALUE:I")
        val args = JSONObject().put("path", dst).put("section", "fields").put("usages_id", target.dexMember!!.index)
        fun context(view: ProjectIndex, mode: WorkspaceAccess = WorkspaceAccess.FILES) =
            WorkspaceContext(ws, view, "apk", WorkspaceGrant(mode), emptyList())
        val reader = context(index)
        assertTrue(context(index, WorkspaceAccess.INDEX).call("inspect_dex", args) { false }.has("error"))
        val restricted = context(ProjectIndex(ws.snapshot, listOf(target)))
        val local = restricted.call("inspect_dex", args) { false }
        assertFalse(local.toString().contains(src))
        assertEquals(1, local.getJSONArray("items").length())
        assertTrue(reader.call("inspect_dex", args.put("usage_cursor", "0:-1:0:5")) { false }.has("error"))
        args.remove("usage_cursor")
        val empty = reader.call("inspect_dex", args) { false }
        assertEquals(0, empty.getJSONArray("items").length())
        val source = reader.call("inspect_dex", args.put("usage_cursor", empty.getString("next_usage_cursor"))) { false }
        assertEquals(3, source.getJSONArray("items").length())
        assertFalse(source.toString().contains(".registers"))
        val sites = reader.evidence.filter { it.dexSite != null }
        assertEquals(3, sites.map { it.key }.distinct().size)
        val write = sites.single { it.dexSite?.kind == UsageKind.WRITE }
        assertEquals(src, write.path)
        val app = ui.activity.application
        val name = "sites-${java.util.UUID.randomUUID()}.db"
        try {
            SessionDatabase(app, name).use { db ->
                db.recover("links")
                val session = db.load("links").selected
                val turn = Turn("sites", "v1", references = listOf(write))
                db.begin(session, turn)
                assertTrue(db.checkpoint(session, turn.copy(status = ReplyState.COMPLETE, evidence = sites)))
            }
            val turn = SessionDatabase(app, name).use { it.load("links").turns.single() }
            assertEquals(sites, turn.evidence)
            assertEquals(write, turn.references.single())
            val detail = dexAnswer("这是什么", ProjectIndex(ws.snapshot, listOf(write)), ws, true) { false }!!
            assertTrue(detail.contains("Worker;->VALUE:I"))
            show(ws, index, tasks, turn.references.single())
            checkHighlight("sput")
        } finally { app.deleteDatabase(name) }
    }

    @Test fun offlineChatSearchOpensItsSourceAndCanCiteItAgain() = chatNavigation(false)
    @Test fun offlineChatUsageSourceOpensTheExactCall() = chatNavigation(true)

    private fun chatNavigation(reverse: Boolean) = exercise { ws, index, tasks ->
        val chat = ChatController(SessionDatabase(ui.activity.application, null), DemoModel(true))
        val id = hit(ws, index, dst, DexIndex.METHOD, "scale(I)I")
        val ref = if (!reverse) index.file(dst).copy(dexClass = 0, dexMember = DexMemberId(true, id))
        else {
            val query = DexUsages(DexCatalog(ws, index.dexFiles), index.dexFiles.single { it.ref.path == dst },
                DexMemberId(true, id))
            index.member(query.page(UsageCursor(1)).hits.first().address)
        }
        try {
            chat.attach(ws)
            ui.runOnUiThread {
                ui.activity.setContent {
                    MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
                        Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                            val active = remember { mutableStateOf<IndexRef?>(null) }
                            val target = active.value
                            if (target == null) {
                                ChatScreen(ws, chat, {}, {}, index) { active.value = it }
                            } else {
                                val entry = index.related(target).single()
                                val links = DexLinks(index, target, index::accepts) {
                                    chat.reference(checkNotNull(chat.state.value.conversation).selected, it)
                                    active.value = null
                                }
                                CompositionLocalProvider(LocalSmali provides tasks, LocalDexLinks provides links) {
                                    DexPane(ws, entry, target.dexClass, {}, {}, { error("$it") })
                                }
                            }
                        }
                    }
                }
            }
            node("message").performTextInput(if (reverse) "谁调用了 Worker;->scale(I)I" else "查找方法 Worker;->scale(I)I")
            node("send").performClick()
            node("source:" + ref.key).assertIsDisplayed()
            val turn = chat.state.value.conversation!!.turns.single()
            assertEquals(ReplyState.COMPLETE, turn.status)
            assertEquals(ref, turn.evidence.first())
            assertEquals(if (reverse) 3 else 1, turn.evidence.size)
            assertTrue(turn.answer.contains(if (reverse) src else dst))
            proof(if (reverse) "usage-chat" else "chat")
            node("source:" + ref.key).performClick()
            if (reverse) checkHighlight("Worker;->scale(I)I")
            else {
                node("methodSmali").performClick()
                node("smaliText").assertIsDisplayed()
                ui.onNodeWithText("mul-int/lit8", substring = true).assertIsDisplayed()
            }
            node("citeMember").performClick()
            node("draft:" + ref.key).assertIsDisplayed()
        } finally {
            ui.runOnUiThread { ui.activity.setContent {} }
            ui.waitForIdle()
            chat.close()
        }
    }

    @Test fun chatToolPagesAndReopensOnlyAuthorizedMembersAfterRestart() = exercise { ws, index, tasks ->
        fun context(scope: ProjectIndex, access: WorkspaceAccess = WorkspaceAccess.FILES) =
            WorkspaceContext(ws, scope, "apk", WorkspaceGrant(access), emptyList())
        val reader = context(index)
        val limited = context(ProjectIndex(ws.snapshot, listOf(index.file(src))))
        val refs = mutableListOf<IndexRef>()
        for ((section, sig) in listOf("methods" to "scale(I)I", "fields" to "VALUE:I")) {
            val page = JSONObject().put("section", section).put("query", worker + sig).put("file_index", 0)
            assertTrue(context(index, WorkspaceAccess.INDEX).call("inspect_dex", page) { false }.has("error"))
            val first = reader.call("inspect_dex", page) { false }
            assertEquals(0, first.getJSONArray("items").length())
            val second = reader.call("inspect_dex", page.put("file_index", first.getInt("next_file_index"))
                .put("offset", first.getInt("next_offset"))) { false }
            assertEquals(src, second.getString("path"))
            val id = second.getJSONArray("items").getJSONObject(0).getInt("id")
            val args = JSONObject().put("path", src).put("section", section).put("resolve_id", id)
            val hidden = limited.call("inspect_dex", args) { false }
            assertEquals("MISSING", hidden.getString("status"))
            assertFalse(hidden.toString().contains(dst))
            val found = reader.call("inspect_dex", args) { false }
            assertEquals("FOUND", found.getString("status"))
            val target = found.getJSONArray("declarations").getJSONObject(0)
            assertEquals(dst, target.getString("path"))
            val member = DexMemberId(section == "methods", target.getInt("id"))
            refs += reader.evidence.single { it.path == dst && it.dexMember == member }
        }
        val prompt = "查找方法 Worker;->scale(I)I"
        assertTrue(dexAnswer(prompt, index, ws, true) { false }!!.contains(dst))
        assertEquals(refs.first(), index.evidence.single())
        val app = ui.activity.application
        val name = "refs-${java.util.UUID.randomUUID()}.db"
        try {
            SessionDatabase(app, name).use { db ->
                db.recover("links")
                val session = db.load("links").selected
                val turn = Turn(prompt, "v1", references = refs)
                db.begin(session, turn)
                assertTrue(db.checkpoint(session, turn.copy(status = ReplyState.COMPLETE, evidence = refs)))
            }
            val restored = SessionDatabase(app, name).use { it.load("links").turns.single() }
            assertEquals(refs, restored.evidence)
            assertEquals(refs, restored.references)
            val field = restored.evidence.last()
            val scoped = ProjectIndex(ws.snapshot, listOf(field))
            val detail = dexAnswer("字段", scoped, ws, true) { false }!!
            assertTrue(detail.contains(worker + "VALUE:I"))
            assertFalse(detail.contains("scale("))
            show(ws, index, tasks, field)
            node("dexPopupClose").assertIsDisplayed()
            ui.onNodeWithText(worker + "VALUE:I", substring = true).assertIsDisplayed()
        } finally { app.deleteDatabase(name) }
    }
}
