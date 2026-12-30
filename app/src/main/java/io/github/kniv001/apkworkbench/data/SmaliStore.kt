package io.github.kniv001.apkworkbench.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import io.github.kniv001.apkworkbench.core.dex.SMALI_BYTES
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Deflater
import java.util.zip.DeflaterOutputStream
import java.util.zip.Inflater

internal data class SmaliProgress(val next: Int = 0, val skipped: Int = 0)
internal data class SmaliKey(val project: String, val source: String)

/** One compressed, checksummed method per row. SQLite publishes a row or checkpoint atomically.
 * This database contains derived previews only and can be discarded independently of the edit DB.
 */
internal class SmaliStore(
    context: Context, file: File = File(context.cacheDir, "smali-sections.db"),
    private val budget: Long = 32L * 1024 * 1024,
) : SQLiteOpenHelper(context, file.absolutePath, null, 2) {
    init { setWriteAheadLoggingEnabled(true) }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE sections(project TEXT, source TEXT, owner INTEGER, member INTEGER,
            payload BLOB NOT NULL, bytes INTEGER NOT NULL, crc INTEGER NOT NULL, hot INTEGER NOT NULL, used INTEGER NOT NULL,
            PRIMARY KEY (source, owner, member))""")
        db.execSQL("CREATE INDEX recent ON sections(hot,used)")
        db.execSQL("""CREATE TABLE progress(project TEXT, source TEXT PRIMARY KEY, next INTEGER,
            skipped INTEGER, used INTEGER)""")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS sections")
        db.execSQL("DROP TABLE IF EXISTS progress")
        onCreate(db)
    }

    private fun common(key: SmaliKey) = ContentValues().apply {
        put("project", key.project)
        put("source", key.source)
        put("used", System.currentTimeMillis())
    }

    private fun checksum(key: SmaliKey, owner: Int, member: Int, raw: ByteArray) = CRC32().apply {
        update("${key.source}/$owner/$member/".toByteArray())
        update(raw)
    }.value

    @Synchronized
    fun read(key: SmaliKey, owner: Int, member: Int, foreground: Boolean = true): String? {
        val db = writableDatabase
        val id = arrayOf(key.source, owner.toString(), member.toString())
        val where = "source=? AND owner=? AND member=?"
        val text = db.rawQuery("""SELECT payload,bytes,crc,used,hot FROM sections WHERE $where
            AND bytes BETWEEN 1 AND $SMALI_BYTES AND length(payload) BETWEEN 1 AND ${SMALI_BYTES + 1024}""", id).use {
            if (!it.moveToFirst()) return null
            val raw = ByteArray(it.getInt(1))
            val inflater = Inflater()
            val valid = try {
                inflater.setInput(it.getBlob(0))
                inflater.inflate(raw) == raw.size && inflater.finished() && inflater.remaining == 0 &&
                    checksum(key, owner, member, raw) == it.getLong(2)
            } catch (_: DataFormatException) {
                false
            } finally {
                inflater.end()
            }
            if (!valid) return@use null
            val now = System.currentTimeMillis()
            if (foreground && (it.getInt(4) == 0 || now - it.getLong(3) > 60000)) {
                db.update("sections", ContentValues().apply { put("used", now); put("hot", 1) }, where, id)
            }
            raw.decodeToString()
        }
        if (text == null) db.delete("sections", where, id)
        return text
    }

    fun write(key: SmaliKey, owner: Int, member: Int, text: String, foreground: Boolean = true) {
        val raw = text.toByteArray()
        require(raw.size in 1..SMALI_BYTES)
        val out = ByteArrayOutputStream()
        val deflater = Deflater(Deflater.BEST_SPEED)
        try {
            DeflaterOutputStream(out, deflater).use { it.write(raw) }
        } finally {
            deflater.end()
        }
        val packed = out.toByteArray()
        require(packed.size <= SMALI_BYTES + 1024)
        val row = common(key).apply {
            put("hot", if (foreground) 1 else 0)
            put("owner", owner)
            put("member", member)
            put("payload", packed)
            put("bytes", raw.size)
            put("crc", checksum(key, owner, member, raw))
        }
        insert(row)
    }

    private var usage = -1L
    private var count = 0

    @Synchronized
    private fun insert(row: ContentValues) {
        val db = writableDatabase
        if (usage < 0) recount(db)
        val size = row.getAsByteArray("payload").size
        require(size <= budget)
        if (usage + size > budget || count >= 8192) {
            recount(db)
            while (usage + size > budget || count >= 8192) {
                // Never let a batch spill into user-opened entries while evicting speculative work.
                db.execSQL("""DELETE FROM sections WHERE rowid IN (SELECT rowid FROM sections
                    WHERE hot = (SELECT min(hot) FROM sections) ORDER BY used,rowid LIMIT 128)""")
                recount(db)
            }
        }
        db.replaceOrThrow("sections", null, row)
        usage += size
        count++
    }

    private fun recount(db: SQLiteDatabase) {
        db.rawQuery("SELECT coalesce(sum(length(payload)),0),count(*) FROM sections", null).use {
            it.moveToFirst()
            usage = it.getLong(0)
            count = it.getInt(1)
        }
    }

    @Synchronized
    fun checkpoint(key: SmaliKey, value: SmaliProgress?) {
        val db = writableDatabase
        if (value == null) {
            db.delete("progress", "source=?", arrayOf(key.source))
        } else {
            db.replaceOrThrow("progress", null, common(key).apply {
                put("next", value.next)
                put("skipped", value.skipped)
            })
            db.execSQL("DELETE FROM progress WHERE rowid IN (SELECT rowid FROM progress ORDER BY used DESC,rowid DESC LIMIT -1 OFFSET 64)")
        }
    }

    @Synchronized
    fun checkpoint(key: SmaliKey): SmaliProgress? =
        readableDatabase.rawQuery("SELECT next,skipped FROM progress WHERE source=?", arrayOf(key.source)).use {
            if (it.moveToFirst()) SmaliProgress(it.getInt(0), it.getInt(1)) else null
        }

    @Synchronized
    fun forget(project: String) {
        for (table in listOf("sections", "progress")) writableDatabase.delete(table, "project=?", arrayOf(project))
        usage = -1L
    }
}
