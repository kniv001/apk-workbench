package io.github.kniv001.apkworkbench.core.apk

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
    private val input = ByteArray(16384)
    private val buffer = ByteArray(16384)
    private val inflater = Inflater(true)
    private val crc = CRC32()
    private var consumed = 0L
    var expanded = 0L
        private set

    fun expand(
        prefix: FileChannel, reader: ArchiveReader, end: Long, cancelled: () -> Boolean, produced: (Int) -> Unit,
    ) {
        checkApk(end <= MAX_PREFIX, Problem.APK_PREFIX)
        if (end <= expanded && (end < entry.size || inflater.finished())) return
        prefix.position(expanded)
        while (expanded < end || (end == entry.size && !inflater.finished())) {
            stopIf(cancelled)
            if (inflater.needsInput()) {
                val count = minOf(16384L, entry.packed - consumed).toInt()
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
                val output = ByteBuffer.wrap(buffer, 0, n)
                while (output.hasRemaining()) {
                    if (prefix.write(output) <= 0) throw IOException("Scratch write failed")
                }
                expanded += n
                produced(n)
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
