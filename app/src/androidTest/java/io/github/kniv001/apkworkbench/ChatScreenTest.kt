package io.github.kniv001.apkworkbench

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.kniv001.apkworkbench.ai.GoEndpoint
import io.github.kniv001.apkworkbench.ai.GoTransport
import io.github.kniv001.apkworkbench.ai.ReplyModel
import io.github.kniv001.apkworkbench.ai.GoProvider
import io.github.kniv001.apkworkbench.data.GoKeyStore
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.MemorySource
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.data.SessionDatabase
import io.github.kniv001.apkworkbench.features.ChatController
import io.github.kniv001.apkworkbench.features.ChatScreen
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ChatScreenTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private fun await(matcher: SemanticsMatcher) {
        compose.waitUntil(timeoutMillis = 8000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun tap(tag: String) {
        await(hasTestTag(tag))
        compose.onNodeWithTag(tag).performClick()
    }

    @Test fun selectRemoteOnceAndSendTwiceWithoutReenteringKey() {
        val app = compose.activity.application
        val vault = GoKeyStore(app, "test-" + java.util.UUID.randomUUID())
        val sent = java.util.concurrent.CopyOnWriteArrayList<String>()
        val fake = GoTransport { endpoint, key, _, body ->
            check(key == "test-only")
            when (endpoint) {
                GoEndpoint.MODELS -> {
                    val row = """{"id":"alpha","type":"chat","go":{"training":true},
                        "cost":{"text":{"input":{"price":0},"output":{"price":0}}},
                        "api":{"chat-completions":{"base_url":"https://opencode.ai/inference/go/openai/v1"}}}"""
                    """{"data":[$row,${row.replace("alpha", "beta")}]}"""
                }
                GoEndpoint.USAGE ->
                    """{"usage":{"rolling":{"status":"ok"},"weekly":{"status":"ok"},"monthly":{"status":"ok"}}}"""
                GoEndpoint.CHAT -> {
                    sent.add(requireNotNull(body))
                    """data: {"choices":[{"delta":{"content":"reply ${sent.size}"}}]}
                       |data: [DONE]""".trimMargin()
                }
            }.byteInputStream()
        }
        val go = GoProvider(vault, fake)
        val controller = ChatController(SessionDatabase(app, null), ReplyModel { _, _ -> error("No fallback") }, go)
        val source = ReadWorkspace.open(Project("Fixture", "demo"), MemorySource("demo", emptyMap()))
        try {
            controller.attach(source)
            compose.runOnUiThread {
                compose.activity.setContent { MaterialTheme { ChatScreen(source, controller, {}, {}) } }
            }
            await(hasTestTag("message"))
            compose.onNodeWithTag("message").performTextInput("retained draft")
            tap("model")
            tap("goSettings")
            compose.onNodeWithTag("apiSettings").assertIsDisplayed()
            compose.onNodeWithTag("chat").assertDoesNotExist()
            compose.onNodeWithTag("goKey").performTextInput("temporary")
            tap("settingsBack")
            compose.onNodeWithTag("message").assertTextContains("retained draft")
            compose.onNodeWithTag("message").performTextClearance()
            tap("model")
            tap("goSettings")
            compose.onNodeWithTag("goSave").assertIsNotEnabled()
            compose.onNodeWithTag("goTraining").assertIsOff()
            compose.onNodeWithTag("goKey").performTextInput("test-only")
            tap("goSave")
            await(hasText(app.getString(R.string.go_none)))
            compose.onNodeWithTag("goModel:beta").assertDoesNotExist()
            tap("goSettings")
            compose.onNodeWithTag("keySaved").assertIsDisplayed()
            compose.onNodeWithText("test-only").assertDoesNotExist()
            tap("goTraining")
            tap("goSave")
            await(hasTestTag("goModel:alpha"))
            compose.onNodeWithTag("enableModel").assertIsSelected()
            compose.onNodeWithTag("modelSearch").performTextInput("BET")
            compose.onNodeWithTag("goModel:alpha").assertDoesNotExist()
            compose.onNodeWithTag("goSettings").assertIsDisplayed()
            tap("goModel:beta")
            await(hasTestTag("model") and hasText("beta"))
            for (n in 1..2) {
                compose.onNodeWithTag("message").performTextInput("probe $n")
                tap("send")
                await(hasText("reply $n"))
                await(hasTestTag("send"))
                compose.onNodeWithTag("goKey").assertDoesNotExist()
            }
            check(sent.size == 2 && sent.all { org.json.JSONObject(it).getString("model") == "beta" })
            tap("model")
            await(hasTestTag("goModel:beta"))
            compose.onNodeWithTag("goModel:beta").assertIsSelected()
            tap("goSettings")
            tap("goClear")
            await(hasTestTag("model") and hasText(app.getString(R.string.chat_model)))
            check(vault.read() == null)
        } finally {
            controller.close()
            source.close()
            vault.clear()
        }
    }

    @Test fun readingPositionStaysFixedWhileTheSameReplyGrows() {
        val app = compose.activity.application
        val chunks = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val controller = ChatController(SessionDatabase(app, null), ReplyModel { _, _ ->
            flow { for (chunk in chunks) emit(chunk) }
        })
        val source = ReadWorkspace.open(Project("Fixture", "demo"), MemorySource("demo", emptyMap()))
        fun append(first: Int) {
            val text = (first until first + 48).joinToString("") { "Line $it   ·   内容继续生成\n" }
            check(chunks.trySend(text).isSuccess)
            await(hasText("Line " + (first + 47), substring = true))
            compose.waitForIdle()
        }
        fun top() = compose.onNodeWithTag("answer").getUnclippedBoundsInRoot().top
        fun readEarlier() {
            compose.onNodeWithTag("timeline").performTouchInput {
                swipe(center.copy(y = height * .2f), center.copy(y = height * .8f), durationMillis = 520)
            }
            compose.waitForIdle()
            compose.onNodeWithTag("state:STREAMING").assertIsNotDisplayed()
        }
        try {
            controller.attach(source)
            compose.runOnUiThread {
                compose.activity.setContent { MaterialTheme { ChatScreen(source, controller, {}, {}) } }
            }
            await(hasTestTag("message"))
            compose.onNodeWithTag("message").performTextInput("long response")
            tap("send")
            append(1)
            compose.onNodeWithTag("state:STREAMING").assertIsDisplayed()
            readEarlier()
            val before = top()
            append(49)
            val after = top()
            check(before == after) { "Text moved while reading: $before -> $after" }
            tap("jumpToLatest")
            append(97)
            compose.onNodeWithTag("state:STREAMING").assertIsDisplayed()
            compose.onNodeWithTag("jumpToLatest").assertDoesNotExist()
            readEarlier()
            compose.onNodeWithTag("timeline").performTouchInput { swipeUp() }
            compose.waitForIdle()
            compose.onNodeWithTag("jumpToLatest").assertDoesNotExist()
            compose.onNodeWithTag("state:STREAMING").assertIsDisplayed()
            readEarlier()
            val paused = top()
            append(145)
            chunks.close()
            await(hasTestTag("send"))
            check(paused == top()) { "Reply completion moved the reader" }
            tap("jumpToLatest")
            compose.onNodeWithTag("jumpToLatest").assertDoesNotExist()
        } finally {
            chunks.close()
            controller.close()
            source.close()
        }
    }

    @Test fun composeSendStopSwitchAndRestoreDraft() {
        val app = compose.activity.application
        // This isolated database never touches the user's history, even when tests run repeatedly.
        val controller = ChatController(SessionDatabase(app, null), ReplyModel { _, _ ->
            flow {
                emit("partial answer")
                awaitCancellation()
            }
        })
        val source = ReadWorkspace.open(Project("Fixture", "demo"), MemorySource("demo", emptyMap()))
        try {
            controller.attach(source)
            compose.runOnUiThread {
                compose.activity.setContent {
                    MaterialTheme { ChatScreen(source, controller, {}, {}) }
                }
            }
            await(hasTestTag("message"))
            compose.onNodeWithTag("message").performTextInput("first question")
            tap("send")
            await(hasText("partial answer"))
            tap("stop")
            await(hasTestTag("state:CANCELLED"))
            compose.onNodeWithTag("message").performTextInput("saved draft")
            tap("sessions")
            tap("newChat")
            await(hasText(app.getString(R.string.chat_intro)))
            compose.onNodeWithTag("prompt").assertDoesNotExist()
            tap("sessions")
            await(hasText("first question"))
            compose.onNodeWithText("first question").performClick()
            await(hasTestTag("state:CANCELLED"))
            compose.onNodeWithTag("message").assertTextContains("saved draft")
            compose.onNodeWithTag("answer").assertTextEquals("partial answer")
            tap("model")
            tap("disableModel")
            await(hasText(app.getString(R.string.chat_off)))
            compose.onNodeWithTag("send").assertIsNotEnabled()
            compose.onNodeWithTag("browseStructure").assertIsEnabled()
            tap("model")
            tap("enableModel")
            await(hasTestTag("send") and isEnabled())
        } finally {
            controller.close()
            source.close()
        }
    }
}
