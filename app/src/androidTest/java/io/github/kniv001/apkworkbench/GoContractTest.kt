package io.github.kniv001.apkworkbench

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.ai.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.session.*
import io.github.kniv001.apkworkbench.core.workspace.MemorySource
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.data.SessionDatabase
import io.github.kniv001.apkworkbench.features.ChatController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.InputStream

/** Uses the real parser and session controller with a synthetic transport. No credentials or network. */
@RunWith(AndroidJUnit4::class)
class GoContractTest {
    private val regular = GoModel("fixture", training = false)
    private val contributor = GoModel("fixture", training = true)
    private val catalog = """{"data":[{"type":"chat","id":"fixture",
        "cost":{"text":{"input":{"price":0,"cache":{"read":0}},"output":{"price":0}}},
        "api":{"chat-completions":{"base_url":"https://opencode.ai/inference/go/openai/v1"}},
        "go":{"training":false}}]}"""
    private val ok = """{"usage":{"rolling":{"status":"ok"},"weekly":{"status":"ok"},"monthly":{"status":"ok"}}}"""
    private val events = """
        : keepalive
        data: {"choices":[{"delta":{"role":"assistant"}}]}

        data: {"choices":[{"delta":{"content":"第一步"}}]}

        data: {"choices":[{"delta":{"content":"，检查文件。"}}]}

        data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

        data: [DONE]
    """.trimIndent()

    private inner class Fixture : GoTransport {
        var models = catalog
        var usage = ok
        var response = events
        var rateLimited = false
        val sessions = mutableListOf<String>()
        val bodies = mutableListOf<String>()
        val calls = mutableListOf<GoEndpoint>()
        override fun open(endpoint: GoEndpoint, key: String?, session: String?, body: String?): InputStream {
            calls += endpoint
            assertTrue(endpoint.url.startsWith("https://opencode.ai/inference/go/"))
            val text = when (endpoint) {
                GoEndpoint.MODELS -> models
                GoEndpoint.USAGE -> usage
                GoEndpoint.CHAT -> {
                    sessions += requireNotNull(session)
                    bodies += requireNotNull(body)
                    if (rateLimited) throw GoRateLimited()
                    response
                }
            }
            return text.byteInputStream()
        }
    }

    @Test fun rejectAnyPriceMissingFieldsOtherRoutesAndLimitedPlansBeforePosting() {
        val cases = listOf(
            catalog.replace("false", "\"true\""),
            catalog.replace("false", "null"),
            catalog.replace("training", "unknown"),
            catalog.replaceFirst("price\":0", "price\":1"),
            catalog.replace("output\":{\"price\":0", "output\":{\"price\":9"),
            catalog.replace("read\":0", "read\":1"),
            catalog.replace("price", "other"),
            catalog.replace("/go/", "/"),
            catalog.replace("chat-completions", "responses"),
        )
        for (bad in cases) {
            val fake = Fixture().apply { models = bad }
            assertTrue(GoCatalog.candidates(fake).isEmpty())
            assertThrows(GoDenied::class.java) { GoCatalog.check(fake, "test-only", regular) }
            assertEquals(listOf(GoEndpoint.MODELS, GoEndpoint.MODELS), fake.calls)
        }
        val limited = Fixture().apply { usage = ok.replaceFirst("ok", "rate-limited") }
        assertThrows(GoDenied::class.java) { GoCatalog.check(limited, "test-only", regular) }
        assertEquals(listOf(GoEndpoint.MODELS, GoEndpoint.USAGE), limited.calls)
    }

    @Test fun preferNonTrainingThenUnrestrictedAndRejectPolicyChanges() {
        val training = catalog.replace("false", "true")
        val other = training.replace("fixture", "a").replace("\"training\":true", "\"training\":true,\"limited_regions\":true")
        val rows = listOf(other, training, catalog.replace("fixture", "z"))
            .joinToString(",") { it.substringAfter("[").substringBeforeLast("]") }
        val fake = Fixture().apply { models = """{"data":[$rows]}""" }
        assertEquals(listOf("z", "fixture", "a"), GoCatalog.candidates(fake).map { it.name })
        assertThrows(GoDenied::class.java) { GoCatalog.check(fake, "test-only", regular) }
        fake.models = catalog
        assertThrows(GoDenied::class.java) { GoCatalog.check(fake, "test-only", contributor, true) }
        fake.models = training.replaceFirst("price\":0", "price\":1")
        assertThrows(GoDenied::class.java) { GoCatalog.check(fake, "test-only", contributor, true) }
        assertTrue(fake.calls.all { it == GoEndpoint.MODELS })
    }

    @Test fun trainingRequiresEnabledPreferenceAndZeroCost() {
        val fake = Fixture().apply { models = catalog.replace("false", "true") }
        fun ask(allow: Boolean) = runBlocking {
            GoReply(contributor, "test-only", fake, allowTraining = allow).stream("OK", "p", 1).toList()
        }
        assertThrows(GoDenied::class.java) { ask(false) }
        assertTrue(fake.calls.isEmpty())
        assertEquals(listOf("第一步", "，检查文件。"), ask(true))
        assertEquals(listOf(GoEndpoint.MODELS, GoEndpoint.USAGE, GoEndpoint.CHAT), fake.calls)
        assertThrows(GoDenied::class.java) { ask(false) }
        fake.usage = ok.replaceFirst("ok", "limited")
        assertThrows(GoDenied::class.java) { ask(true) }
        assertEquals(1, fake.bodies.size)
    }

