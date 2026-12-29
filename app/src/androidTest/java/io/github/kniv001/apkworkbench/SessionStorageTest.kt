package io.github.kniv001.apkworkbench

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.ai.ReplyModel
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.session.*
import io.github.kniv001.apkworkbench.core.workspace.MemorySource
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.data.SessionDatabase
import io.github.kniv001.apkworkbench.features.ChatController
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
class SessionStorageTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun durableTurnsDraftsIsolationRecoveryAndForget() {
        val name = "test-${UUID.randomUUID()}.db"
        val prompt = Turn("list", "rev1")
        try {
            val id = SessionDatabase(context, name).use { db ->
                db.recover("a")
                val session = db.load("a").selected
                db.saveInput(session, "list")
                db.begin(session, prompt)
                assertEquals("", db.load("a").draft)
                assertTrue(db.checkpoint(session, prompt.copy(answer = "part")))
                db.saveInput(session, "next")
                db.recover("b")
                val other = db.load("b").selected
                assertThrows(IllegalStateException::class.java) { db.select("b", session) }
                assertEquals(other, db.load("b").selected)
                db.enable("b", false)
                session
            }
            SessionDatabase(context, name).use { db ->
                repeat(2) { db.recover("a") }
                val book = db.load("a")
                assertEquals(id, book.selected)
                assertEquals("next", book.draft)
                assertEquals(prompt.copy(answer = "part", status = ReplyState.INTERRUPTED), book.turns.single())
                assertFalse(db.checkpoint(id, prompt.copy(answer = "late", status = ReplyState.COMPLETE)))
                assertFalse(db.load("b").enabled)
                assertTrue(db.load("b").turns.isEmpty())
                db.forget("a")
                db.recover("a")
                assertNotEquals(id, db.load("a").selected)
                assertTrue(db.load("a").turns.isEmpty())
                assertFalse(db.load("b").enabled)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun pagingAndDuplicateRequestRollback() {
        SessionDatabase(context, null).use { db ->
            db.recover("project")
            val id = db.load("project").selected
            val turn = Turn("first", "rev")
            db.begin(id, turn)
            db.saveInput(id, "retain")
            assertThrows(android.database.sqlite.SQLiteConstraintException::class.java) { db.begin(id, turn) }
            assertEquals("retain", db.load("project").draft)
            assertEquals(1, db.load("project").turns.size)
            db.checkpoint(id, turn.copy(status = ReplyState.COMPLETE))
            repeat(HISTORY_PAGE) { i ->
                val next = Turn("p$i", "rev")
                db.begin(id, next)
                db.checkpoint(id, next.copy(status = ReplyState.COMPLETE))
            }
            val page = db.load("project")
            assertTrue(page.hasOlder)
            assertEquals("p0", page.turns.first().prompt)
            assertEquals("first", db.load("project", HISTORY_PAGE * 2).turns.first().prompt)
        }
    }

    @Test fun independentStreamsCancellationLateEventsAndDisable() = runBlocking {
        val calls = AtomicInteger()
        val finishA = CompletableDeferred<Unit>()
        val model = ReplyModel { prompt, _ ->
            flow {
                calls.incrementAndGet()
                emit("part $prompt")
                when (prompt) {
                    "A" -> finishA.await()
                    "B" -> awaitCancellation()
                    "fail" -> error("model failed")
                }
                emit(" done")
            }
        }
        val controller = ChatController(SessionDatabase(context, null), model)
        val project = Project("Demo", "sample")
        val workspace = ReadWorkspace.open(project, MemorySource("sample", emptyMap()))
        suspend fun waitFor(match: (Conversation) -> Boolean): Conversation = withTimeout(8000) {
            controller.state.mapNotNull { it.conversation }.first(match)
        }
        try {
            controller.attach(workspace)
            val a = waitFor { true }.selected
            controller.send(a, "A")
            controller.send(a, "duplicate")
            waitFor { it.turns.lastOrNull()?.answer == "part A" }
            controller.select(project.id, null)
            val b = waitFor { it.selected != a }.selected
            controller.send(b, "B")
            val pending = waitFor { it.turns.lastOrNull()?.answer == "part B" }.turns.single()
            controller.stop(b, pending.id)
            waitFor { it.turns.single().status == ReplyState.CANCELLED }
            finishA.complete(Unit)
            withTimeout(8000) { controller.state.first { it.running.isEmpty() } }
            assertEquals(2, calls.get())
            assertEquals("part B", controller.state.value.conversation!!.turns.single().answer)
            controller.select(project.id, a)
            val original = waitFor { it.selected == a }
            assertEquals("part A done", original.turns.single().answer)
            controller.send(a, "fail")
            waitFor { it.turns.last().status == ReplyState.FAILED }
            controller.send(a, "B")
            waitFor { it.running && it.turns.last().answer == "part B" }
            controller.enable(project.id, false)
            val disabled = waitFor { !it.enabled }
            assertEquals(ReplyState.CANCELLED, disabled.turns.last().status)
            controller.send(a, "blocked")
            controller.draft(a, "still here")
            waitFor { it.draft == "still here" }
            assertEquals(4, calls.get())
            assertTrue(controller.state.value.running.isEmpty())
        } finally {
            controller.close()
            workspace.close()
        }
    }
}
