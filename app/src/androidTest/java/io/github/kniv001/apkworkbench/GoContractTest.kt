package io.github.kniv001.apkworkbench

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.ai.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.objects.IndexRef
import io.github.kniv001.apkworkbench.core.objects.Area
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
        val replies = ArrayDeque<String>()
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
                    if (response == "timeout") throw java.net.SocketTimeoutException()
                    if (response == "connection") throw java.net.SocketException()
                    replies.removeFirstOrNull() ?: response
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
        assertEquals(4096, first.getInt("max_tokens"))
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
            waitFor { it.turns.lastOrNull()?.status == ReplyState.INCOMPLETE }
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

    @Test fun replyEndReasonsAndPartialTextSurviveReloadWithoutRetry() = runBlocking {
        val db = SessionDatabase(InstrumentationRegistry.getInstrumentation().targetContext, null)
        val ws = openFixture()
        val fake = Fixture()
        val grant = WorkspaceGrant(WorkspaceAccess.FILES)
        val prefs = object : GoAccountStore {
            override fun read() = GoAccount("test-only", false, mapOf(sample.id to regular), mapOf(sample.id to grant))
            override fun write(account: GoAccount) = error("Unexpected update")
            override fun clear() = error("Unexpected reset")
        }
        val app = ChatController(db, ReplyModel { _, _ -> error("No fallback") }, GoProvider(prefs, fake))
        suspend fun waitFor(match: (Conversation) -> Boolean) = withTimeout(5000) {
            app.state.mapNotNull { it.conversation }.first(match)
        }
        try {
            app.attach(ws)
            val id = waitFor { true }.selected
            val partial = "第一步，检查文件。"
            val ends = listOf(
                ReplyState.OUTPUT_LIMIT to events.replace("\"stop\"", "\"length\""),
                ReplyState.FILTERED to events.replace("\"stop\"", "\"content_filter\""),
                ReplyState.SERVICE_ERROR to events.replace("\"stop\"", "\"error\""),
                ReplyState.INCOMPLETE to events.substringBefore("data: [DONE]"),
                ReplyState.TIMED_OUT to "timeout",
                ReplyState.CONNECTION_FAILED to "connection",
                ReplyState.LOCAL_LIMIT to events.replace("，检查文件。", "x".repeat(MAX_ANSWER - 4) + "🌊"),
                ReplyState.COMPLETE to events.replace("，检查文件。", "长".repeat(2100)),
            )
            for ((status, data) in ends) {
                fake.response = data
                app.send(id, status.name, regular, grant)
                val turn = waitFor {
                    it.turns.lastOrNull()?.let { t -> t.prompt == status.name && t.status != ReplyState.STREAMING } == true
                }.turns.last()
                assertEquals(status, turn.status)
                val expected = when (status) {
                    ReplyState.TIMED_OUT, ReplyState.CONNECTION_FAILED -> ""
                    ReplyState.LOCAL_LIMIT -> "第一步" + "x".repeat(MAX_ANSWER - 4)
                    ReplyState.COMPLETE -> "第一步" + "长".repeat(2100)
                    else -> partial
                }
                assertEquals(expected, turn.answer)
            }
            assertEquals(ends.size, fake.bodies.size)
            assertTrue(fake.bodies.all { JSONObject(it).getInt("max_tokens") == 4096 })
            assertTrue(fake.bodies.none { partial in it })
            val history = db.load(sample.id).turns
            assertEquals(ends.map { it.first }, history.map { it.status })
            assertEquals(partial, history.first().answer)
        } finally {
            app.close()
            ws.close()
        }
    }

    private fun tool(name: String, args: String, id: String = "call_1"): String {
        val a = JSONObject.quote(args.take(4))
        val b = JSONObject.quote(args.drop(4))
        return """
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"$id","type":"function","function":{"name":"$name","arguments":$a}}]}}]}
            data: {"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":$b}}]}}]}
            data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}
            data: [DONE]
        """.trimIndent()
    }

    private val sample = Project("Fixture", "content://private-binding")
    private fun openFixture() = ReadWorkspace.open(sample, MemorySource(sample.sourceKey, mapOf(
        "assets/one.txt" to "abc123XYZ".toByteArray(), "assets/key.pem" to "SECRET".toByteArray(),
        "data/note.csv" to "EXCLUDED".toByteArray(), "binary.dat" to byteArrayOf(0, 1, -1),
    )))

    @Test fun scopeCannotBeWidenedByPathOrHistory() {
        openFixture().use { ws ->
            val all = ProjectIndex(ws.snapshot)
            val refs = listOf(all.file("assets/one.txt"))
            val grant = WorkspaceGrant(WorkspaceAccess.FILES)
            val saved = Turn("previous", ws.snapshot.id.revision, answer = "related", status = ReplyState.COMPLETE,
                goModel = regular.name, contextId = grant.id, references = refs)
            val old = saved.copy(prompt = "excluded history")
            val index = ProjectIndex(ws.snapshot, refs)
            val context = WorkspaceContext(ws, index, "directory", grant, listOf(
                saved, old.copy(contextId = "revoked"), old.copy(revision = "changed"),
                old.copy(references = emptyList()), old.copy(goModel = "other"), old.copy(status = ReplyState.CANCELLED),
            ))
            val body = context.messages("ask", regular.name).toString()
            assertTrue("previous" in body && "related" in body && "one.txt" in body)
            for (secret in listOf("abc123", "private-binding", "excluded history", "key.pem", "note.csv", "binary.dat")) {
                assertFalse(secret in body)
            }
            for (path in listOf("../data/note.csv", "data/note.csv", "/assets/one.txt", "assets/../assets/one.txt",
                "content://private-binding", "assets/key.pem", "assets/ONE.txt")) {
                assertTrue(context.call("read_file", JSONObject().put("path", path)) { false }.has("error"))
            }
            val find = context.call("search_files", JSONObject().put("query", "note")) { false }
            assertEquals(0, find.getJSONArray("items").length())
            val dir = context.call("list_directory", JSONObject().put("path", "./assets")) { false }
            assertEquals(1, dir.getJSONArray("items").length())
            val file = JSONObject().put("path", "./assets/one.txt").put("offset", 3).put("length", 3)
            assertEquals("123", context.call("read_file", file) { false }.getString("content"))
            assertTrue(context.call("read_file", file.put("length", 999999)) { false }.has("error"))
            assertTrue(context.call("write_file", file) { false }.has("error"))
        }
    }

    @Test fun jniToolHonorsBothSidesOfTheScopeAndPersistsExactNavigation() = runBlocking {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val apk = mapOf(
            "classes.dex" to assets.open("jni-probe.dex").use { it.readBytes() },
            "lib/arm64-v8a/libbridge.so" to assets.open("jni64.elf").use { it.readBytes() },
            "other.so" to assets.open("jni32.elf").use { it.readBytes() },
        )
        val project = Project("links", "test")
        ReadWorkspace.open(project, MemorySource("test", apk)).use { ws ->
            val index = ProjectIndex(ws.snapshot)
            val dex = index.file("classes.dex")
            val so = index.file("lib/arm64-v8a/libbridge.so")
            fun context(refs: List<IndexRef>, access: WorkspaceAccess = WorkspaceAccess.FILES) =
                WorkspaceContext(ws, ProjectIndex(ws.snapshot, refs), "directory", WorkspaceGrant(access), emptyList())
            val scope = listOf(dex, so)
            val args = JSONObject().put("query", "tone__I")
            for (denied in listOf(context(scope, WorkspaceAccess.INDEX), context(listOf(dex)), context(listOf(so)))) {
                assertFalse(denied.jniAvailable)
                assertTrue(denied.call("inspect_jni", args) { false }.has("error"))
            }
            val reader = context(scope)
            if (!BuildConfig.JNI_BROWSER) {
                assertFalse(reader.jniAvailable)
                assertTrue(reader.call("inspect_jni", args) { false }.has("error"))
                return@use
            }
            for (path in listOf("../other.so", "other.so", "/classes.dex", "content://classes.dex")) {
                assertTrue(reader.call("inspect_jni", JSONObject().put("path", path)) { false }.has("error"))
            }
            val result = reader.call("inspect_jni", args) { false }
            val item = result.getJSONArray("items").getJSONObject(0)
            assertEquals(1, result.getJSONArray("items").length())
            assertEquals("PARAMETERS", item.getString("match"))
            val method = dex.copy(dexClass = item.getInt("class_index"), dexMethod = item.getInt("method_id"))
            val export = so.copy(soSymbol = "Java_dev_probe_Bridge_tone__I")
            val pair = listOf(method, export)
            assertEquals(pair, reader.evidence)
            assertEquals(export.soSymbol, item.getString("export"))
            assertFalse("Java_dev_probe" in context(pair, WorkspaceAccess.INDEX).messages("ask", "m").toString())
            val db = SessionDatabase(InstrumentationRegistry.getInstrumentation().targetContext, null)
            db.use {
                it.recover(project.id)
                it.saveReferences(it.load(project.id).selected, pair)
                assertEquals(pair, it.load(project.id).references)
            }
            val fake = Fixture()
            fake.replies += tool("inspect_jni", """{"path":"classes.dex","query":"tone"}""")
            GoReply(regular, "test-only", fake).stream("JNI", project.id, 1, context(pair)).toList()
            assertTrue("inspect_jni" in fake.bodies.first())
            assertTrue("PARAMETERS" in fake.bodies.last())
            assertTrue(fake.bodies.none { "other.so" in it || "tone__Ljava" in it })
            val offline = DemoModel(true).inWorkspace("JNI", ProjectIndex(ws.snapshot, pair), ws) { false }.toList().joinToString()
            assertTrue("tone(I)I" in offline && "tone__I" in offline && "tone__Ljava" !in offline)
        }
        Unit
    }

    @Test fun soToolRequiresReadPermissionAndOnlyCitesScopedMetadata() = runBlocking {
        val raw = InstrumentationRegistry.getInstrumentation().context.assets.open("palette64.elf").use { it.readBytes() }
        val project = Project("own", "test")
        ReadWorkspace.open(project, MemorySource("test", mapOf("lib.so" to raw, "hidden.so" to raw))).use { ws ->
            val index = ProjectIndex(ws.snapshot)
            val args = JSONObject().put("path", "lib.so")
            fun context(access: WorkspaceAccess, scope: ProjectIndex = index) =
                WorkspaceContext(ws, scope, "directory", WorkspaceGrant(access), emptyList())
            val meta = context(WorkspaceAccess.INDEX)
            assertFalse(meta.soAvailable)
            assertTrue(meta.call("inspect_so", args) { false }.has("error"))
            val files = context(WorkspaceAccess.FILES)
            if (!BuildConfig.SO_BROWSER) {
                assertFalse(files.soAvailable)
                assertTrue(files.call("inspect_so", args) { false }.has("error"))
                return@use
            }
            val ref = index.file("lib.so")
            val scoped = context(WorkspaceAccess.FILES, ProjectIndex(ws.snapshot, listOf(ref)))
            for (bad in listOf("hidden.so", "../lib.so", "content://lib.so", "/lib.so")) {
                assertTrue(scoped.call("inspect_so", JSONObject().put("path", bad)) { false }.has("error"))
            }
            assertTrue(scoped.call("inspect_so", args.put("section", "unknown")) { false }.has("error"))
            val rows = scoped.call("inspect_so", args.put("section", "exports").put("query", "java_")) { false }
            assertEquals(1, rows.getJSONArray("items").length())
            assertEquals("Java_dev_probe_Palette_tone", rows.getJSONArray("items").getString(0))
            val fake = Fixture()
            fake.replies += tool("inspect_so", """{"path":"lib.so"}""")
            GoReply(regular, "test-only", fake).stream("dependencies", project.id, 1, files).toList()
            assertTrue("inspect_so" in fake.bodies.first() && "libm.so" !in fake.bodies.first())
            assertTrue("libm.so" in fake.bodies.last() && "Java_dev_probe" !in fake.bodies.last())
            assertEquals(listOf(ref, index.group(Area.CODE)), files.evidence)
        }
        Unit
    }

    @Test fun dexToolUsesOnlyVisibleFilesAndReplaysNoRawCode() = runBlocking {
        val data = InstrumentationRegistry.getInstrumentation().context.assets.open("browse-probe.dex").use { it.readBytes() }
        val project = Project("own", "source")
        ReadWorkspace.open(project, MemorySource("source", mapOf("one.dex" to data, "other.dex" to data))).use { ws ->
            val ref = ProjectIndex(ws.snapshot).file("one.dex")
            val index = ProjectIndex(ws.snapshot, listOf(ref))
            fun context(access: WorkspaceAccess) = WorkspaceContext(ws, index, "directory", WorkspaceGrant(access), emptyList())
            val meta = context(WorkspaceAccess.INDEX)
            val args = JSONObject().put("path", "one.dex").put("class_index", 0)
            assertTrue(meta.call("inspect_dex", args) { false }.has("error"))
            assertFalse("inspect_dex" in WorkspaceTools.schema(meta.allowRead, meta.dexAvailable).toString())
            val reader = context(WorkspaceAccess.FILES)
            if (!BuildConfig.DEX_BROWSER) {
                assertFalse(reader.dexAvailable)
                assertTrue(reader.call("inspect_dex", args) { false }.has("error"))
                return@use
            }
            for (bad in listOf("other.dex", "../one.dex", "/one.dex", "content://one.dex")) {
                assertTrue(reader.call("inspect_dex", JSONObject().put("path", bad)) { false }.has("error"))
            }
            val symbols = JSONObject().put("path", "one.dex").put("section", "methods").put("query", "tone")
            assertTrue(meta.call("inspect_dex", symbols) { false }.has("error"))
            val search = context(WorkspaceAccess.FILES)
            val found = search.call("inspect_dex", symbols) { false }
            assertEquals(2, found.getJSONArray("items").length())
            assertTrue("Palette;->tone(I)I" in found.toString())
            assertFalse("山海" in found.toString() || "code_item" in found.toString())
            assertTrue(search.call("inspect_dex", symbols.put("class_index", 0)) { false }.has("error"))
            symbols.remove("class_index")
            assertTrue(search.call("inspect_dex", symbols.put("section", "strings")) { false }.has("error"))
            symbols.remove("query")
            assertTrue(search.call("inspect_dex", symbols.put("section", "fields")) { false }
                .getJSONArray("items").length() >= 2)
            assertTrue(search.call("inspect_dex", symbols.put("offset", 1000000)) { false }.has("error"))
            assertTrue(reader.call("inspect_dex", args.put("class_index", 1)) { false }.has("error"))
            assertTrue(reader.call("inspect_dex", args.put("class_index", -1)) { false }.has("error"))
            val fake = Fixture()
            fake.replies += tool("inspect_dex", """{"path":"one.dex"}""")
            fake.replies += tool("inspect_dex", """{"path":"one.dex","class_index":0,"query":"tone"}""", "member")
            GoReply(regular, "test-only", fake).stream("methods", project.id, 1, reader).toList()
            assertEquals(3, fake.bodies.size)
            assertTrue("inspect_dex" in fake.bodies.first())
            assertFalse("Palette" in fake.bodies.first())
            assertTrue("dev.probe.Palette" in fake.bodies[1])
            val reply = JSONObject(fake.bodies.last()).getJSONArray("messages")
            val results = JSONObject(reply.getJSONObject(reply.length() - 1).getString("content"))
            assertEquals(2, results.getJSONArray("items").length())
            assertTrue("tone(I)I" in results.toString())
            assertTrue(fake.bodies.none { "山海" in it || "other.dex" in it || "code_item" in it })
            assertEquals(listOf(ref.copy(dexClass = 0)), reader.evidence)
        }
        Unit
    }

    @Test fun fragmentedToolCallsReturnBoundedRangesAndSources() = runBlocking {
        openFixture().use { ws ->
            val fake = Fixture()
            val index = ProjectIndex(ws.snapshot)
            val context = WorkspaceContext(ws, index, "directory", WorkspaceGrant(WorkspaceAccess.FILES), emptyList())
            fake.replies += tool("search_files", """{"query":"one.txt"}""")
            fake.replies += tool("read_file", """{"path":"assets/one.txt","offset":3,"length":3}""", "r")
            val reply = GoReply(regular, "test-only", fake)
            val answer = reply.stream("ask", sample.id, 1, context).toList()
            assertEquals(listOf("第一步", "，检查文件。"), answer)
            assertEquals(3, fake.bodies.size)
            assertEquals(1, fake.sessions.distinct().size)
            assertTrue("read_file" in fake.bodies.first())
            assertTrue("inspect_objects" in fake.bodies.first())
            assertTrue(fake.bodies.none { "abc123" in it || "EXCLUDED" in it || "SECRET" in it || "private-binding" in it })
            val messages = JSONObject(fake.bodies.last()).getJSONArray("messages")
            val last = messages.getJSONObject(messages.length() - 1)
            assertEquals("r", last.getString("tool_call_id"))
            assertEquals("123", JSONObject(last.getString("content")).getString("content"))
            assertEquals(index.file("assets/one.txt"), context.evidence.first())
            val secret = context.call("read_file", JSONObject().put("path", "assets/key.pem")) { false }
            assertTrue(secret.has("error"))
            val bin = context.call("read_file", JSONObject().put("path", "binary.dat")) { false }
            assertEquals("0001ff", bin.getString("content"))
        }
    }

    @Test fun metadataOnlyDoesNotReadFilesAndToolLoopStops() = runBlocking {
        openFixture().use { ws ->
            val fake = Fixture()
            val ctx = WorkspaceContext(ws, ProjectIndex(ws.snapshot), "directory", WorkspaceGrant(WorkspaceAccess.INDEX), emptyList())
            val call = tool("read_file", """{"path":"assets/one.txt"}""")
            repeat(3) { fake.replies += call }
            GoReply(regular, "test-only", fake).stream("query", sample.id, 1, ctx).toList()
            assertEquals(4, fake.bodies.size)
            assertFalse("read_file" in fake.bodies.first())
            assertFalse("inspect_objects" in fake.bodies.first())
            assertTrue(fake.bodies.none { "abc123" in it })
            assertFalse(JSONObject(fake.bodies.last()).has("tools"))
            assertTrue("out-of-scope" in fake.bodies.last())
            val hostile = Fixture().apply { response = call }
            assertThrows(GoDenied::class.java) {
                runBlocking { GoReply(regular, "test-only", hostile).stream("a", sample.id, 2, ctx).toList() }
            }
            assertEquals(4, hostile.bodies.size)
        }
    }

    @Test fun revocationDuringSecondPreflightPreventsExcerptUpload() {
        openFixture().use { ws ->
            val fake = Fixture()
            fake.replies += tool("read_file", """{"path":"assets/one.txt"}""")
            val ctx = WorkspaceContext(ws, ProjectIndex(ws.snapshot), "directory", WorkspaceGrant(WorkspaceAccess.FILES), emptyList())
            var live = true
            val transport = GoTransport { endpoint, key, session, body ->
                if (endpoint == GoEndpoint.USAGE && fake.bodies.isNotEmpty()) live = false
                fake.open(endpoint, key, session, body)
            }
            assertThrows(GoDenied::class.java) {
                runBlocking { GoReply(regular, "test-only", transport) { live }.stream("a", sample.id, 1, ctx).toList() }
            }
            assertEquals(1, fake.bodies.size)
            assertFalse("abc123" in fake.bodies.first())
        }
    }

    @Test fun scopedReferencesAndHistorySurviveReopenButNotANewSession() = runBlocking {
        val db = SessionDatabase(InstrumentationRegistry.getInstrumentation().targetContext, null)
        val ws = openFixture()
        val fake = Fixture()
        val grant = WorkspaceGrant(WorkspaceAccess.INDEX)
        val prefs = object : GoAccountStore {
            override fun read() = GoAccount("test-only", false, mapOf(sample.id to regular), mapOf(sample.id to grant))
            override fun write(account: GoAccount) = error("Unexpected update")
            override fun clear() = error("Unexpected reset")
        }
        val chat = ChatController(db, ReplyModel { _, _ -> error("No fallback") }, GoProvider(prefs, fake))
        suspend fun waitFor(match: (Conversation) -> Boolean) = withTimeout(5000) {
            chat.state.mapNotNull { it.conversation }.first(match)
        }
        try {
            chat.attach(ws)
            val id = waitFor { true }.selected
            val ref = ProjectIndex(ws.snapshot).group(Area.DATA)
            suspend fun ask(session: Long, prompt: String) {
                chat.reference(session, ref)
                waitFor { it.references == listOf(ref) }
                chat.send(session, prompt, regular, grant)
                waitFor { it.turns.lastOrNull()?.let { t -> t.status == ReplyState.COMPLETE && t.prompt == prompt } == true }
            }
            ask(id, "first scoped")
            val past = db.load(sample.id).turns.single()
            assertEquals(grant.id, past.contextId)
            assertEquals(listOf(ref), past.references)
            assertTrue("data" in fake.bodies.single() && "assets" !in fake.bodies.single())
            ask(id, "next scoped")
            assertTrue("first scoped" in fake.bodies.last())
            chat.select(sample.id, null)
            val next = waitFor { it.selected != id }.selected
            ask(next, "fresh")
            assertFalse("first scoped" in fake.bodies.last())
            assertNotEquals(fake.sessions.first(), fake.sessions.last())
        } finally {
            chat.close()
            ws.close()
        }
    }
}
