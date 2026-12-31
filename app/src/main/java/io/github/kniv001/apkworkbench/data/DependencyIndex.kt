package io.github.kniv001.apkworkbench.data

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.core.database.sqlite.transaction
import io.github.kniv001.apkworkbench.core.edit.digest
import io.github.kniv001.apkworkbench.core.objects.ProjectOverlay
import java.io.Closeable
import java.io.File
import java.util.zip.CRC32

internal class IndexMetrics {
    var liveHit = false
    var replayed = 0
    var hits = 0
    var written = 0
    var corrupt = 0
    var unavailable = false
    val rebuilt = linkedSetOf<String>()
}

/**
 * One disposable SQLite database under cacheDir. Keys describe input content, not the
 * global edit epoch. Replaying a hit always goes through the current graph builder.
 */
internal class DependencyIndex(
    private val file: File?, private val layer: ProjectOverlay, private val check: () -> Unit,
    private val budget: Long = 32L * 1024 * 1024,
) : Closeable {
    val metrics = IndexMetrics()
    val generation = synchronized(lock) { invalidations }
    private var db: SQLiteDatabase? = null
    private val project = layer.scope.project
    private val binding = layer.scope.binding
    private val pending = ArrayList<Row>()
    private var buffered = 0

    private data class Row(val path: String, val token: String, val data: ByteArray, val crc: Long)

    // The binding already covers project, source and snapshot. Only edits to THIS
    // entry matter. Include field identities and lengths to avoid concatenation aliases.
    private val revisions = mutableMapOf<String, String>()
    fun revision(path: String): String = revisions.getOrPut(path) {
        val edits = layer.at(path)
        if (edits.isEmpty()) "base" else digest(buildString {
            fun part(text: String) { append(text.length).append(':').append(text) }
            for (e in edits.sortedBy { it.field }) {
                part(e.origin)
                part(e.field)
                part(e.text)
            }
        }.toByteArray())
    }

    private fun checksum(path: String, token: String, data: ByteArray) = CRC32().apply {
        update("$binding/$token/$path\u0000".toByteArray())
        update(data)
    }.value

    private fun database(): SQLiteDatabase? {
        if (file == null || metrics.unavailable) return null
        db?.let { return it }
        val opened = SQLiteDatabase.openOrCreateDatabase(file, null)
        db = opened
        opened.execSQL("""CREATE TABLE IF NOT EXISTS parts(
            project TEXT NOT NULL, binding TEXT NOT NULL, path TEXT NOT NULL, token TEXT NOT NULL,
            payload BLOB NOT NULL, crc INTEGER NOT NULL,
            PRIMARY KEY(project, binding, path, token))""")
        return opened
    }

    private fun token(codec: PartCodec<*>, option: String, revision: String) = "v1/${codec.name}/$option/$revision"

    private val xmlToken = token(markupCodec, "", "base")
    private val batch = mutableMapOf<String, ByteArray?>()

    // One cursor for the already authorized XML window. Cache misses are as useful
    // as hits on the first build. Larger BLOBs stay on the single-entry read path.
    fun prefetchXml(paths: List<String>) {
        batch.clear()
        if (paths.isEmpty()) return
        require(paths.size <= 48)
        check()
        try {
            val db = database() ?: return
            val slots = paths.joinToString(",") { "?" }
            paths.forEach { batch[it] = null }
            db.rawQuery("""SELECT path,CASE WHEN length(payload)<=16384 THEN payload END,crc
                FROM parts WHERE project=? AND binding=? AND token=? AND path IN ($slots)""",
                arrayOf(project, binding, xmlToken, *paths.toTypedArray())).use {
                while (it.moveToNext()) {
                    val path = it.getString(0)
                    if (it.isNull(1)) {
                        batch.remove(path)
                        continue
                    }
                    val bytes = it.getBlob(1)
                    if (it.getLong(2) == checksum(path, xmlToken, bytes)) batch[path] = bytes
                    else metrics.corrupt++
                }
            }
        } catch (_: SQLiteException) {
            metrics.unavailable = true
            batch.clear()
        }
    }

    private fun read(db: SQLiteDatabase, path: String, token: String): ByteArray? {
        db.rawQuery("""SELECT payload,crc FROM parts
            WHERE project=? AND binding=? AND path=? AND token=? AND length(payload) BETWEEN 1 AND $MAX_RECORD""",
            arrayOf(project, binding, path, token)).use {
            if (!it.moveToFirst()) return null
            val data = it.getBlob(0)
            if (it.getLong(1) == checksum(path, token, data)) return data
            metrics.corrupt++
            return null
        }
    }

    fun <T : Any> part(
        path: String, codec: PartCodec<T>, option: String = "", parse: () -> T,
    ): T {
        check()
        val token = token(codec, option, revision(path))
        val payload = if (token == xmlToken && path in batch) batch.remove(path) else try {
            database()?.let { read(it, path, token) }
        } catch (_: SQLiteException) {
            metrics.unavailable = true
            null
        }
        if (payload != null) {
            val value = codec.decode(payload)
            if (value != null) {
                metrics.hits++
                return value
            }
            metrics.corrupt++
        }
        metrics.rebuilt += path
        val value = parse()
        check()
        if (db != null && !metrics.unavailable && buffered < MAX_PENDING) {
            val data = codec.encode(value)
            if (data != null && data.size <= MAX_RECORD && buffered + data.size <= MAX_PENDING) {
                pending.add(Row(path, token, data, checksum(path, token, data)))
                buffered += data.size
            }
        }
        return value
    }

    /** No cache write during parsing. A cancelled or superseded projection cannot publish half a batch. */
    fun publish() {
        val database = db ?: return
        if (pending.isEmpty() || metrics.unavailable) return
        synchronized(lock) {
            if (generation != invalidations) return
            try {
                database.transaction {
                    database.compileStatement("INSERT OR REPLACE INTO parts VALUES(?,?,?,?,?,?)").use { statement ->
                        for (row in pending) {
                            check()
                            statement.bindString(1, project)
                            statement.bindString(2, binding)
                            statement.bindString(3, row.path)
                            statement.bindString(4, row.token)
                            statement.bindBlob(5, row.data)
                            statement.bindLong(6, row.crc)
                            statement.executeInsert()
                        }
                    }
                    trim(database)
                    check()
                    layer.verify()
                }
                metrics.written = pending.size
            } catch (_: SQLiteException) {
                metrics.unavailable = true
            }
        }
    }

    private fun trim(database: SQLiteDatabase) {
        // Bound both tiny rows and payloads. Retire oldest materializations first,
        // leaving prior content versions available for undo until space is needed.
        database.rawQuery("SELECT COUNT(*),SUM(length(payload)) FROM parts", null).use {
            if (it.moveToFirst() && it.getLong(0) <= MAX_ROWS && it.getLong(1) <= budget) return
        }
        database.rawQuery("SELECT rowid,length(payload) FROM parts ORDER BY rowid DESC", null).use {
            var bytes = 0L
            var count = 0
            while (it.moveToNext()) {
                bytes += it.getLong(1)
                if (++count > MAX_ROWS || bytes > budget) {
                    database.execSQL("DELETE FROM parts WHERE rowid <= ?", arrayOf(it.getLong(0)))
                    break
                }
            }
        }
    }

    override fun close() {
        batch.clear()
        pending.clear()
        db?.close()
        db = null
    }

    companion object {
        private val lock = Any()
        private var invalidations = 0L
        private const val MAX_ROWS = 24_000
        private const val MAX_RECORD = 768 * 1024
        private const val MAX_PENDING = 6 * 1024 * 1024

        fun forget(file: File, project: String) = synchronized(lock) {
            invalidations++
            if (file.exists()) try {
                SQLiteDatabase.openOrCreateDatabase(file, null).use { database ->
                    database.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='parts'", null)
                        .use { if (it.moveToFirst()) database.delete("parts", "project=?", arrayOf(project)) }
                }
            } catch (_: SQLiteException) {
                // An unavailable cache must never prevent revoking the source grant.
            }
        }
    }
}
