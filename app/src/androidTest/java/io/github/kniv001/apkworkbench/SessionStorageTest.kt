package io.github.kniv001.apkworkbench

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.ai.ReplyModel
import io.github.kniv001.apkworkbench.core.objects.*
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

    @Test fun v2UpgradeKeepsHistoryAndBindsReferencesToTheOriginalSession() {
        val name = "test-${UUID.randomUUID()}.db"
        val area = IndexRef("a", "fingerprint", "revision", Area.CONFIG)
        val source = area.copy(path = "config/设置.json")
        try {
            context.openOrCreateDatabase(name, 0, null).use { old ->
                old.execSQL("""CREATE TABLE settings(
                    project TEXT PRIMARY KEY, selected INTEGER, enabled INTEGER NOT NULL DEFAULT 1)""")
                old.execSQL("""CREATE TABLE sessions(
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    project TEXT NOT NULL REFERENCES settings(project) ON DELETE CASCADE,
                    title TEXT NOT NULL DEFAULT '', draft TEXT NOT NULL DEFAULT '')""")
                old.execSQL("CREATE INDEX project_sessions ON sessions(project, id)")
                old.execSQL("""CREATE TABLE turns(
                    seq INTEGER PRIMARY KEY, id TEXT UNIQUE NOT NULL,
                    session INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
                    prompt TEXT NOT NULL, revision TEXT NOT NULL, answer TEXT NOT NULL, status TEXT NOT NULL, go_model TEXT)""")
                old.execSQL("CREATE INDEX session_turns ON turns(session, seq)")
                old.execSQL("INSERT INTO settings VALUES('a',1,1)")
                old.execSQL("INSERT INTO sessions VALUES(1,'a','old','kept')")
                old.execSQL("INSERT INTO turns VALUES(1,'old',1,'first','v1','yes','COMPLETE','fixture')")
                old.version = 2
            }
            SessionDatabase(context, name).use { db ->
                val previous = db.load("a")
                assertEquals("kept", previous.draft)
                assertEquals("fixture", previous.turns.single().goModel)
                assertTrue(previous.references.isEmpty())
                db.saveReferences(1, listOf(area))
                val turn = Turn("list", area.revision, references = db.load("a").references)
                db.begin(1, turn)
                assertTrue(db.load("a").references.isEmpty())
                assertTrue(db.checkpoint(1, turn.copy(status = ReplyState.COMPLETE, evidence = listOf(source))))
                db.saveReferences(1, listOf(source))
                db.select("a", null)
                assertTrue(db.load("a").references.isEmpty())
            }
            SessionDatabase(context, name).use { db ->
                db.select("a", 1)
                val restored = db.load("a")
                assertEquals(listOf(source), restored.references)
                assertEquals(listOf(area), restored.turns.last().references)
                assertEquals(listOf(source), restored.turns.last().evidence)
            }
        } finally {
            context.deleteDatabase(name)
        }
    }

    @Test fun staleReferenceCannotBeSilentlyReboundOrSent() = runBlocking {
        val project = Project("Example", "fixture")
        val files = mutableMapOf("same.txt" to byteArrayOf(1))
        fun open() = ReadWorkspace.open(project, MemorySource("fixture", files))
        val first = open()
        val link = ProjectIndex(first.snapshot).file("same.txt")
        first.close()
        files["same.txt"] = byteArrayOf(2)
        val next = open()
        val db = SessionDatabase(context, null)
        db.recover(project.id)
        val id = db.load(project.id).selected
        db.saveReferences(id, listOf(link))
        val controller = ChatController(db, ReplyModel { _, _ -> error("Unexpected call") })
        suspend fun waitFor(match: (Conversation) -> Boolean) = withTimeout(5000) {
            controller.state.mapNotNull { it.conversation }.first(match)
        }
        try {
            controller.attach(next)
            assertEquals(listOf(link), waitFor { true }.references)
            controller.send(id, "largest")
            controller.draft(id, "unchanged")
            assertTrue(waitFor { it.draft == "unchanged" }.turns.isEmpty())
            controller.reference(id, link, remove = true)
            waitFor { it.references.isEmpty() }
            controller.reference(id, ProjectIndex(next.snapshot).file("same.txt"))
            waitFor { it.references.isNotEmpty() }
            files["same.txt"] = byteArrayOf(3)
            controller.send(id, "list")
            val stale = waitFor { it.turns.lastOrNull()?.status == ReplyState.STALE }
            assertTrue(stale.turns.single().evidence.isEmpty())
        } finally {
            controller.close()
            next.close()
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
