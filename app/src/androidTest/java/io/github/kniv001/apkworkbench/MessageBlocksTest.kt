package io.github.kniv001.apkworkbench

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.kniv001.apkworkbench.ai.ReplyModel
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.session.ReplyBlock
import io.github.kniv001.apkworkbench.core.session.ReplyStream
import io.github.kniv001.apkworkbench.core.workspace.MemorySource
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.data.SessionDatabase
import io.github.kniv001.apkworkbench.features.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.flow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class MessageBlocksTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun show(content: @Composable () -> Unit) {
        compose.runOnUiThread {
            compose.activity.setContent {
                MaterialTheme(colorScheme = darkColorScheme()) {
                    Surface(Modifier.fillMaxSize()) { Box(Modifier.safeDrawingPadding()) { content() } }
                }
            }
        }
    }

    private fun await(matcher: SemanticsMatcher) {
        compose.waitUntil(8000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun inlineRunsKeepIncompleteDelimitersAndCodeLiteral() {
        val text = replyText("# 结构\n- **粗体** *斜体* ~~旧~~ <u>新</u> `**x**` \\* \n**未完成", Color.Gray)
        assertEquals("结构\n•  粗体 斜体 旧 新 **x** * \n**未完成", text.text)
        val styles = text.spanStyles.map { it.item }
        assertTrue(styles.count { it.fontWeight == FontWeight.Bold } >= 2)
        assertTrue(styles.any { it.fontFamily == FontFamily.Monospace })
        assertTrue(styles.any { it.fontStyle == FontStyle.Italic })
        assertTrue(styles.any { it.textDecoration == TextDecoration.Underline })
        assertTrue(styles.any { it.textDecoration == TextDecoration.LineThrough })
        assertEquals("config/a_b_c.txt", replyText("config/a_b_c.txt", Color.Gray).text)
    }

    @Test fun liveAndStoredChatRenderTheSamePanels() {
        val resume = CompletableDeferred<Unit>()
        val controller = ChatController(SessionDatabase(compose.activity.application, null), ReplyModel { _, _ ->
            flow {
                emit("**配色方案**  ·  `palette.json`\n\n``")
                emit("`json\n{\n")
                resume.await()
                emit("  \"sky\": \"#9AC7F5\"\n}\n```\n\n")
                emit("| 色彩 | 色值 | 用途 |\n| --- | --- | --- |\n")
                emit("| **天蓝** | `#9AC7F5` | 背景 |\n| 松绿 | `#2F7057` | 标记 |")
            }
        })
        val source = ReadWorkspace.open(Project("山海图集", "demo"), MemorySource("demo", emptyMap()))
        val prompt = "展示配色文件和主要色值"
        try {
            controller.attach(source)
            show { ChatScreen(source, controller, {}, {}) }
            await(hasTestTag("message"))
            compose.onNodeWithTag("message").performTextInput(prompt)
            compose.onNodeWithTag("send").performClick()
            await(hasText("{"))
            compose.onNodeWithTag("answer").assertTextEquals("配色方案  ·  palette.json")
            compose.onNodeWithTag("stop").assertExists()
            resume.complete(Unit)
            await(hasText("松绿"))
            await(hasTestTag("send"))
            compose.onAllNodesWithTag("expandPanel").assertCountEquals(2)
            compose.onNodeWithTag("codePreview").assertTextContains("\"sky\"", substring = true)
            compose.onNodeWithTag("sessions").performClick()
            await(hasTestTag("newChat"))
            compose.onNodeWithTag("newChat").performClick()
            await(hasText(compose.activity.getString(R.string.chat_intro)))
            compose.onNodeWithTag("sessions").performClick()
            await(hasText(prompt))
            compose.onNodeWithText(prompt).performClick()
            await(hasText("松绿"))
            compose.onAllNodesWithTag("expandPanel").assertCountEquals(2)
            compose.onNodeWithText("天蓝").assertExists()
        } finally {
            resume.complete(Unit)
            controller.close()
            source.close()
        }
    }

    @Test fun longCodeHasOneBoundedPreviewAndLazyDetail() {
        val code = (1..700).joinToString("\n") { "val x$it = $it" }
        show { ReplyBlocksView(listOf(ReplyBlock.Code("kotlin", code))) }
        compose.onNodeWithTag("codePreview").assertTextContains("…", substring = true)
        compose.onNodeWithText("val x700", substring = true).assertDoesNotExist()
        compose.onNodeWithTag("expandPanel").performClick()
        compose.onNodeWithTag("codeDetail").performScrollToIndex(699)
        compose.onNodeWithText("val x700 = 700").assertIsDisplayed()
        compose.onNodeWithTag("closePanel").performClick()
        compose.onNodeWithTag("panelDetail").assertDoesNotExist()
    }

    @Test fun longTableHeaderCannotHideRows() {
        val blocks = ReplyStream().update("H".repeat(1600) + "|key\n---|---\nfirst|last", false)
        show { Box(Modifier.width(300.dp)) { ReplyBlocksView(blocks) } }
        compose.onNodeWithTag("expandPanel").performClick()
        compose.onNodeWithTag("tableDetail").performScrollToIndex(1)
        compose.onNode(hasText("last") and hasAnyAncestor(hasTestTag("tableDetail"))).assertIsDisplayed()
    }

    @Test fun wideTableScrollsIndependentlyAndDetailsReachLastRow() {
        val raw = "File|Kind|Size|Notes\n---|---|---|---\n" +
            (1..300).joinToString("\n") { "item$it|bin|$it|note$it" }
        val blocks = ReplyStream().update(raw, false)
        show { Box(Modifier.width(300.dp)) { ReplyBlocksView(blocks) } }
        compose.onNodeWithText("item4").assertDoesNotExist()
        compose.onNodeWithTag("tableScroll").performTouchInput { swipeLeft() }
        compose.onNodeWithText("note1").assertIsDisplayed()
        compose.onNodeWithTag("expandPanel").performClick()
        compose.onNodeWithTag("tableDetail").performScrollToIndex(299)
        compose.onNodeWithText("item300").assertIsDisplayed()
        compose.onNodeWithTag("closePanel").performClick()
        compose.onNodeWithText("note1").assertIsDisplayed()
    }
}
