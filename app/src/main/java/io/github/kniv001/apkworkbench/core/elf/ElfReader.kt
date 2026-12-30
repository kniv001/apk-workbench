package io.github.kniv001.apkworkbench.core.elf

import io.github.kniv001.apkworkbench.core.workspace.*

internal fun elfMagic(b: ByteArray) = b.size >= 4 && b[0].toInt() == 127 &&
    b[1].toInt() == 69 && b[2].toInt() == 76 && b[3].toInt() == 70

internal enum class ElfProblem { INVALID, UNSUPPORTED, LIMIT, MISSING }
internal class ElfFailure(val reason: ElfProblem) : Exception(reason.name)
private fun valid(condition: Boolean, reason: ElfProblem = ElfProblem.INVALID) {
    if (!condition) throw ElfFailure(reason)
}

internal data class LoadSegment(
    val offset: Int, val address: Long, val fileBytes: Int, val memoryBytes: Long, val align: Long, val flags: Int,
) {
    val access get() = "RWE".mapIndexed { index, c -> if (flags and (4 shr index) != 0) c else '-' }.joinToString("")
}

internal data class DynamicNames(val soname: String?, val needed: List<String>)
internal data class ElfSummary(
    val bits: Int, val machine: Int, val loads: List<LoadSegment>, val names: DynamicNames?, val issue: ElfProblem?,
) {
    val arch get() = when (machine) {
        3 -> "x86"
        40 -> "ARM"
        62 -> "x86_64"
        183 -> "AArch64"
        243 -> "RISC-V"
        else -> "e_machine=$machine"
    }

    // The archive directory is a packaging claim, not proof of CPU compatibility.
    fun mismatchedAbi(path: String): String? {
        val parts = path.removePrefix("apk/").split('/')
        if (parts.size != 3 || parts[0] != "lib") return null
        val expected = when (parts[1]) {
            "arm64-v8a" -> 183 to 64
            "armeabi-v7a", "armeabi" -> 40 to 32
            "x86" -> 3 to 32
            "x86_64" -> 62 to 64
            "riscv64" -> 243 to 64
            else -> return null
        }
        return parts[1].takeUnless { expected == (machine to bits) }
    }
}

internal data class ElfExports(val names: List<String>, val issue: ElfProblem?, val nonFunctions: Set<String> = emptySet())

/** Little-endian ET_DYN metadata only. Never load or map executable memory.
 * Dynamic strings are located through file-backed PT_LOAD ranges, independently of section headers.
 */
