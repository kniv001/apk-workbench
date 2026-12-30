package io.github.kniv001.apkworkbench.core.edit

import io.github.kniv001.apkworkbench.core.dex.DexHeader
import java.util.concurrent.atomic.AtomicBoolean

/** One pool writer at a time. Ordinary browsing is independent of edit admission. */
internal object MethodBudget {
    private const val MIB = 1024L * 1024
    private val lock = Any()
    private val runtime get() = Runtime.getRuntime()
    private val firstPool = AtomicBoolean(true)

    fun maxBytes(heap: Long = runtime.maxMemory()) =
        (heap / 12).coerceIn(2 * MIB, MAX_METHOD_DEX.toLong())

    fun check(header: DexHeader, bytes: Int, heap: Long = runtime.maxMemory(), annotations: Int = 0) {
        // The code section is spooled. Still account for class / member wrappers and annotation sets.
        val estimate = 8 * MIB + 4L * bytes + 1536L * header.classes + 768L * header.methods +
            384L * header.fields + 128L * header.strings + 384L * annotations
        requireMethod(bytes <= maxBytes(heap) && estimate <= heap / 2)
    }

    fun <T> exclusive(block: () -> T): T = synchronized(lock, block)

    internal fun canStart(size: Int, heap: Long, used: Long) =
        size.toLong() in 112..maxBytes(heap) && used in 0..heap && heap - used >= 12 * MIB + 7L * size

    /** Check actual headroom before copying an APK or allocating a full DEX. Collection is advisory. */
    fun admit(size: Long) {
        requireMethod(size in 112..maxBytes())
        if (size <= MEMORY_DEX) return
        val vm = runtime
        fun enough() = canStart(size.toInt(), vm.maxMemory(), vm.totalMemory() - vm.freeMemory())
        if (!enough()) vm.gc()
        requireMethod(enough())
    }

    /** Between independent passes only one input image and one pool need to remain live. */
    fun reserve(size: Int) {
        if (size <= MEMORY_DEX) return
        val vm = runtime
        fun used() = vm.totalMemory() - vm.freeMemory()
        val heap = vm.maxMemory()
        val threshold = maxOf(heap / 3, heap * 2 / 3 - 10L * size)
        if (firstPool.getAndSet(false) || used() > threshold) vm.gc()
        requireMethod(heap - used() >= 8 * MIB + 4L * size)
    }
}
