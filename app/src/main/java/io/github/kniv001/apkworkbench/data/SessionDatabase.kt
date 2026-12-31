package io.github.kniv001.apkworkbench.data

import io.github.kniv001.apkworkbench.core.dex.DexSite
import io.github.kniv001.apkworkbench.core.dex.UsageKind
import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.kniv001.apkworkbench.core.session.*
import io.github.kniv001.apkworkbench.core.objects.*
import org.json.JSONArray

/** The app owns this database. No source URIs, API keys or model-specific message formats. */
internal class SessionDatabase(context: Context, name: String? = "sessions.db") :
    SQLiteOpenHelper(context, name, null, 4), SessionStore {

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE settings(
            project TEXT PRIMARY KEY, selected INTEGER, enabled INTEGER NOT NULL DEFAULT 1)""")
        db.execSQL("""CREATE TABLE sessions(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            project TEXT NOT NULL REFERENCES settings(project) ON DELETE CASCADE,
            title TEXT NOT NULL DEFAULT '', draft TEXT NOT NULL DEFAULT '', refs TEXT NOT NULL DEFAULT '[]')""")
        db.execSQL("CREATE INDEX project_sessions ON sessions(project, id)")
        db.execSQL("""CREATE TABLE turns(
            seq INTEGER PRIMARY KEY, id TEXT UNIQUE NOT NULL,
            session INTEGER NOT NULL REFERENCES sessions(id) ON DELETE CASCADE,
            prompt TEXT NOT NULL, revision TEXT NOT NULL, answer TEXT NOT NULL, status TEXT NOT NULL, go_model TEXT, context_id TEXT,
            refs TEXT NOT NULL DEFAULT '[]', evidence TEXT NOT NULL DEFAULT '[]')""")
        db.execSQL("CREATE INDEX session_turns ON turns(session, seq)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 4) db.execSQL("ALTER TABLE turns ADD COLUMN context_id TEXT")
        if (oldVersion < 2) db.execSQL("ALTER TABLE turns ADD COLUMN go_model TEXT")
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE sessions ADD COLUMN refs TEXT NOT NULL DEFAULT '[]'")
            db.execSQL("ALTER TABLE turns ADD COLUMN refs TEXT NOT NULL DEFAULT '[]'")
            db.execSQL("ALTER TABLE turns ADD COLUMN evidence TEXT NOT NULL DEFAULT '[]'")
        }
    }

    private fun encode(refs: List<IndexRef>): String {
        require(refs.size <= MAX_LINKS)
        val rows = JSONArray()
        for (ref in refs) rows.put(JSONArray().put(ref.project).put(ref.source).put(ref.revision)
            .put(ref.area.name).put(ref.path.orEmpty()).put(ref.dexClass ?: -1)
            .put(ref.dexMethod ?: -1).put(ref.soSymbol.orEmpty()).apply {
                if (ref.address != null) put(ref.address)
                ref.dexMember?.let { put(it.method).put(it.index) }
                ref.dexSite?.let { put(it.pc).put(it.kind.name) }
            })
        return rows.toString()
    }

    private fun decode(text: String): List<IndexRef> {
        val rows = JSONArray(text)
        require(rows.length() <= MAX_LINKS)
        return List(rows.length()) { i ->
            val row = rows.getJSONArray(i)
            IndexRef(row.getString(0), row.getString(1), row.getString(2),
                Area.valueOf(row.getString(3)), row.getString(4).ifEmpty { null },
                row.optInt(5, -1).takeUnless { it == -1 }, row.optInt(6, -1).takeUnless { it == -1 },
                row.optString(7, "").ifEmpty { null },
                if (row.length() >= 10) io.github.kniv001.apkworkbench.core.dex.DexMemberId(row.getBoolean(8), row.getInt(9)) else null,
                if (row.length() >= 12) DexSite(row.getInt(10), UsageKind.valueOf(row.getString(11))) else null,
                if (row.length() == 9) row.getString(8) else null)
        }
    }

    override fun saveReferences(session: Long, references: List<IndexRef>) {
        val values = ContentValues().apply { put("refs", encode(references)) }
        check(writableDatabase.update("sessions", values, "id=?", arrayOf(session.toString())) == 1)
    }

    private inline fun transaction(work: SQLiteDatabase.() -> Unit) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.work()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    private fun SQLiteDatabase.activate(project: String, session: Long?) {
        val target = session ?: insertOrThrow("sessions", null, ContentValues().apply { put("project", project) })
        val updated = update("settings", ContentValues().apply { put("selected", target) },
            "project=? AND EXISTS(SELECT 1 FROM sessions WHERE project=? AND id=?)",
            arrayOf(project, project, target.toString()))
        check(updated == 1)
    }

    override fun recover(project: String) = transaction {
        val created = insertWithOnConflict("settings", null,
            ContentValues().apply { put("project", project) }, SQLiteDatabase.CONFLICT_IGNORE)
        if (created != -1L) activate(project, null)
        execSQL("""UPDATE turns SET status=? WHERE status=? AND
            session IN (SELECT id FROM sessions WHERE project=?)""",
            arrayOf(ReplyState.INTERRUPTED.name, ReplyState.STREAMING.name, project))
    }

    override fun select(project: String, session: Long?) = transaction { activate(project, session) }

    override fun load(project: String, limit: Int): Conversation {
        val db = readableDatabase
        val args = arrayOf(project)
        val (selected, enabled, draft) = db.rawQuery(
            """SELECT selected, enabled, draft, refs FROM settings JOIN sessions
                ON sessions.id=settings.selected AND sessions.project=settings.project WHERE settings.project=?""", args,
        ).use { c ->
            check(c.moveToFirst())
            Triple(c.getLong(0), c.getInt(1) != 0, c.getString(2) to decode(c.getString(3)))
        }
        val sessions = db.rawQuery("SELECT id, title FROM sessions WHERE project=? ORDER BY id DESC", args).use { c ->
            buildList { while (c.moveToNext()) add(SessionInfo(c.getLong(0), c.getString(1))) }
        }
        val turns = db.rawQuery(
            "SELECT prompt,revision,id,answer,status,go_model,refs,evidence,context_id FROM turns WHERE session=? ORDER BY seq DESC LIMIT ?",
            arrayOf(selected.toString(), (limit + 1).toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(Turn(c.getString(0), c.getString(1), c.getString(2),
                    c.getString(3), ReplyState.valueOf(c.getString(4)), c.getString(5), decode(c.getString(6)), decode(c.getString(7)),
                    c.getString(8)))
            }
        }
        return Conversation(project, sessions, selected, enabled, draft.first, turns.take(limit).reversed(), turns.size > limit, draft.second)
    }

    override fun saveInput(session: Long, text: String) {
        require(text.length <= MAX_INPUT)
        writableDatabase.execSQL("UPDATE sessions SET draft=? WHERE id=?", arrayOf<Any>(text, session))
    }

    override fun enable(project: String, enabled: Boolean) {
        writableDatabase.execSQL("UPDATE settings SET enabled=? WHERE project=?", arrayOf<Any>(if (enabled) 1 else 0, project))
    }

    // Persist acceptance and clear the input together, before starting a single stream.
    override fun begin(session: Long, turn: Turn) = transaction {
        require(turn.prompt.isNotBlank() && turn.prompt.length <= MAX_INPUT)
        execSQL("""UPDATE sessions SET draft='',refs='[]',title=CASE WHEN title='' THEN ? ELSE title END WHERE id=?""",
            arrayOf<Any>(turn.prompt.lineSequence().first().take(64), session))
        insertOrThrow("turns", null, ContentValues().apply {
            put("id", turn.id)
            put("session", session)
            put("prompt", turn.prompt)
            put("revision", turn.revision)
            put("answer", "")
            put("status", ReplyState.STREAMING.name)
            put("go_model", turn.goModel)
            put("context_id", turn.contextId)
            put("refs", encode(turn.references))
        })
    }

    override fun checkpoint(session: Long, turn: Turn): Boolean {
        val changes = ContentValues().apply {
            put("status", turn.status.name)
            put("answer", turn.answer)
            put("evidence", encode(turn.evidence))
        }
        return writableDatabase.update("turns", changes, "session=? AND id=? AND status=?",
            arrayOf(session.toString(), turn.id, ReplyState.STREAMING.name)) == 1
    }

    override fun forget(project: String) {
        writableDatabase.delete("settings", "project=?", arrayOf(project))
    }
}
