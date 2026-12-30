package io.github.kniv001.apkworkbench.core.workspace

internal const val BLOCK_BYTES = 64 * 1024
private const val MAX_BLOCKS = (4 * 1024 * 1024) / BLOCK_BYTES

data class WindowStats(val bytesRead: Long, val loads: Long, val hits: Long, val prefetched: Long, val resident: Int)

/** Owned by one workspace snapshot. Never keep the I/O lock on the UI thread. */
internal class WindowCache {
    private data class Key(val ref: ObjectRef, val block: Long)
    private val pages = LinkedHashMap<Key, ByteArray>(MAX_BLOCKS, 0.75f, true)
    private var bytes = 0L
    private var loads = 0L
    private var hits = 0L
    private var prefetched = 0L
    private var generation = 0L

    fun clear() = synchronized(pages) {
        generation++
        pages.clear()
    }

    fun stats() = synchronized(pages) {
        WindowStats(bytes, loads, hits, prefetched, pages.values.sumOf { it.size })
    }

    @Synchronized
    fun read(
        entry: Entry,
        offset: Long,
        length: Int,
        direction: Int,
        borrow: Boolean,
        load: (Long, Int, (Int) -> Unit) -> ByteArray,
    ): ByteArray {
        val epoch = synchronized(pages) { generation }
        fun block(index: Long, speculative: Boolean): ByteArray {
            val key = Key(entry.ref, index)
            synchronized(pages) {
                pages[key]?.let {
                    if (!speculative) hits++
                    return it
                }
            }
            val start = index * BLOCK_BYTES
            val data = load(start, minOf(entry.size - start, BLOCK_BYTES.toLong()).toInt()) { count ->
                // Include bytes already returned even if this operation is cancelled mid-block.
                synchronized(pages) {
                    bytes += count
                    if (speculative) prefetched += count
                }
            }
            synchronized(pages) {
                loads++
                if (epoch == generation) {
                    if (pages.size >= MAX_BLOCKS) pages.remove(pages.keys.first())
                    pages[key] = data
                }
            }
            return data
        }
        if (borrow && direction == 0 && length > 0 && offset % BLOCK_BYTES == 0L &&
            length.toLong() == minOf(entry.size - offset, BLOCK_BYTES.toLong())) {
            return block(offset / BLOCK_BYTES, false)
        }
        val output = ByteArray(length)
        var copied = 0
        while (copied < length) {
            val pos = offset + copied
            val page = block(pos / BLOCK_BYTES, false)
            val begin = (pos % BLOCK_BYTES).toInt()
            val count = minOf(length - copied, page.size - begin)
            page.copyInto(output, copied, begin, begin + count)
            copied += count
        }
        if (direction != 0 && length > 0) {
            val next = if (direction > 0) (offset + length - 1) / BLOCK_BYTES + 1 else offset / BLOCK_BYTES - 1
            if (next >= 0 && next * BLOCK_BYTES < entry.size) block(next, true)
        }
        return output
    }
}
