package io.github.kniv001.apkworkbench.core.workspace

/** Per-decoder LRU. A page is always scoped to one entry in one immutable workspace. */
internal class WindowBytes(
    private val length: Long,
    private val blockSize: Int,
    private val load: (Int, Int) -> ByteArray,
    private val beforeRead: () -> Unit,
) {
    constructor(source: ReadWorkspace, entry: Entry, cancelled: () -> Boolean, beforeRead: () -> Unit) :
        this(entry.size, BLOCK_BYTES, { start, count ->
            val part = source.window(entry.ref, start.toLong(), count, cancelled = cancelled)
            if (part.total != entry.size) throw WorkspaceException(Problem.CHANGED)
            part.bytes
        }, beforeRead)

    private val pages = object : LinkedHashMap<Int, ByteArray>(12, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>) = size > 8
    }
    private var cacheStart = -1
    private var cache = byteArrayOf()

    /** Bulk read into caller-owned storage, without exposing a borrowed page. */
    fun copyTo(start: Int, destination: ByteArray, count: Int) {
        if (start < 0 || count !in 0..destination.size || start.toLong() + count > length)
            throw WorkspaceException(Problem.RANGE)
        var copied = 0
        while (copied < count) {
            val pos = start + copied
            get(pos)
            val offset = pos - cacheStart
            val n = minOf(count - copied, cache.size - offset)
            cache.copyInto(destination, copied, offset, offset + n)
            copied += n
        }
    }

    operator fun get(at: Int): Int {
        if (at < 0 || at.toLong() >= length) throw WorkspaceException(Problem.RANGE)
        val start = at / blockSize * blockSize
        if (start != cacheStart) {
            cache = pages.getOrPut(start) {
                beforeRead()
                val count = minOf(blockSize.toLong(), length - start).toInt()
                load(start, count).also { if (it.size != count) throw WorkspaceException(Problem.CHANGED) }
            }
            cacheStart = start
        }
        return cache[at - start].toInt() and 255
    }
}
