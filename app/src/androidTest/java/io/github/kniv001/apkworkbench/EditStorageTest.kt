package io.github.kniv001.apkworkbench

import android.database.sqlite.SQLiteException
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.data.EditDatabase
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class EditStorageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val project = Project("text", "fixture", "edit-test")
    private fun workspace(text: String = "32dp") = ReadWorkspace.open(project,
        MemorySource(project.sourceKey, mapOf("width.txt" to text.toByteArray())))
    private fun Editing.stage(text: String) = checkpoint(begin("width.txt"), text).drafts.last()

    private fun temporary(test: (String) -> Unit) {
        val name = "probe-" + UUID.randomUUID() + ".db"
        try { test(name) } finally { context.deleteDatabase(name) }
    }

    @Test fun coldReopenAndCommitRetryThenUndoRedo() = temporary { name ->
        val (a, b) = EditDatabase(context, name).use { db ->
            workspace().use {
                val edit = Editing(it, db)
                edit.preflight(edit.stage("28dp")) to edit.preflight(edit.stage("24dp"))
            }
        }
        fun <T> reopen(action: Editing.() -> T): T = EditDatabase(context, name).use { db ->
            workspace().use { action(Editing(it, db)) }
        }
        val first = reopen {
            assertEquals(listOf(a.draft, b.draft), load().drafts)
            commit(b)
        }
        reopen {
            assertEquals(first, commit(b))
            assertEquals(1, load().versions.size)
            assertEquals(EditIssue.STALE, assertThrows(EditFailure::class.java) { commit(a) }.issue)
            assertEquals(a.draft, load().drafts.single())
            move(load().head, false)
        }
        reopen {
            assertEquals("32dp", begin("width.txt").text)
            assertEquals(EditIssue.STALE, assertThrows(EditFailure::class.java) { commit(a) }.issue)
            move(load().head, true)
        }
        reopen { assertEquals("24dp", begin("width.txt").text) }
    }

    @Test fun mismatchedSnapshotIsSeparateAndForgetClearsAllVersions() = temporary { name ->
        EditDatabase(context, name).use { db ->
            workspace().use {
                val edit = Editing(it, db)
                edit.commit(edit.preflight(edit.stage("28dp")))
                edit.stage("草稿🌏\n")
            }
            workspace("same path, different file").use {
                val book = Editing(it, db).load()
                assertTrue(db.otherSnapshots(book.scope))
                assertTrue(book.versions.isEmpty() && book.drafts.isEmpty())
            }
            db.forget(project.id)
            workspace().use {
                val book = Editing(it, db).load()
                assertTrue(book.versions.isEmpty() && book.drafts.isEmpty())
            }
            db.readableDatabase.rawQuery("SELECT count(*) FROM deltas", null).use {
                it.moveToFirst()
                assertEquals(0, it.getInt(0))
            }
        }
    }

    @Test fun checksumFailureDoesNotRewriteDamagedState() = temporary { name ->
        EditDatabase(context, name).use { db ->
            workspace().use {
                val editor = Editing(it, db)
                val draft = editor.stage("24dp")
                db.writableDatabase.execSQL("UPDATE deltas SET payload = '[]'")
                assertEquals(EditIssue.DAMAGED, assertThrows(EditFailure::class.java) { editor.discard(draft) }.issue)
                db.readableDatabase.rawQuery("SELECT payload FROM deltas", null).use { c ->
                    assertTrue(c.moveToFirst())
                    assertEquals("[]", c.getString(0))
                }
            }
        }
    }

    @Test fun storageLimitPreservesLatestDurableDraft() = temporary { name ->
        workspace().use { ws ->
            EditDatabase(context, name).use { db ->
                val edit = Editing(ws, db)
                val draft = edit.stage("28dp")
                val sql = db.writableDatabase
                sql.maximumSize = sql.pageSize
                assertThrows(SQLiteException::class.java) { edit.checkpoint(draft, "x".repeat(TEXT_LIMIT)) }
            }
            EditDatabase(context, name).use { db ->
                assertEquals("28dp", Editing(ws, db).load().drafts.single().text)
            }
        }
    }

    @Test fun rollbackWhenVersionPointerCannotAdvance() = temporary { name ->
        workspace().use { ws ->
            EditDatabase(context, name).use { db ->
                val edit = Editing(ws, db)
                val review = edit.preflight(edit.stage("28dp"))
                db.writableDatabase.execSQL("""CREATE TEMP TRIGGER fail_switch BEFORE UPDATE ON books
                    WHEN NEW.version>0 BEGIN SELECT RAISE(ABORT, 'interrupted'); END""")
                assertThrows(SQLiteException::class.java) { edit.commit(review) }
            }
            EditDatabase(context, name).use { db ->
                val edit = Editing(ws, db)
                val book = edit.load()
                assertEquals(Head(), book.head)
                assertTrue(book.versions.isEmpty())
                assertEquals(1, edit.commit(edit.preflight(book.drafts.single())).number)
            }
        }
    }

    /** Optional adb probe. Stop the debug process after the marker, then run again with verify. */
    @Test fun interruptedTransaction() {
        val mode = InstrumentationRegistry.getArguments().getString("editProbe")
        val name = "edit-crash-probe.db"
        if (mode != "verify") {
            context.deleteDatabase(name)
            EditDatabase(context, name).use { db ->
                workspace().use { ws ->
                    val editor = Editing(ws, db)
                    val ticket = editor.preflight(editor.stage("24dp"))
                    val sql = db.writableDatabase
                    sql.beginTransaction()
                    try {
                        assertEquals(1, editor.commit(ticket).number)
                        if (mode == "pause") {
                            Log.i("AW.EditProbe", "written before outer commit")
                            Thread.sleep(60000)
                        }
                    } finally {
                        sql.endTransaction()
                    }
                }
            }
        }
        try {
            EditDatabase(context, name).use { db ->
                workspace().use { ws ->
                    val editor = Editing(ws, db)
                    val recovered = editor.load()
                    assertEquals(Head(), recovered.head)
                    assertTrue(recovered.versions.isEmpty())
                    assertEquals("24dp", recovered.drafts.single().text)
                    assertEquals("32dp", editor.begin("width.txt").text)
                    assertEquals(1, editor.commit(editor.preflight(recovered.drafts.single())).number)
                }
            }
        } finally { context.deleteDatabase(name) }
    }
}
