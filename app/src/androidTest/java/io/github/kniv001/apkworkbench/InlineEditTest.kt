package io.github.kniv001.apkworkbench

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.kniv001.apkworkbench.core.edit.Editing
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.data.EditDatabase
import io.github.kniv001.apkworkbench.features.*
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class InlineEditTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun await(matcher: SemanticsMatcher) {
        compose.waitUntil(9000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun tap(tag: String) {
        await(hasTestTag(tag) and isEnabled())
        compose.onNodeWithTag(tag).performClick()
    }
    private fun text(value: String) = await(hasTestTag("fileContent") and hasText(value))
    private fun replace(value: String) = compose.onNodeWithTag("fileContent").performTextReplacement(value)
    private fun inbox() { tap("editOptions"); tap("openInbox") }

    @Test fun openEditLeaveSaveUndoAndRecover() {
        val files = mapOf("width.txt" to "32dp".toByteArray(), "empty.txt" to byteArrayOf())
        val ws = ReadWorkspace.open(Project("text", "fixture"), MemorySource("fixture", files))
        val db = EditDatabase(compose.activity, null)
        val editor = Editing(ws, db)
        val path = mutableStateOf("width.txt")
        fun switch(target: String) = compose.runOnIdle { path.value = target }
        try {
            compose.runOnUiThread {
                compose.activity.setContent {
                    val scope = rememberCoroutineScope()
                    val host = remember { EditHost(ws, db, scope, Mutex()) }
                    var history by remember { mutableStateOf(false) }
                    MaterialTheme {
                        Surface(Modifier.fillMaxSize()) {
                            Box(Modifier.safeDrawingPadding()) {
                                EditError(host)
                                if (history) EditsScreen(host) { history = false }
                                else CompositionLocalProvider(LocalFileDraft provides { history = true }) {
                                    WorkingText(host, path.value, false, {}) { error("Expected text") }
                                }
                            }
                        }
                    }
                }
            }
            text("32dp")
            assertTrue(editor.load().drafts.isEmpty())
            replace("28dp")
            switch("empty.txt")
            await(hasTestTag("fileContent") and !hasText("28dp"))
            switch("width.txt")
            text("32dp")
            assertEquals("28dp", editor.load().drafts.single().text)
            replace("24dp")
            tap("editOptions")
            tap("viewDiff")
            await(hasTestTag("after") and hasText("24dp"))
            tap("editBack")
            tap("saveEdit")
            switch("empty.txt")
            await(hasTestTag("fileContent") and !hasText("24dp"))
            switch("width.txt")
            text("24dp")
            await(hasText("V1", substring = true))
            inbox()
            tap("draft:1")
            text("28dp")
            tap("copyToCurrent")
            tap("confirmDraftAction")
            await(hasTestTag("saveEdit") and isEnabled())
            tap("editBack")
            tap("draft:3")
            tap("draftOptions")
            tap("compare:1")
            await(hasTestTag("after"))
            tap("editBack")
            tap("draftOptions")
            tap("deleteDraft")
            tap("confirmDraftAction")
            tap("undo")
            tap("confirmMove")
            tap("redo")
            tap("confirmMove")
            await(hasTestTag("undo") and isEnabled())
            tap("editBack")
            text("24dp")
            assertEquals("32dp", files.getValue("width.txt").decodeToString())
            assertEquals(1, editor.load().drafts.size)
        } finally {
            compose.runOnUiThread { compose.activity.setContent {} }
            compose.waitForIdle()
            db.close()
            ws.close()
        }
    }
}
