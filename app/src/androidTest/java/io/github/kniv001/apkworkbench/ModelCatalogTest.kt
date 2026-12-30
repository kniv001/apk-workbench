package io.github.kniv001.apkworkbench

import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.kniv001.apkworkbench.ai.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.MemorySource
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.data.GoKeyStore
import io.github.kniv001.apkworkbench.data.SessionDatabase
import io.github.kniv001.apkworkbench.features.ChatController
import io.github.kniv001.apkworkbench.features.ChatScreen
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Synthetic catalogs only. Exercise the same keystore, controller and picker used by Plan. */
@RunWith(AndroidJUnit4::class)
class ModelCatalogTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application
    private val alias = "catalog-" + UUID.randomUUID()
    private val normal = GoModel("cached-normal", false)
    private val training = GoModel("cached-training", true, true)

    private fun catalog(vararg models: GoModel) = models.joinToString(prefix = """{"data":[""", postfix = "]}") {
        """{"id":"${it.name}","type":"chat","go":{"training":${it.training},"limited_regions":${it.limitedRegions}},
        "cost":{"text":{"input":{"price":0},"output":{"price":0}}},
        "api":{"chat-completions":{"base_url":"https://opencode.ai/inference/go/openai/v1"}}}"""
    }.byteInputStream()

    @Test fun encryptedCacheSurvivesRelaunchAndRespectsSettings() = runBlocking {
        val vault = GoKeyStore(app, alias)
        val calls = AtomicInteger()
        val transport = GoTransport { _, _, _, _ -> calls.incrementAndGet(); catalog(normal, training) }
        try {
            val first = GoProvider(vault, transport) { 1000L }
            first.save("test-only", false)
            first.refreshCatalog()
            assertEquals(listOf(normal), first.options.value.catalog?.models)
            first.select("p", normal)
            first.setAccess("p", normal, WorkspaceAccess.INDEX)
            assertFalse(File(app.noBackupFilesDir, alias).readBytes().toString(Charsets.ISO_8859_1).contains(normal.name))

            val restored = GoProvider(GoKeyStore(app, alias), transport) { 2000L }
            restored.restore()
            assertEquals(listOf(normal), restored.options.value.catalog?.models)
            restored.refreshCatalog()
            restored.save("", true)
            assertEquals(listOf(normal, training), restored.options.value.catalog?.models)
            restored.refreshCatalog()
            assertEquals(1, calls.get())
            restored.select("q", training)
            restored.save("", false)
            assertEquals(listOf(normal), restored.options.value.catalog?.models)
            assertEquals(mapOf("p" to normal), restored.options.value.choices)
            assertEquals(WorkspaceAccess.INDEX, restored.options.value.grants["p"]?.access)
            restored.save("other-key", true)
            assertNull(restored.options.value.catalog)
            assertNull(vault.read()?.catalog)
            restored.refreshCatalog()
            assertEquals(2, calls.get())
            restored.clear()
            assertNull(restored.options.value.catalog)
            assertNull(vault.read())
        } finally {
            vault.clear()
        }
    }

    @Test fun staleListSurvivesFailureButCannotAuthorizeChatAndCanBecomeEmpty() = runBlocking {
        val vault = GoKeyStore(app, alias)
        var now = 1000L
        val calls = AtomicInteger()
        val provider = GoProvider(vault, GoTransport { endpoint, _, _, _ ->
            assertEquals(GoEndpoint.MODELS, endpoint)
            when (calls.incrementAndGet()) {
                1, 5 -> catalog(normal)
                2 -> throw IOException("offline")
                else -> catalog()
            }
        }) { now }
        try {
            provider.save("test-only", true)
            provider.refreshCatalog()
            provider.select("p", normal)
            now += 300_000
            provider.refreshCatalog()
            assertTrue(provider.options.value.refreshFailed)
            assertEquals(listOf(normal), provider.options.value.catalog?.models)
            assertEquals(1000L, vault.read()?.catalog?.fetchedAt)
            val failure = runCatching { provider.reply("p", normal).stream("probe", "p", 1).toList() }.exceptionOrNull()
            assertTrue(failure is GoDenied)
            provider.refreshCatalog()
            assertFalse(provider.options.value.refreshFailed)
            assertEquals(emptyList<GoModel>(), vault.read()?.catalog?.models)
            provider.refreshCatalog()
            assertEquals(4, calls.get())
            now = 1000L // A backwards wall clock must not pin a cache forever.
            provider.refreshCatalog()
            assertEquals(listOf(normal), provider.options.value.catalog?.models)
        } finally {
            vault.clear()
        }
    }

    @Test fun responseFromReplacedCredentialCannotOverwriteTheNewList() = runBlocking {
        val vault = GoKeyStore(app, alias)
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val go = GoProvider(vault, GoTransport { _, token, _, _ ->
            if (token == "first-key") {
                started.countDown()
                check(finish.await(12, TimeUnit.SECONDS))
                catalog(normal)
            } else catalog(training)
        })
        try {
            go.save("first-key", true)
            val request = async(Dispatchers.IO) { go.refreshCatalog() }
            assertTrue(started.await(5, TimeUnit.SECONDS))
            go.save("second-key", true)
            go.refreshCatalog()
            finish.countDown()
            request.await()
            assertEquals(listOf(training), go.options.value.catalog?.models)
            assertEquals(listOf(training), vault.read()?.catalog?.models)
        } finally {
            finish.countDown()
            vault.clear()
        }
    }

    private fun await(tag: String) {
        compose.waitUntil(6000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun slowRefreshKeepsMenuUsableAndMergesWithNewSelection() {
        val vault = GoKeyStore(app, alias)
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val calls = AtomicInteger()
        vault.write(GoAccount("test-only", true, emptyMap(), catalog = ModelCatalog(listOf(normal), 1)))
        val go = GoProvider(vault, GoTransport { _, _, _, _ ->
            calls.incrementAndGet()
            started.countDown()
            check(finish.await(15, TimeUnit.SECONDS))
            catalog(normal, training)
        })
        val controller = ChatController(SessionDatabase(app, null), ReplyModel { _, _ -> error("Unexpected message") }, go)
        val source = ReadWorkspace.open(Project("Fixture", "demo"), MemorySource("demo", emptyMap()))
        try {
            controller.attach(source)
            compose.runOnUiThread {
                compose.activity.setContent { MaterialTheme { ChatScreen(source, controller, {}, {}) } }
            }
            await("model")
            compose.onNodeWithTag("model").performClick()
            await("modelSearch")
            compose.waitUntil(5000) { started.count == 0L }
            compose.onNodeWithText(app.getString(R.string.go_check)).assertDoesNotExist()
            compose.onNodeWithTag("goModel:cached-normal").assertIsDisplayed().performClick()
            compose.waitUntil(5000) { go.options.value.choices[source.project.id] == normal }
            await("model")
            compose.waitUntil(5000) { compose.onAllNodesWithTag("modelMenu").fetchSemanticsNodes().isEmpty() }
            compose.onNodeWithTag("model").performClick()
            await("modelSearch")
            compose.onNodeWithTag("goModel:cached-normal").assertIsSelected()
            compose.onNodeWithTag("modelSearch").performTextInput("train")
            compose.onNodeWithTag("goModel:cached-normal").assertDoesNotExist()
            finish.countDown()
            await("goModel:cached-training")
            compose.onNodeWithTag("modelSearch").assertTextEquals("train")
            assertEquals(1, calls.get())
            assertEquals(normal, vault.read()?.choices?.get(source.project.id))
        } finally {
            finish.countDown()
            controller.close()
            source.close()
            vault.clear()
        }
    }
}