internal class ElfReader(
    private val source: ReadWorkspace, private val entry: Entry, private val cancelled: () -> Boolean = { false },
) {
    private var pages = 0
    private val bytes = WindowBytes(source, entry, cancelled) {
        checkActive()
        valid(++pages <= 128, ElfProblem.LIMIT)
    }
    private val wide: Boolean
    private val machine: Int
    private val width get() = if (wide) 8 else 4
    private val loads = mutableListOf<LoadSegment>()
    private val dynamic = mutableListOf<Int>()

    private fun checkActive() {
        if (cancelled()) throw WorkspaceException(Problem.CANCELLED)
    }

    private fun range(offset: Long, size: Long): Int {
        valid(offset >= 0 && size >= 0 && offset <= entry.size - size)
        return offset.toInt()
    }

    private fun half(p: Int) = bytes[p] or (bytes[p + 1] shl 8)
    private fun uint(p: Int) = half(p).toLong() or (half(p + 2).toLong() shl 16)
    private fun word(p: Int): Long {
        if (!wide) return uint(p)
        val high = uint(p + 4)
        valid(high <= Int.MAX_VALUE)
        return uint(p) or (high shl 32)
    }

    init {
        checkActive()
        valid(entry.size <= 128L * 1024 * 1024, ElfProblem.LIMIT)
        valid(entry.size >= 52 && elfMagic(ByteArray(4) { bytes[it].toByte() }))
        valid(bytes[4] in 1..2 && bytes[5] == 1 && half(16) == 3, ElfProblem.UNSUPPORTED)
        wide = bytes[4] == 2
        machine = half(18)
        val headerSize = if (wide) 64 else 52
        valid(entry.size >= headerSize && bytes[6] == 1 && uint(20) == 1L && machine != 0)
        valid(half(headerSize - 12) == headerSize)
        val stride = if (wide) 56 else 32
        val count = half(headerSize - 8)
        valid(count <= 256, ElfProblem.LIMIT)
        valid(half(headerSize - 10) == stride && count > 0)
        val table = range(word(24 + width), count.toLong() * stride)
        valid(table >= headerSize)
        repeat(count) { i ->
            checkActive()
            val p = table + i * stride
            when (uint(p)) {
                1L -> loads += segment(p)
                2L -> dynamic += p
            }
        }
        valid(loads.isNotEmpty())
    }

    private fun segment(p: Int): LoadSegment {
        val base = p + width
        val size = word(base + 3 * width)
        val start = range(word(base), size)
        val address = word(base + width)
        val memory = word(base + 4 * width)
        val flags = uint(p + if (wide) 4 else 24).toInt()
        val align = word(p + if (wide) 48 else 28)
        valid(size <= memory && address <= Long.MAX_VALUE - memory)
        valid(align <= 1 || (align and (align - 1) == 0L && address % align == start % align))
        return LoadSegment(start, address, size.toInt(), memory, align, flags)
    }

    private fun mapped(address: Long, length: Long): Int {
        val offsets = loads.mapNotNull {
            val diff = address - it.address
            if (diff >= 0 && diff <= it.fileBytes - length) it.offset + diff.toInt() else null
        }
        return offsets.distinct().singleOrNull() ?: throw ElfFailure(ElfProblem.INVALID)
    }

    private inner class Strings(val start: Int, val size: Long) {
        fun name(index: Long): String {
            valid(index in 1 until size)
            val at = start + index.toInt()
            val buffer = ByteArray(minOf(513L, size - index).toInt())
            for (i in buffer.indices) {
                val b = bytes[at + i]
                if (b == 0) {
                    val text = String(buffer, 0, i, Charsets.UTF_8)
                    valid(text.isNotEmpty() && text.none { it.isISOControl() || it == '\uFFFD' })
                    return text
                }
                buffer[i] = b.toByte()
            }
            throw ElfFailure(if (buffer.size == 513) ElfProblem.LIMIT else ElfProblem.INVALID)
        }
    }

    private fun dependencies(): DynamicNames {
        valid(dynamic.isNotEmpty(), ElfProblem.MISSING)
        valid(dynamic.size == 1)
        val part = segment(dynamic.single())
        val stride = width * 2
        valid(part.fileBytes % stride == 0 && mapped(part.address, part.fileBytes.toLong()) == part.offset)
        val needed = mutableListOf<Long>()
        var soname: Long? = null
        var strings: Long? = null
        var size: Long? = null
        for (i in 0 until part.fileBytes / stride) {
            checkActive()
            valid(i < 4096, ElfProblem.LIMIT)
            val p = part.offset + i * stride
            when (word(p)) {
                0L -> {
                    if (needed.isEmpty() && soname == null) return DynamicNames(null, emptyList())
                    val length = size ?: throw ElfFailure(ElfProblem.INVALID)
                    val table = Strings(mapped(strings ?: throw ElfFailure(ElfProblem.INVALID), length), length)
                    return DynamicNames(soname?.let(table::name), needed.map(table::name))
                }
                1L -> {
                    valid(needed.size < 256, ElfProblem.LIMIT)
                    needed += word(p + width)
                }
                5L -> { valid(strings == null); strings = word(p + width) }
                10L -> { valid(size == null); size = word(p + width) }
                14L -> { valid(soname == null); soname = word(p + width) }
            }
        }
        throw ElfFailure(ElfProblem.INVALID)
    }

    private fun optional(read: () -> Unit): ElfProblem? = try {
        read()
        null
    } catch (e: ElfFailure) {
        e.reason
    } catch (e: WorkspaceException) {
        if (e.problem !in setOf(Problem.APK_PREFIX, Problem.LIMIT)) throw e
        ElfProblem.LIMIT
    }

    fun summary(): ElfSummary {
        checkActive()
        var names: DynamicNames? = null
        val issue = optional { names = dependencies() }
        source.verifySnapshot(cancelled)
        return ElfSummary(width * 8, machine, loads.toList(), names, issue)
    }

    /** Section headers often sit at EOF. Only seek there on an explicit export request. */
    fun exports(jniOnly: Boolean = false): ElfExports {
        checkActive()
        val names = mutableListOf<String>()
        val nonFunctions = mutableSetOf<String>()
        val issue = optional { readExports(names, jniOnly, nonFunctions) }
        source.verifySnapshot(cancelled)
        return ElfExports(names, issue, nonFunctions)
    }

    private fun readExports(names: MutableList<String>, jniOnly: Boolean, nonFunctions: MutableSet<String>) {
        val stride = if (wide) 64 else 40
        val count = half(if (wide) 60 else 48)
        val offset = word(if (wide) 40 else 32)
        valid(count != 0 || offset != 0L, ElfProblem.MISSING)
        valid(count in 1..4096, ElfProblem.LIMIT)
        valid(offset > 0 && half(if (wide) 58 else 46) == stride)
        val start = range(offset, count.toLong() * stride)
        var dynsym: Int? = null
        repeat(count) { i ->
            checkActive()
            val p = start + i * stride
            if (uint(p + 4) == 11L) {
                valid(dynsym == null)
                dynsym = p
            }
        }
        val s = dynsym ?: throw ElfFailure(ElfProblem.MISSING)
        val link = uint(s + 8 + 4 * width)
        valid(link in 1L until count.toLong())
        val str = start + link.toInt() * stride
        valid(uint(str + 4) == 3L)
        fun size(p: Int) = word(p + 8 + 3 * width)
        fun base(p: Int) = range(word(p + 8 + 2 * width), size(p))
        val strings = Strings(base(str), size(str))
        val row = if (wide) 24 else 16
        val symbols = base(s)
        valid(word(s + stride - width) == row.toLong() && size(s) % row == 0L)
        var chars = 0
        var visible = 0
        repeat(size(s).toInt() / row) { i ->
            if (i % 64 == 0) checkActive()
            valid(i < 65536, ElfProblem.LIMIT)
            val p = symbols + i * row
            val info = p + if (wide) 4 else 12
            val binding = bytes[info] shr 4
            val visibility = bytes[info + 1] and 3
            if (binding !in 1..2 || visibility in 1..2 || half(info + 2) == 0 || uint(p) == 0L) return@repeat
            // Keep JNI results within the same visible window as the target export viewer.
            valid(++visible <= 4096 && chars < 256 * 1024, ElfProblem.LIMIT)
            val name = strings.name(uint(p))
            chars += name.length
            val function = bytes[info] and 15 == 2 && half(info + 2) in 1 until count
            if (!jniOnly && !function && name.startsWith("Java_")) nonFunctions += name
            if (!jniOnly || (function && name.startsWith("Java_"))) names += name
        }
    }
}
