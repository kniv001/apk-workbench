package io.github.kniv001.apkworkbench

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.kniv001.apkworkbench.ai.GoEndpoint
import io.github.kniv001.apkworkbench.ai.GoTransport
import io.github.kniv001.apkworkbench.ai.ReplyModel
import io.github.kniv001.apkworkbench.features.GoDialog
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

    @Test fun trainingConsentIsBoundToOneVisibleQuestion() {
        val question = androidx.compose.runtime.mutableStateOf("probe")
        val fake = GoTransport { endpoint, key, _, _ ->
            check(endpoint == GoEndpoint.MODELS && key == null)
            """{"data":[{"id":"fixture","type":"chat","go":{"training":true},
                "cost":{"text":{"input":{"price":0},"output":{"price":0}}},
                "api":{"chat-completions":{"base_url":"https://opencode.ai/inference/go/openai/v1"}}}]}"""
                .byteInputStream()
        }
        val sent = mutableListOf<String>()
        compose.runOnUiThread {
            compose.activity.setContent {
                MaterialTheme {
                    GoDialog(question.value, dismiss = {}, transport = fake) { sent.add(it.name) }
                }
            }
        }
        await(hasTestTag("goConsent"))
        val consent = compose.onNodeWithTag("goConsent")
        val send = compose.onNodeWithTag("goSend")
        val field = compose.onNodeWithTag("goKey")
        consent.assertIsOff()
        field.performTextInput("test-only")
        send.assertIsNotEnabled()
        consent.performClick()
        send.assertIsEnabled()
        compose.runOnIdle { question.value = "different probe" }
        consent.assertIsOff()
        send.assertIsNotEnabled()
        consent.performClick()
        send.assertIsNotEnabled()
        field.performTextInput("test-only")
        send.assertIsEnabled().performClick()
        consent.assertIsOff()
        send.assertIsNotEnabled()
        compose.runOnIdle { check(sent == listOf("fixture")) }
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
            compose.onNodeWithTag("browseFiles").assertIsEnabled()
            tap("model")
            tap("enableModel")
            await(hasTestTag("send") and isEnabled())
        } finally {
            controller.close()
            source.close()
        }
    }
}
