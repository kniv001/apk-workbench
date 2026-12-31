package io.github.kniv001.apkworkbench.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.core.database.sqlite.transaction
import io.github.kniv001.apkworkbench.core.edit.*
import org.json.JSONArray
import java.security.MessageDigest
import io.github.kniv001.apkworkbench.core.workspace.SnapshotId
import io.github.kniv001.apkworkbench.core.objects.ProjectOverlay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Separate from chat. One row per small text delta, no source URI or caller-supplied file names. */
internal class EditDatabase(context: Context, name: String? = "edits.db") :
    SQLiteOpenHelper(context, name, null, 1, { throw EditFailure(EditIssue.DAMAGED) }), EditStore {

    override fun onConfigure(db: SQLiteDatabase) {
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE books(
            binding TEXT PRIMARY KEY, project TEXT NOT NULL, version INTEGER NOT NULL,
            epoch INTEGER NOT NULL, issued INTEGER NOT NULL, seal TEXT NOT NULL)""")
        // Positive slots are immutable version numbers. Negative slots are private draft numbers.
        db.execSQL("""CREATE TABLE deltas(
            binding TEXT NOT NULL REFERENCES books(binding) ON DELETE CASCADE,
            slot INTEGER NOT NULL, payload TEXT NOT NULL, PRIMARY KEY(binding,slot))""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        throw EditFailure(EditIssue.DAMAGED)
    }

    val candidates = java.io.File(context.cacheDir, "verified")

    fun forget(project: String) {
        readableDatabase.rawQuery("SELECT binding FROM books WHERE project=?", arrayOf(project)).use {
            while (it.moveToNext()) {
                val id = it.getString(0)
                if (id.matches(Regex("[0-9a-f]{64}"))) candidates.resolve("$id.apk").delete()
            }
        }
        writableDatabase.delete("books", "project=?", arrayOf(project))
    }

    fun otherSnapshots(scope: EditScope): Boolean = readableDatabase.rawQuery(
        "SELECT 1 FROM books JOIN deltas USING(binding) WHERE project=? AND binding<>? LIMIT 1",
        arrayOf(scope.project, scope.binding),
    ).use { it.moveToFirst() }

    private fun encode(d: Draft, request: String = "") = with(d) {
        JSONArray().put(number).put(revision).put(base.version).put(base.epoch).put(path)
            .put(origin).put(before).put(text).put(request).apply { if (field.isNotEmpty()) put(field) }.toString()
    }

    private fun EditBook.rows() = buildMap {
        for (draft in drafts) put(-draft.number, encode(draft))
        // Keep slot 1..128 byte-for-byte compatible. Additional rows share the
        // request and live in separate bands, below the CursorWindow row limit.
        for (version in versions) version.changes.forEachIndexed { index, draft ->
            put(version.number + index * MAX_VERSIONS, encode(draft, version.review.request))
        }
    }

    private fun seal(book: EditBook, rows: Map<Int, String>): String {
        val hash = MessageDigest.getInstance("SHA-256")
        with(book) {
            hash.update("1:${scope.binding}:${head.version}:${head.epoch}:$issued\n".toByteArray())
        }
        for ((slot, payload) in rows.toSortedMap()) {
            hash.update("$slot:${payload.length}:".toByteArray())
            hash.update(payload.toByteArray())
        }
        return hash.digest().joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
    }

    private fun read(db: SQLiteDatabase, scope: EditScope): EditBook {
        val key = arrayOf(scope.binding)
        val (header, expected) = db.rawQuery(
            "SELECT project,version,epoch,issued,seal FROM books WHERE binding=?", key,
        ).use {
            if (!it.moveToFirst()) return EditBook(scope)
            checkEdit(it.getString(0) == scope.project, EditIssue.DAMAGED)
            EditBook(scope, Head(it.getInt(1), it.getLong(2)), it.getInt(3)) to it.getString(4)
        }
        val rows = mutableMapOf<Int, String>()
        db.rawQuery("SELECT slot,payload FROM deltas WHERE binding=? ORDER BY slot", key).use {
            while (it.moveToNext()) {
                checkEdit(rows.size < MAX_DRAFTS + MAX_COMMITTED_ITEMS, EditIssue.DAMAGED)
                rows[it.getInt(0)] = it.getString(1)
            }
        }
        checkEdit(expected == seal(header, rows), EditIssue.DAMAGED)
        val drafts = mutableListOf<Draft>()
        val versions = mutableListOf<Version>()
        for ((slot, payload) in rows.toSortedMap()) {
            val row = JSONArray(payload)
            val d = Draft(scope, row.getInt(0), row.getInt(1), Head(row.getInt(2), row.getLong(3)),
                row.getString(4), row.getString(5), row.getString(6), row.getString(7), row.optString(9, ""))
            if (slot < 0) {
                checkEdit(slot == -d.number, EditIssue.DAMAGED)
                drafts.add(d)
            } else {
                checkEdit(slot in 1..MAX_VERSIONS * MAX_DRAFTS, EditIssue.DAMAGED)
                val item = (slot - 1) / MAX_VERSIONS
                val version = (slot - 1) % MAX_VERSIONS
                val request = row.getString(8)
                if (item == 0) {
                    checkEdit(version == versions.size, EditIssue.DAMAGED)
                    versions.add(Version(slot, Review(d, request)))
                } else {
                    val prior = versions.getOrNull(version) ?: throw EditFailure(EditIssue.DAMAGED)
                    checkEdit(prior.review.request == request && prior.changes.size == item, EditIssue.DAMAGED)
                    versions[version] = prior.copy(review = prior.review.copy(additional = prior.review.additional + d))
                }
            }
        }
        return header.copy(drafts = drafts.asReversed(), versions = versions).also { it.verify() }
    }

    private val latest = MutableStateFlow<ProjectOverlay?>(null)
    val changes = latest.asStateFlow()

    private fun view(book: EditBook): ProjectOverlay {
        // Never retain the full edit book (including private drafts) in the read view.
        val scope = book.scope
        val head = book.head
        return ProjectOverlay.committed(book) {
            readableDatabase.rawQuery("SELECT version,epoch FROM books WHERE binding=?", arrayOf(scope.binding)).use {
                if (it.moveToFirst()) it.getInt(0) == head.version && it.getLong(1) == head.epoch
                else head == Head()
            }
        }
    }

    fun overlay(id: SnapshotId) = view(update(id.editScope()) { it })

    override fun update(scope: EditScope, operation: (EditBook) -> EditBook): EditBook {
        val db = writableDatabase
        var notify = false
        val result = db.transaction {
            val old = read(db, scope)
            val next = operation(old)
            if (next != old) {
                checkEdit(next.scope == scope && next.versions.take(old.versions.size) == old.versions)
                next.verify()
                val before = old.rows()
                val after = next.rows()
                val key = scope.binding
                db.execSQL("INSERT OR IGNORE INTO books VALUES(?,?,0,0,0,'')", arrayOf(key, scope.project))
                for (slot in before.keys - after.keys) {
                    db.execSQL("DELETE FROM deltas WHERE binding=? AND slot=?", arrayOf<Any>(key, slot))
                }
                for ((slot, payload) in after) {
                    if (before[slot] != payload) db.execSQL("INSERT OR REPLACE INTO deltas VALUES(?,?,?)",
                        arrayOf<Any>(key, slot, payload))
                }
                db.execSQL("UPDATE books SET version=?,epoch=?,issued=?,seal=? WHERE binding=?",
                    arrayOf<Any>(next.head.version, next.head.epoch, next.issued, seal(next, after), key))
                checkEdit(read(db, scope) == next, EditIssue.DAMAGED)
                notify = next.head != old.head
            }
            next
        }
        if (notify) latest.value = view(result)
        return result
    }
}
