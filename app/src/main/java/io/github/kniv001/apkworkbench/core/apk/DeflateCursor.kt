package io.github.kniv001.apkworkbench.core.apk

import io.github.kniv001.apkworkbench.core.workspace.BLOCK_BYTES
import io.github.kniv001.apkworkbench.core.workspace.Problem
import io.github.kniv001.apkworkbench.core.workspace.WorkspaceException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** Append to a private seekable prefix. Compressed input belongs to this cursor, even between seeks. */
internal class DeflateCursor(private val entry: ApkEntry, private val start: Long) : AutoCloseable {
    private val input = ByteArray(entry.packed.coerceIn(1L, 16384L).toInt())
    private val buffer = ByteArray(entry.size.coerceIn(1L, 16384L).toInt())
    private val inflater = Inflater(true)
    private val crc = CRC32()
    private var consumed = 0L
    var expanded = 0L
        private set

    fun expand(
        prefix: FileChannel, reader: ArchiveReader, end: Long, cancelled: () -> Boolean, produced: (Int) -> Unit,
    ) {
        prefix.position(expanded)
        inflate(reader, end, cancelled) { n ->
            val output = ByteBuffer.wrap(buffer, 0, n)
            while (output.hasRemaining()) {
                if (prefix.write(output) <= 0) throw IOException("Scratch write failed")
            }
            produced(n)
        }
    }

    /** A complete small XML needs no seekable prefix. Share all integrity checks with expand(). */
    fun whole(reader: ArchiveReader, cancelled: () -> Boolean): ByteArray {
        require(expanded == 0L && entry.size in 1L..BLOCK_BYTES.toLong())
        val result = ByteArray(entry.size.toInt())
        inflate(reader, entry.size, cancelled) { n -> buffer.copyInto(result, expanded.toInt(), 0, n) }
        return result
    }

    private inline fun inflate(reader: ArchiveReader, end: Long, noinline cancelled: () -> Boolean, write: (Int) -> Unit) {
        checkApk(end <= MAX_PREFIX, Problem.APK_PREFIX)
        if (end <= expanded && (end < entry.size || inflater.finished())) return
        while (expanded < end || (end == entry.size && !inflater.finished())) {
            stopIf(cancelled)
            if (inflater.needsInput()) {
                val count = minOf(input.size.toLong(), entry.packed - consumed).toInt()
                checkApk(count > 0, Problem.APK_ENTRY)
                reader.readInto(start + consumed, input, count, cancelled)
                inflater.setInput(input, 0, count)
                consumed += count
            }
            val n = try {
                inflater.inflate(buffer, 0, minOf(buffer.size.toLong(), maxOf(1L, end - expanded)).toInt())
            } catch (_: DataFormatException) {
                throw WorkspaceException(Problem.APK_ENTRY)
            }
            checkApk(expanded + n <= entry.size && !inflater.needsDictionary(), Problem.APK_ENTRY)
            checkApk(n != 0 || inflater.finished() || inflater.needsInput(), Problem.APK_ENTRY)
            if (n > 0) {
                write(n)
                expanded += n
                crc.update(buffer, 0, n)
            }
            if (inflater.finished()) {
                checkApk(expanded == entry.size && crc.value == entry.crc &&
                    consumed - inflater.remaining == entry.packed, Problem.APK_ENTRY)
            }
        }
        stopIf(cancelled)
    }

    override fun close() = inflater.end()

    companion object {
        const val MAX_PREFIX = 128L * 1024 * 1024
    }
}
