package io.github.kniv001.apkworkbench.core.resources

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException

internal enum class Gap { INVALID, LIMIT, MISSING, CONFIG, CYCLE, UNSUPPORTED, SPLIT, AMBIGUOUS }
internal class DecodeFailure(val gap: Gap) : Exception(gap.name)
internal fun valid(condition: Boolean, gap: Gap = Gap.INVALID) {
    if (!condition) throw DecodeFailure(gap)
}

/** Offsets are chunk relative. No child can borrow bytes from the next chunk. */
internal class Chunk private constructor(private val bytes: ByteArray, val base: Int, val size: Int) {
    constructor(bytes: ByteArray) : this(bytes, 0, bytes.size) {
        valid(size >= 8 && int(4) == size && header in 8..size)
    }
    val type get() = short(0)
    val header get() = short(2)
    fun range(at: Int, count: Int) = valid(at >= 0 && count >= 0 && at <= size - count)
    fun byte(at: Int): Int {
        range(at, 1)
        return bytes[base + at].toInt() and 255
    }
    fun short(at: Int) = byte(at) or (byte(at + 1) shl 8)
    fun int(at: Int) = short(at) or (short(at + 2) shl 16)
    fun child(at: Int): Chunk {
        range(at, 8)
        val length = int(at + 4)
        range(at, length)
        valid(at >= header && short(at + 2) in 8..length)
        return Chunk(bytes, base + at, length)
    }
    fun children(visit: (Chunk) -> Unit) {
        var at = header
        var count = 0
        while (at < size) {
            valid(++count <= 65536, Gap.LIMIT)
            val part = child(at)
            visit(part)
            at += part.size
        }
    }
    fun string(at: Int, length: Int, utf8: Boolean): String {
        range(at, length)
        return try {
            val charset = if (utf8) Charsets.UTF_8 else Charsets.UTF_16LE
            charset.newDecoder().decode(ByteBuffer.wrap(bytes, base + at, length)).toString()
        } catch (_: CharacterCodingException) {
            throw DecodeFailure(Gap.INVALID)
        }
    }
}

/** Decode only referenced strings, with an aggregate bound even for aliased offsets. */
internal class StringPool(private val chunk: Chunk) {
    private val count = chunk.int(8)
    private val utf8 = chunk.int(16) and 256 != 0
    private val start = chunk.int(20)
    private val end = chunk.int(24).takeUnless { it == 0 } ?: chunk.size
    private val values = mutableMapOf<Int, String>()
    private var remaining = 4 * 1024 * 1024
    init {
        val styles = chunk.int(12)
        valid(chunk.type == 1 && chunk.header >= 28 && count in 0..500000 && styles in 0..count)
        valid(start in (chunk.header + (count + styles) * 4)..end && end <= chunk.size || count == 0)
    }

    operator fun get(index: Int): String = values.getOrPut(index) {
        valid(index in 0 until count)
        val offset = chunk.int(chunk.header + index * 4)
        valid(offset in 0 until (end - start))
        var at = start + offset
        fun length(): Int {
            if (utf8) {
                val first = chunk.byte(at++)
                return if (first < 128) first else ((first and 127) shl 8) or chunk.byte(at++)
            }
            val first = chunk.short(at)
            at += 2
            if (first < 32768) return first
            val last = chunk.short(at)
            at += 2
            return ((first and 32767) shl 16) or last
        }
        val units = length()
        valid(units <= 65536, Gap.LIMIT)
        val n = if (utf8) length() else units * 2
        remaining -= n
        valid(remaining >= 0, Gap.LIMIT)
        valid(at + n + (if (utf8) 1 else 2) <= end)
        valid(if (utf8) chunk.byte(at + n) == 0 else chunk.short(at + n) == 0)
        chunk.string(at, n, utf8).also { valid(it.length == units) }
    }

    fun optional(index: Int) = if (index == -1) "" else get(index)
}

internal fun Int.hexId() = "0x" + toUInt().toString(16).padStart(8, '0')

internal data class ResourceValue(val type: Int, val data: Int, val text: String? = null) {
    val reference get() = data.takeIf { type == 1 && it != 0 }
    val label: String get() = when (type) {
        -1 -> "bag[$data]"
        0 -> "@null"
        1, 7 -> "@" + data.hexId()
        2, 8 -> "?" + data.hexId()
        3 -> text.orEmpty()
        4 -> Float.fromBits(data).toString()
        5, 6 -> {
            val number = (data shr 8).toFloat() / (1 shl intArrayOf(0, 7, 15, 23)[(data shr 4) and 3])
            val unit = data and 15
            if (type == 5) number.toString() + listOf("px", "dp", "sp", "pt", "in", "mm").getOrElse(unit) { "?" }
            else (number * 100).toString() + if (unit == 1) "%p" else "%"
        }
        16 -> data.toString()
        18 -> (data != 0).toString()
        in 28..31 -> "#" + data.hexId().drop(2)
        else -> data.hexId()
    }
}

internal fun Chunk.value(at: Int, strings: StringPool): ResourceValue {
    valid(short(at) == 8 && byte(at + 2) == 0)
    val type = byte(at + 3)
    val data = int(at + 4)
    return ResourceValue(type, data, if (type == 3) strings[data] else null)
}
