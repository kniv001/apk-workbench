package io.github.kniv001.apkworkbench.core.apk

import io.github.kniv001.apkworkbench.core.workspace.BLOCK_BYTES
import io.github.kniv001.apkworkbench.core.workspace.Problem
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.*
import java.util.UUID

internal class PageMeter {
    var mappedBytes = 0L
    var reusedBytes = 0L
    var mappings = 0L
    var fallbacks = 0L
    var evictions = 0L
}

/** Only map immutable, private bytes. A mutable SAF file could be truncated beneath a mapping. */
internal class MappedPages(
    private val channel: FileChannel, private val base: Long, private val meter: PageMeter,
) {
    private val spans = object : LinkedHashMap<Long, ByteBuffer>(12, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteBuffer>) = size > 8
    }
    // Windows keeps a mapped scratch file locked until the JVM cleaner runs. Private
    // transactional files must be removable synchronously on every supported host.
    private var enabled = File.separatorChar == '/'

    fun read(offset: Long, count: Int, available: Long): ByteArray {
        checkApk(offset >= 0 && count in 0..BLOCK_BYTES && offset <= available - count, Problem.RANGE)
        // A packed tail page can precede a full page at an unaligned offset.
        val start = if (offset % SPAN + count > SPAN) offset else offset / SPAN * SPAN
        val skip = (offset - start).toInt()
        if (enabled && count > 0) {
            val page = spans[start]?.takeIf { it.capacity() >= skip + count } ?: try {
                val length = minOf(SPAN.toLong(), available - start)
                channel.map(FileChannel.MapMode.READ_ONLY, base + start, length).also {
                    spans[start] = it
                    meter.mappings++
                }
            } catch (_: IOException) {
                null
            } catch (_: UnsupportedOperationException) {
                null
            }
            if (page != null) {
                val result = ByteArray(count)
                page.position(skip)
                page.get(result)
                meter.mappedBytes += count
                return result
            }
            enabled = false
            meter.fallbacks++
        }
        return channel.readPage(base + offset, count)
    }

    fun clear() = spans.clear()

    companion object {
        private const val SPAN = 4 * BLOCK_BYTES
    }
}

private fun FileChannel.readPage(at: Long, count: Int): ByteArray {
    val result = ByteArray(count)
    val input = ByteBuffer.wrap(result)
    while (input.hasRemaining()) {
        if (read(input, at + input.position()) <= 0) throw IOException("Short private page")
    }
    return result
}

/** Confined to one ApkSource lock. No path, mapped buffer or mutable page escapes the mount. */
internal class EntryPages(
    val entry: ApkEntry, private val start: Long, cache: File, val dex: Boolean, private val meter: PageMeter,
) : Closeable {
    private val file = FileChannel.open(File(cache, "awb-pages-${UUID.randomUUID()}.part").toPath(),
        READ, WRITE, CREATE_NEW, DELETE_ON_CLOSE)
    private val stream = if (entry.method == 8) DeflateCursor(entry, start) else null
    private val mapped = if (dex) MappedPages(file, 0, meter) else null
    // Packed in access order so the first seek near EOF never creates a file as long as the DEX.
    private val slots = if (stream == null) IntArray(((entry.size + BLOCK_BYTES - 1) / BLOCK_BYTES).toInt()) { -1 }
        else IntArray(0)
    private var copied = 0L
    val bytes get() = stream?.expanded ?: copied

    fun growth(offset: Long, count: Int): Long = when {
        stream != null -> (offset + count - bytes).coerceAtLeast(0L)
        slots[(offset / BLOCK_BYTES).toInt()] >= 0 -> 0L
        else -> count.toLong()
    }

    fun read(
        reader: ArchiveReader, offset: Long, count: Int, cancelled: () -> Boolean, produced: (Int) -> Unit,
    ): ByteArray {
        if (stream != null) {
            val reusable = (stream.expanded - offset).coerceIn(0L, count.toLong())
            stream.expand(file, reader, offset + count, cancelled, produced)
            if (dex) meter.reusedBytes += reusable
            return mapped?.read(offset, count, stream.expanded) ?: file.readPage(offset, count)
        }

        // Store only requested whole windows. Map the private copy, never a live provider descriptor.
        val index = (offset / BLOCK_BYTES).toInt()
        val slot = slots[index]
        if (slot < 0) {
            val page = reader.read(start + offset, count, cancelled)
            val input = ByteBuffer.wrap(page)
            while (input.hasRemaining()) {
                if (file.write(input, copied + input.position()) <= 0) throw IOException("Short private write")
            }
            stopIf(cancelled)
            slots[index] = copied.toInt()
            copied += count
            return page
        }
        meter.reusedBytes += count
        return requireNotNull(mapped).read(slot.toLong(), count, copied)
    }

    override fun close() {
        mapped?.clear()
        stream?.close()
        file.close()
    }
}
