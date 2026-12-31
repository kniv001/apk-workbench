package io.github.kniv001.apkworkbench.core.apk

import io.github.kniv001.apkworkbench.core.workspace.Problem
import io.github.kniv001.apkworkbench.core.workspace.WorkspaceException
import java.io.Closeable
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest

internal fun stopIf(cancelled: () -> Boolean) {
    if (cancelled()) throw WorkspaceException(Problem.CANCELLED)
}

internal fun checkApk(ok: Boolean, problem: Problem = Problem.APK_DIRECTORY) {
    if (!ok) throw WorkspaceException(problem)
}

/** Opened read-only by a provider. The stamp is independent of the display name. */
internal class ApkHandle(
    val input: FileInputStream, val stamp: String, val precise: Boolean = false,
) : Closeable {
    override fun close() = input.close()
}

internal data class ApkEntry(
    val path: String, val offset: Long, val size: Long, val packed: Long,
    val crc: Long, val method: Int, val flags: Int, val symlink: Boolean,
)

internal fun ByteArray.u16(i: Int) = (this[i].toInt() and 255) or ((this[i + 1].toInt() and 255) shl 8)
internal fun ByteArray.u32(i: Int) = u16(i).toLong() or (u16(i + 2).toLong() shl 16)

internal class ArchiveReader(
    private val file: ApkHandle,
    private val record: (Int) -> Unit,
) {
    val length = file.input.channel.size()
    val stamp = file.stamp

    fun read(offset: Long, count: Int, cancelled: () -> Boolean): ByteArray {
        checkApk(offset >= 0 && count >= 0 && offset <= length - count)
        return ByteArray(count).also { readInto(offset, it, count, cancelled) }
    }

    fun readInto(offset: Long, data: ByteArray, count: Int, cancelled: () -> Boolean) {
        checkApk(count in 0..data.size && offset >= 0 && offset <= length - count)
        var pos = 0
        while (pos < count) {
            stopIf(cancelled)
            val n = file.input.channel.read(ByteBuffer.wrap(data, pos, minOf(count - pos, 65536)), offset + pos)
            checkApk(n > 0, Problem.CHANGED)
            record(n)
            pos += n
        }
    }
}

/** Classic single-disk ZIP only. Never enumerate by scanning local file signatures. */
internal class ApkDirectory private constructor(
    val length: Long, val stamp: String, val revision: String,
    val entries: List<ApkEntry>, private val ends: Map<Long, Long>,
) {
    fun matches(reader: ArchiveReader) = reader.stamp == stamp && reader.length == length

    /** Local defects belong to one entry. Never read through its next trusted boundary. */
    fun payload(entry: ApkEntry, reader: ArchiveReader, cancelled: () -> Boolean): Long {
        val end = ends.getValue(entry.offset)
        fun valid(ok: Boolean) = checkApk(ok, Problem.APK_ENTRY)
        valid(entry.offset + 30 <= end)
        val h = reader.read(entry.offset, 30, cancelled)
        valid(h.u32(0) == 0x04034b50L && h.u16(6) == entry.flags && h.u16(8) == entry.method)
        checkApk(!entry.symlink && entry.flags and 0x2041 == 0 && entry.method in listOf(0, 8), Problem.APK_METHOD)
        val name = entry.path.toByteArray()
        val start = entry.offset + 30 + name.size + h.u16(28)
        valid(h.u16(26) == name.size && start + entry.packed <= end)
        valid(reader.read(entry.offset + 30, name.size, cancelled).contentEquals(name))
        valid(entry.method != 0 || entry.packed == entry.size)
        if (entry.flags and 8 == 0) {
            valid(h.u32(14) == entry.crc && h.u32(18) == entry.packed && h.u32(22) == entry.size)
        }
        return start
    }

    companion object {
        private const val MAX_CENTRAL = 8 * 1024 * 1024
        private const val MAX_RECORDS = 32768

        fun parse(reader: ArchiveReader, cancelled: () -> Boolean): ApkDirectory {
            val length = reader.length
            checkApk(length >= 22)
            checkApk(length <= 0xffffffffL, Problem.LIMIT)
            val tail = reader.read(length - 22, 22, cancelled)
            val footer = if (tail.u32(0) == 0x06054b50L && tail.u16(20) == 0) tail else {
                val count = minOf(65557L, length).toInt()
                val bytes = reader.read(length - count, count, cancelled)
                val i = (count - 22 downTo 0).firstOrNull {
                    bytes.u32(it) == 0x06054b50L && it + 22 + bytes.u16(it + 20) == count
                } ?: throw WorkspaceException(Problem.APK_DIRECTORY)
                bytes.copyOfRange(i, count)
            }
            val records = footer.u16(10)
            val size = footer.u32(12)
            val start = footer.u32(16)
            checkApk(footer.u32(4) == 0L && records == footer.u16(8) && records > 0)
            checkApk(records <= MAX_RECORDS && size <= MAX_CENTRAL, Problem.LIMIT)
            checkApk(start + size == length - footer.size && size >= records * 46)
            val bytes = reader.read(start, size.toInt(), cancelled)
            val entries = ArrayList<ApkEntry>(records)
            val names = HashSet<String>()
            val offsets = HashSet<Long>()
            val decoder = Charsets.UTF_8.newDecoder()
            var i = 0
            repeat(records) {
                stopIf(cancelled)
                checkApk(i + 46 <= bytes.size && bytes.u32(i) == 0x02014b50L)
                val n = bytes.u16(i + 28)
                val next = i + 46 + n + bytes.u16(i + 30) + bytes.u16(i + 32)
                checkApk(next <= bytes.size && bytes.u16(i + 34) == 0 && n in 1..1020)
                val path = try {
                    decoder.decode(ByteBuffer.wrap(bytes, i + 46, n)).toString()
                } catch (_: CharacterCodingException) {
                    throw WorkspaceException(Problem.UNSAFE)
                }
                val key = path.removeSuffix("/")
                val parts = key.split('/')
                checkApk(parts.size <= 32, Problem.LIMIT)
                checkApk(parts.none { it.isBlank() || it == "." || it == ".." } &&
                    key.none { it == '\\' || it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' },
                    Problem.UNSAFE)
                checkApk(names.add(key), Problem.APK_DUPLICATE)
                val offset = bytes.u32(i + 42)
                checkApk(offset < start && offsets.add(offset))
                val unpacked = bytes.u32(i + 24)
                checkApk(unpacked != 0xffffffffL && bytes.u32(i + 20) != 0xffffffffL)
                entries += ApkEntry(path, offset, unpacked, bytes.u32(i + 20), bytes.u32(i + 16),
                    bytes.u16(i + 10), bytes.u16(i + 8), bytes.u16(i + 40) and 0xf000 == 0xa000)
                i = next
            }
            checkApk(i == bytes.size)
            checkApk(entries.any { it.path == "AndroidManifest.xml" && it.size > 0 }, Problem.NOT_APK)
            val ends = (offsets.sorted() + start).zipWithNext().toMap()
            val hash = MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
            return ApkDirectory(length, reader.stamp, hash, entries, ends)
        }
    }
}