    @Test fun removingKeyDuringPreflightPreventsChatRequest() = runBlocking {
        val store = object : GoAccountStore {
            var account: GoAccount? = GoAccount("test-only", false, mapOf("p" to regular))
            override fun read() = account
            override fun write(account: GoAccount) { this.account = account }
            override fun clear() { account = null }
        }
        val fake = Fixture()
        lateinit var provider: GoProvider
        provider = GoProvider(store, GoTransport { endpoint, key, session, body ->
            if (endpoint == GoEndpoint.USAGE) runBlocking { provider.clear() }
            fake.open(endpoint, key, session, body)
        })
        provider.restore()
        val pending = provider.reply("p", regular)
        assertThrows(GoDenied::class.java) { runBlocking { pending.stream("probe", "p", 1).toList() } }
        assertEquals(listOf(GoEndpoint.MODELS, GoEndpoint.USAGE), fake.calls)
        assertTrue(fake.bodies.isEmpty())
    }

    @Test fun parseChunksAndIsolateConversationHeaders() = runBlocking {
        val transport = Fixture()
        val model = GoReply(regular, "test-only", transport)
        val result = model.stream("Plan", "a", 1).toList()
        assertEquals(listOf("第一步", "，检查文件。"), result)
        model.stream("More", "a", 1).toList()
        model.stream("More", "a", 2).toList()
        model.stream("More", "b", 1).toList()
        assertEquals(3, transport.sessions.toSet().size)
        assertEquals(transport.sessions[0], transport.sessions[1])
        assertEquals(4, transport.bodies.size)
        val first = JSONObject(transport.bodies.first())
        assertEquals(1, first.getJSONArray("messages").length())
        assertEquals("Plan", first.getJSONArray("messages").getJSONObject(0).getString("content"))
        assertFalse(first.has("tools"))
        assertFalse(transport.bodies.any { "test-only" in it })
    }

    @Test fun incompleteStreamsAndToolRequestsNeverRetry() {
        for (bad in listOf(events.substringBefore("data: [DONE]"), "data: [DONE]",
            "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{}]}}]}\ndata: [DONE]",
            "data: {\"error\":{\"message\":\"failed\"}}", "data: " + " ".repeat(2097152))) {
            val transport = Fixture().apply { response = bad }
            val model = GoReply(regular, "test-only", transport)
            assertThrows(java.io.IOException::class.java) { runBlocking { model.stream("probe", "p", 1).toList() } }
            assertEquals(1, transport.bodies.size)
        }
    }

    @Test fun simulatedGoUsesRealTimelineAndPreservesProviderOnReopen() = runBlocking {
        val db = SessionDatabase(InstrumentationRegistry.getInstrumentation().targetContext, null)
        val project = Project("secret-name", "demo")
        val workspace = ReadWorkspace.open(project, MemorySource("demo", mapOf("hidden.txt" to byteArrayOf(1))))
        val fake = Fixture()
        val prefs = object : GoAccountStore {
            override fun read() = GoAccount("test-only", false, mapOf(project.id to regular))
            override fun write(account: GoAccount) = error("Unexpected update")
            override fun clear() = error("Unexpected reset")
        }
        val app = ChatController(db, ReplyModel { _, _ -> error("No fallback") }, GoProvider(prefs, fake))
        val go = regular
        suspend fun waitFor(match: (Conversation) -> Boolean) = withTimeout(5000) {
            app.state.mapNotNull { it.conversation }.first(match)
        }
        try {
            app.attach(workspace)
            val id = waitFor { true }.selected
            val ref = io.github.kniv001.apkworkbench.core.objects.ProjectIndex(workspace.snapshot).file("hidden.txt")
            app.reference(id, ref)
            waitFor { it.references == listOf(ref) }
            app.send(id, "with reference", go)
            app.draft(id, "kept")
            assertTrue(waitFor { it.draft == "kept" }.turns.isEmpty())
            assertTrue(fake.bodies.isEmpty())
            app.reference(id, ref, remove = true)
            app.send(id, "probe", go)
            val full = waitFor { it.turns.lastOrNull()?.status == ReplyState.COMPLETE }
            assertEquals("第一步，检查文件。", full.turns.single().answer)
            assertFalse(fake.bodies.single().contains("hidden.txt"))
            assertFalse(fake.bodies.single().contains("secret-name"))
            fake.models = catalog.replace("false", "true")
            app.send(id, "blocked", go)
            waitFor { it.turns.lastOrNull()?.status == ReplyState.BLOCKED }
            fake.models = catalog
            fake.rateLimited = true
            app.send(id, "limited", go)
            waitFor { it.turns.lastOrNull()?.status == ReplyState.RATE_LIMITED }
            fake.rateLimited = false
            fake.response = events.substringBefore("data: [DONE]")
            app.send(id, "partial", go)
            waitFor { it.turns.lastOrNull()?.status == ReplyState.PROVIDER_FAILED }
            app.select(project.id, null)
            waitFor { it.selected != id }
            app.select(project.id, id)
            val history = waitFor { it.selected == id }.turns
            assertEquals(4, history.size)
            assertEquals(ReplyState.RATE_LIMITED, history[2].status)
            assertTrue(history.all { it.goModel == "fixture" })
            assertEquals("第一步，检查文件。", history.last().answer)
            assertEquals(3, fake.bodies.size)
        } finally {
            app.close()
            workspace.close()
        }
    }
}
