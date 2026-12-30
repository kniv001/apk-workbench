package io.github.kniv001.apkworkbench.core.edit

import io.github.kniv001.apkworkbench.core.dex.DexHeader

/** One pool writer in flight per process. The reader and ordinary browsing never wait on it. */
internal object MethodBudget {
    private const val MIB = 1024L * 1024
    private val lock = Any()
    private val runtime get() = Runtime.getRuntime()

    fun maxBytes(heap: Long = runtime.maxMemory()) =
        (heap / 24).coerceIn(2 * MIB, MAX_METHOD_DEX.toLong())

    // Leave space for unrelated UI and workspace objects on smaller heaps. A small file can
    // still contain a disproportionate number of definitions, annotations or references.
    fun check(header: DexHeader, bytes: Int, heap: Long = runtime.maxMemory()) {
        val estimate = 8 * MIB + 6L * bytes + 1536L * header.classes + 768L * header.methods +
            384L * header.fields + 128L * header.strings
        requireMethod(bytes <= maxBytes(heap) && estimate <= heap / 2)
    }

    fun <T> exclusive(block: () -> T): T = synchronized(lock, block)

    /** Only between large, independent dexlib2 passes, after the previous pool went out of scope.
     * Collection is advisory. Check real headroom again before admitting another allocation. */
    fun reserve(size: Int) {
        if (size <= MEMORY_DEX) return
        val vm = runtime
        fun used() = vm.totalMemory() - vm.freeMemory()
        val heap = vm.maxMemory()
        // Keep a third of the heap free for the UI and projected pool allocations.
        val threshold = maxOf(heap / 3, heap * 2 / 3 - 10L * size)
        if (used() > threshold) vm.gc()
        requireMethod(heap - used() >= 8 * MIB + 6L * size)
    }
}
