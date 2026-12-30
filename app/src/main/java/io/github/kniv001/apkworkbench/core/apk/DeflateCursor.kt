package io.github.kniv001.apkworkbench.core.apk

import io.github.kniv001.apkworkbench.core.workspace.Problem
import io.github.kniv001.apkworkbench.core.workspace.WorkspaceException
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.*
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * One incremental DEFLATE stream per active workspace. Keep a prefix on private
 * storage so a backward seek never has to re-inflate it. The channel owns
 * its scratch file and deletes it on close, including on cancellation.
 */
internal class DeflateCursor(
    val entry: ApkEntry, private val start: Long, cacheDir: File,
) : Closeable {
    private val prefix = anonymousFile(cacheDir)
    private val inflater = Inflater(true)
    private val crc = CRC32()
    private var consumed = 0L
    var expanded = 0L
        private set

    fun read(
        reader: ArchiveReader, offset: Long, size: Int, cancelled: () -> Boolean, produced: (Int) -> Unit,
    ): ByteArray {
        val end = offset + size
        checkApk(end <= MAX_PREFIX, Problem.APK_PREFIX)
        val buffer = ByteArray(16384)
        prefix.position(expanded)
        while (expanded < end || (end == entry.size && !inflater.finished())) {
            stopIf(cancelled)
            if (inflater.needsInput()) {
                val count = minOf(16384L, entry.packed - consumed).toInt()
                checkApk(count > 0, Problem.APK_ENTRY)
                inflater.setInput(reader.read(start + consumed, count, cancelled))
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
        val result = ByteArray(size)
        prefix.position(offset)
        val input = ByteBuffer.wrap(result)
        while (input.hasRemaining()) {
            if (prefix.read(input) <= 0) throw IOException("Scratch read failed")
        }
        return result
    }

    override fun close() {
        inflater.end()
        prefix.close()
    }

    companion object {
        const val MAX_PREFIX = 128L * 1024 * 1024

        private fun anonymousFile(cacheDir: File): FileChannel = FileChannel.open(
            File(cacheDir, "awb-inflate-${UUID.randomUUID()}.part").toPath(),
            READ, WRITE, CREATE_NEW, DELETE_ON_CLOSE,
        )
    }
}
