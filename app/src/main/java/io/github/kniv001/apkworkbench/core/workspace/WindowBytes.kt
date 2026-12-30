package io.github.kniv001.apkworkbench.core.workspace

/** Per-decoder LRU. A page is always scoped to one entry in one immutable workspace. */
internal class WindowBytes(
    private val source: ReadWorkspace,
    private val entry: Entry,
    private val cancelled: () -> Boolean,
    private val beforeRead: () -> Unit,
) {
    private val pages = object : LinkedHashMap<Int, ByteArray>(12, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, ByteArray>) = size > 8
    }
    private var cacheStart = -1
    private var cache = byteArrayOf()

    operator fun get(at: Int): Int {
        if (at < 0 || at.toLong() >= entry.size) throw WorkspaceException(Problem.RANGE)
        val start = at / BLOCK_BYTES * BLOCK_BYTES
        if (start != cacheStart) {
            cache = pages.getOrPut(start) {
                beforeRead()
                val part = source.window(entry.ref, start.toLong(), BLOCK_BYTES, cancelled = cancelled)
                if (part.total != entry.size || part.bytes.size.toLong() != minOf(BLOCK_BYTES.toLong(), entry.size - start))
                    throw WorkspaceException(Problem.CHANGED)
                part.bytes
            }
            cacheStart = start
        }
        return cache[at - start].toInt() and 255
    }
}
