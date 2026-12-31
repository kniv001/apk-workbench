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
import io.github.kniv001.apkworkbench.core.dex.DexCatalog
import io.github.kniv001.apkworkbench.core.dex.DexUsages
import io.github.kniv001.apkworkbench.core.dex.UsageCursor
import io.github.kniv001.apkworkbench.core.dex.DexCursor
import io.github.kniv001.apkworkbench.core.dex.DexMemberId
import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.dex.DexReader
import io.github.kniv001.apkworkbench.core.dex.DexIndex
import io.github.kniv001.apkworkbench.core.dex.search
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.data.*
import io.github.kniv001.apkworkbench.features.DexPane
import io.github.kniv001.apkworkbench.features.LocalSmali
import java.io.File
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SmaliTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()

    private fun exercise(large: Boolean = false, block: (SmaliInput, SmaliStore, SmaliTasks, () -> Unit) -> Unit) {
        val app = ui.activity.application
        val db = File.createTempFile("sections-", ".db", app.cacheDir)
        val apk = File.createTempFile("fixture-", ".apk", app.cacheDir)
        val store = SmaliStore(app, db)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val project = Project("smali", "apk:smali")
        var stamp = "v1"
        try {
            if (large) File(app.cacheDir, "access-probe.apk").copyTo(apk, overwrite = true)
            else instrumentation.context.assets.open("method-probe.apk").use { input ->
                apk.outputStream().use { input.copyTo(it) }
            }
            val source = ApkSource.mount(project.sourceKey, { ApkHandle(apk.inputStream(), stamp) },
                app.cacheDir, project.id) { false }
            ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace.use { ws ->
                val entry = ws.snapshot.entries.single { it.ref.path == "apk/classes2.dex" }
                try {
                    block(SmaliInput(ws, entry), store, SmaliTasks(store, scope)) { stamp = "v2" }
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

    private fun node(tag: String): SemanticsNodeInteraction {
        ui.waitUntil(15000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        return ui.onNodeWithTag(tag)
    }

    private fun show(input: SmaliInput, tasks: SmaliTasks, owner: Int?) {
        ui.runOnUiThread {
            ui.activity.setContent {
                MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
                    Surface(Modifier.fillMaxSize().safeDrawingPadding()) {
                        CompositionLocalProvider(LocalSmali provides tasks) {
                            val selected = remember { mutableStateOf(owner) }
                            DexPane(input.ws, input.entry, selected.value, { selected.value = it }, { error("Unexpected fallback") }) { error(it.name) }
                        }
                    }
                }
            }
        }
    }

    @Test fun searchSymbolsOpenOverloadAndShowExternalReference() = exercise { input, _, tasks, _ ->
        val dex = DexReader(input.ws, input.entry)
        val target = dex.detail(0).members.single { it.signature == "score(I)I" }
        show(input, tasks, null)
        node("dexMethods").performClick()
        node("dexSearch").performTextReplacement("score(i)i")
        node("dexMatches").assertIsDisplayed()
        node("dexRow:${target.index}").performClick()
        node("methodSmali").performClick()
        node("smaliText").assertIsDisplayed()
        ui.onNodeWithText("add-int/lit8", substring = true).assertIsDisplayed()
        node("smaliClose").performClick()
        node("dexOwner").performClick()
        node("dexRow:${target.index}").assertIsDisplayed()
        val ref = (0 until dex.header.methods).first { "Ljava/lang/Object;-><init>" in dex.methodSymbol(it) }
        node("dexSearch").performTextReplacement("Object;-><init>")
        node("dexRow:$ref").performClick()
        ui.waitUntil(10000) {
            ui.onAllNodesWithText(ui.activity.getString(R.string.dex_reference_only), substring = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithTag("methodSmali").assertDoesNotExist()
    }

    @Test fun largeDexSearchAndRestoreScroll() {
        if (InstrumentationRegistry.getArguments().getString("dexSearchUi") != "true") return
        exercise(large = true) { input, store, tasks, _ ->
            val log = File(ui.activity.cacheDir, "dex-search.txt")
            val dex = DexReader(input.ws, input.entry)
            log.writeText("dex=${input.entry.size} methods=${dex.header.methods} strings=${dex.header.strings}\n")
            fun scan(index: DexIndex, query: String, expected: Int): List<Int> {
                input.ws.trim()
                val apk = input.ws.indexedSource as ApkSource
                val before = apk.stats()
                val bytes = input.ws.stats().bytesRead
                val ids = mutableListOf<Int>()
                val start = System.nanoTime()
                var first = -1L
                var cursor = 0
                var batches = 0
                while (cursor < index.size(dex.header)) {
                    val page = DexReader(input.ws, input.entry).search(index, query, cursor)
                    assertEquals(0, page.skipped)
                    assertTrue(page.next > cursor)
                    if (first < 0 && page.hits.isNotEmpty()) first = (System.nanoTime() - start) / 1000
                    cursor = page.next
                    batches++
                    page.hits.mapTo(ids) { it.id }
                }
                val elapsed = (System.nanoTime() - start) / 1000
                val after = apk.stats()
                log.appendText("$index query=$query count=${ids.size} batches=$batches firstUs=$first elapsedUs=$elapsed " +
                    "window=${input.ws.stats().bytesRead - bytes} archive=${after.archiveBytes - before.archiveBytes} " +
                    "inflated=${after.inflatedBytes - before.inflatedBytes}\n")
                assertEquals(expected, ids.size)
                assertEquals(ids.distinct().sorted(), ids)
                return ids
            }
            val ids = scan(DexIndex.METHOD, "calc0(I)I", 1336)
            scan(DexIndex.STRING, "Payload1335;", 1)
            val catalog = DexCatalog(input.ws, ProjectIndex(input.ws.snapshot).dexFiles)
            assertEquals(3, catalog.files.size)
            val start = System.nanoTime()
            var cursor: DexCursor? = DexCursor()
            var pages = 0
            val bytes = input.ws.stats().bytesRead
            val hits = mutableListOf<Pair<String, Int>>()
            while (cursor != null) {
                val page = catalog.page(DexIndex.METHOD, "Payload1335;->calc0(I)I", cursor)
                assertFalse(page.unavailable)
                assertEquals(0, page.batch.skipped)
                page.batch.hits.mapTo(hits) { page.entry.ref.path to it.id }
                pages++
                cursor = page.next
            }
            assertEquals(listOf(input.entry.ref.path to ids.last()), hits)
            val found = System.nanoTime()
            val target = catalog.resolve(input.entry, DexMemberId(true, ids.last())).unique!!
            assertEquals(input.entry, target.entry)
            assertEquals(ids.last(), target.member!!.index)
            log.appendText("multiFiles=${catalog.files.size} pages=$pages last=${ids.last()} " +
                "scanUs=${(found - start) / 1000} resolveUs=${(System.nanoTime() - found) / 1000} " +
                "window=${input.ws.stats().bytesRead - bytes}\n")
            val runtime = Runtime.getRuntime()
            fun heapKiB() = (runtime.totalMemory() - runtime.freeMemory()) / 1024
            val heapStart = heapKiB()
            var high = heapStart
            val pssStart = android.os.Debug.getPss()
            val reverseStart = System.nanoTime()
            val readAt = input.ws.stats().bytesRead
            val stats = (input.ws.indexedSource as ApkSource).stats()
            val usages = DexUsages(catalog, input.entry, target.member!!)
            var at: UsageCursor? = UsageCursor()
            var visited = 0
            var steps = 0
            var skipped = 0
            while (at != null) {
                val page = usages.page(at)
                assertTrue(page.hits.isEmpty())
                high = maxOf(high, heapKiB())
                visited += page.scanned
                skipped += page.skipped
                steps++
                at = page.next
            }
            val after = (input.ws.indexedSource as ApkSource).stats()
            log.appendText("reversePages=$steps scanned=$visited skipped=$skipped " +
                "elapsedUs=${(System.nanoTime() - reverseStart) / 1000} window=${input.ws.stats().bytesRead - readAt} " +
                "archive=${after.archiveBytes - stats.archiveBytes} inflated=${after.inflatedBytes - stats.inflatedBytes}\n")
            log.appendText("heapStartKiB=$heapStart heapPageHighKiB=$high pssStartKiB=$pssStart pssEndKiB=${android.os.Debug.getPss()}\n")
            assertTrue(visited >= 8000)
            assertEquals(0, skipped)
            show(input, tasks, null)
            node("dexMethods").performClick()
            node("dexSearch").performTextReplacement("calc0(I)I")
            for (pos in 0..608 step 32) {
                node("dexMatches").performScrollToIndex(pos)
                node("dexRow:${ids[pos]}").assertIsDisplayed()
            }
            store.readableDatabase.rawQuery("SELECT count(*) FROM sections", null).use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
            instrumentation.uiAutomation.takeScreenshot().let { screen ->
                File(ui.activity.cacheDir, "dex-search.png").outputStream().use {
                    check(screen.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                screen.recycle()
            }
            node("dexRow:${ids[608]}").performClick()
            node("methodSmali").performClick()
            node("smaliText").assertIsDisplayed()
            node("smaliClose").performClick()
            node("dexOwner").performClick()
            node("dexRow:${ids[608]}").assertIsDisplayed()
            node("dexMatches").performScrollToIndex(0)
            node("dexRow:${ids[0]}").assertIsDisplayed()
            node("dexSearch").performTextReplacement("no-such-method")
            node("dexSearch").performTextReplacement("Payload1335;->calc0")
            node("dexRow:${ids.last()}").assertIsDisplayed()
            log.appendText("jump=608 restored=true lastId=${ids.last()} sectionsBeforeSelection=0\n")
        }
    }

    @Test fun largeDexBackgroundControls() {
        if (InstrumentationRegistry.getArguments().getString("smaliUi") != "true") return
        exercise(large = true) { input, _, tasks, _ ->
            show(input, tasks, 1)
            node("openSmali").performClick()
            node("smaliText").performScrollToIndex(30)
            node("smaliTask").performClick()
            ui.waitUntil(20000) { tasks.state.value.progress.next >= 5 }
            node("smaliClose").performClick()
            val before = tasks.state.value.progress.next
            ui.waitUntil(20000) { tasks.state.value.progress.next > before }
            node("openSmali").performClick()
            node("smaliHit").assertIsDisplayed()
            node("smaliTask").performClick()
            ui.waitUntil(10000) { tasks.state.value.phase == WorkPhase.PAUSED }
            val paused = tasks.state.value.progress.next
            node("smaliClear").assertIsDisplayed()
            instrumentation.uiAutomation.takeScreenshot().let { screen ->
                File(ui.activity.cacheDir, "smali-large.png").outputStream().use {
                    check(screen.compress(Bitmap.CompressFormat.PNG, 100, it))
                }
                screen.recycle()
            }
            node("smaliTask").performClick()
            ui.waitUntil(15000) { tasks.state.value.progress.next >= paused + 8 }
            node("smaliNext").performClick()
            node("smaliText").assertIsDisplayed()
            node("smaliTask").performClick()
            ui.waitUntil(10000) { tasks.state.value.phase == WorkPhase.PAUSED }
            node("smaliClear").performClick()
            ui.waitUntil(10000) { tasks.state.value.phase == WorkPhase.IDLE }
            runBlocking { assertNull(tasks.previous(input)) }
        }
    }

    @Test fun browseSwitchAndReturnToDiskThenPrecompute() = exercise { input, _, tasks, _ ->
        show(input, tasks, 0)
        node("openSmali").performClick()
        node("smaliText").assertIsDisplayed()
        node("smaliNext").performClick()
        node("smaliText").assertIsDisplayed()
        node("smaliPrev").performClick()
        node("smaliHit").assertIsDisplayed()
        node("smaliClose").performClick()
        val member = DexReader(input.ws, input.entry).detail(0).members.single { it.signature == "score(I)I" }
        node("dexMembers").performScrollToNode(hasTestTag("method:${member.index}"))
        node("method:${member.index}").performClick()
        val preview = node("methodSmali").assertIsDisplayed()
        ui.onNodeWithText("->score(I)I", substring = true).assertIsDisplayed()
        preview.performClick()
        node("smaliText").assertIsDisplayed()
        ui.onNodeWithText("add-int/lit8", substring = true).assertIsDisplayed()
        node("smaliTask").performClick()
        node("smaliDone").assertIsDisplayed()
        assertEquals(0, tasks.state.value.progress.skipped)
        if (InstrumentationRegistry.getArguments().getString("smaliProof") == "true") {
            val screen = instrumentation.uiAutomation.takeScreenshot()
            File(ui.activity.cacheDir, "smali-view.png").outputStream().use {
                check(screen.compress(Bitmap.CompressFormat.PNG, 100, it))
            }
            screen.recycle()
        }
    }

    @Test fun isolateOverlayRebuildCorruptSectionsAndCheckSourceOnHits() = exercise { input, store, tasks, change ->
        runBlocking {
            val cls = DexReader(input.ws, input.entry).detail(0)
            val member = cls.members.single { it.signature == "score(I)I" }
            suspend fun read(source: SmaliInput = input) = tasks.open(source, 0, member.index)
            val original = read()
            assertFalse(original.hit)
            assertTrue(read().hit)
            store.writableDatabase.execSQL("UPDATE sections SET payload=x'00'")
            assertEquals(original, read())
            store.writableDatabase.execSQL("UPDATE sections SET bytes=2147483647")
            assertEquals(original, read())
            val id = input.ws.snapshot.id
            val scope = id.editScope()
            val draft = Draft(scope, 1, 1, Head(), input.entry.ref.path, "", "", ".locals 0\nreturn p0",
                methodKey(cls.owner.descriptor, member.signature))
            val unsaved = EditBook(scope, drafts = listOf(draft))
            assertTrue(read(SmaliInput(input.ws, input.entry, unsaved)).hit)
            val saved = EditBook(scope, Head(1, 1), 1, versions = listOf(Version(1, Review(draft))))
            val overlay = SmaliInput(input.ws, input.entry, saved)
            val edited = read(overlay)
            assertFalse(edited.hit)
            assertTrue(edited.text.contains("return p0"))
            assertTrue(read(overlay).hit)
            assertEquals(original.text, read().text)
            store.checkpoint(input.key, SmaliProgress(1))
            assertNull(tasks.previous(overlay))
            tasks.forget(id.projectId)
            assertNull(tasks.previous(input))
            assertFalse(read().hit)
            change()
            try {
                read()
                fail("A hit cannot bypass snapshot checks")
            } catch (e: WorkspaceException) {
                assertEquals(Problem.CHANGED, e.problem)
            }
        }
    }
}
