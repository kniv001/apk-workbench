package io.github.kniv001.apkworkbench

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.MemorySource
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.features.WorkspaceScreen
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private fun present(matcher: SemanticsMatcher) =
        compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

    private fun await(matcher: SemanticsMatcher) {
        compose.waitUntil(timeoutMillis = 10_000) { present(matcher) }
    }

    @Test
    fun openPageRecreateCloseFindAndReopen() {
        val app = compose.activity.application
        val sample = app.getString(R.string.sample_name)
        val next = app.getString(R.string.next)
        val files = app.getString(R.string.back_files)
        val close = app.getString(R.string.close_project)
        fun range(start: Long, end: Long) = hasText(app.getString(R.string.read_range, start, end, 8200L))
        fun closeProject() {
            if (present(hasContentDescription(files))) compose.onNodeWithContentDescription(files).performClick()
            compose.onNodeWithContentDescription(close).performClick()
        }

        compose.onNodeWithText(app.getString(R.string.try_sample)).performClick()
        await(hasTestTag("snapshot"))
        val revision = compose.onNodeWithTag("snapshot").fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
        compose.onNodeWithTag("entry:tiles/preview.bin").performScrollTo().performClick()
        await(range(1, 4096))
        compose.onNodeWithText(next).performClick()
        await(range(4097, 8192))
        compose.activityRule.scenario.recreate()
        compose.onNode(range(4097, 8192)).assertIsDisplayed()
        compose.onNodeWithText(next).performClick()
        await(range(8193, 8200))
        compose.onNodeWithText(next).assertIsNotEnabled()
        closeProject()

        compose.onNodeWithTag("search").performTextInput(sample)
        compose.onNode(hasText(sample) and hasClickAction() and !hasSetTextAction()).performScrollTo().performClick()
        await(hasTestTag("snapshot"))
        compose.onNodeWithTag("snapshot").assertTextEquals(revision)
        closeProject()
    }

    @Test
    fun phoneWidthNavigatesBetweenFilesAndPreview() {
        val app = compose.activity.application
        val source = MemorySource("phone", mapOf("hello.txt" to "Hello".toByteArray()))
        val workspace = ReadWorkspace.open(Project("Phone", source.key), source)
        val page = workspace.read(workspace.snapshot.entries.single().ref)
        compose.activityRule.scenario.onActivity { activity ->
            activity.setContent {
                MaterialTheme {
                    Box(Modifier.width(360.dp)) {
                        WorkspaceScreen(workspace, page, { _, _ -> }, {}, {})
                    }
                }
            }
        }
        compose.onNodeWithTag("fileContent").assertDoesNotExist()
        compose.onNodeWithTag("entry:hello.txt").performClick()
        compose.onNodeWithTag("fileContent").assertTextEquals("Hello")
        compose.onNodeWithText(app.getString(R.string.preview_hex)).performClick()
        compose.onNodeWithTag("fileContent").assertTextContains("48 65 6C 6C 6F", substring = true)
        compose.onNodeWithContentDescription(app.getString(R.string.back_files)).performClick()
        compose.onNodeWithTag("entry:hello.txt").assertIsDisplayed()
        workspace.close()
    }
}
