package io.github.kniv001.apkworkbench

import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.dex.DexReader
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

    private fun show(input: SmaliInput, tasks: SmaliTasks, owner: Int) {
        ui.runOnUiThread {
            ui.activity.setContent {
                MaterialTheme(colorScheme = androidx.compose.material3.darkColorScheme()) {
                    CompositionLocalProvider(LocalSmali provides tasks) {
                        DexPane(input.ws, input.entry, owner, {}, { error("Unexpected fallback") }) { error(it.name) }
                    }
                }
            }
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
        node("methodSmali").performClick()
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
