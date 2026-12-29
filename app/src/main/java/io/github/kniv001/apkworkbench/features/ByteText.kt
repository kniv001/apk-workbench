package io.github.kniv001.apkworkbench.features

import java.nio.ByteBuffer
import java.nio.CharBuffer

/** Offsets in Compose text are UTF-16 indices, while a file selection is a byte range. */
internal class ByteText(bytes: ByteArray) {
    private val byteToChar = IntArray(bytes.size + 1)
    private val charToByte = IntArray(bytes.size + 1)
    val value: String
    val binary: Boolean

    init {
        val text = StringBuilder(bytes.size)
        val input = ByteBuffer.wrap(bytes)
        val output = CharBuffer.allocate(bytes.size)
        val decoder = Charsets.UTF_8.newDecoder()
        var unusual = false
        var offset = 0

        fun append(symbol: Int, count: Int) {
            val start = text.length
            val control = Character.isISOControl(symbol) && symbol != 9 && symbol != 10 && symbol != 13
            if (control) unusual = true
            text.appendCodePoint(if (control) '·'.code else symbol)
            for (i in start until text.length) charToByte[i] = offset
            for (i in offset until offset + count) byteToChar[i] = start
            offset += count
        }

        // Decode the page as a whole. A code point may straddle two Hex rows.
        while (offset < bytes.size) {
            output.clear()
            decoder.decode(input, output, true)
            output.flip()
            while (output.hasRemaining()) {
                val symbol = Character.codePointAt(output, 0)
                output.position(output.position() + Character.charCount(symbol))
                val count = when {
                    symbol < 0x80 -> 1
                    symbol < 0x800 -> 2
                    symbol < 0x10000 -> 3
                    else -> 4
                }
                append(symbol, count)
            }
            if (offset < bytes.size) {
                // Keep a separate, visible position for each malformed byte.
                unusual = true
                append('·'.code, 1)
                // Android can consume malformed or incomplete input without emitting
                // a character. Resume from the emitted byte count, never its cursor.
                decoder.reset()
                input.position(offset)
            }
        }
        byteToChar[bytes.size] = text.length
        charToByte[text.length] = bytes.size
        value = text.toString()
        binary = unusual
    }

    data class Symbol(val value: String, val width: Int)

    /** A character occupies its byte columns. A continuation on another row is a placeholder. */
    fun symbol(index: Int, rowEnd: Int): Symbol {
        val from = byteToChar[index]
        val to = from + Character.charCount(value.codePointAt(from))
        val width = minOf(rowEnd, charToByte[to]) - index
        val continuation = charToByte[from] < index
        val glyph = if (continuation || value[from].isISOControl()) "·" else value.substring(from, to)
        return Symbol(glyph, width)
    }

    fun byteAt(index: Int): Int = charToByte[index.coerceIn(0, value.length)]

    fun characters(bytes: IntRange): IntRange {
        val start = byteToChar[bytes.first]
        val last = byteToChar[bytes.last]
        return start until last + Character.charCount(value.codePointAt(last))
    }
}

private const val HEX = "0123456789ABCDEF"

internal fun hexByte(value: Byte): String {
    val n = value.toInt() and 0xff
    return "${HEX[n shr 4]}${HEX[n and 15]}"
}

internal fun hexAddress(offset: Long): String = offset.toString(16).uppercase().padStart(6, '0')

internal fun hexRow(start: Int, end: Int, value: (Int) -> Int): String = buildString {
    for (index in start until end) {
        if (index > start) append(if (index - start == 8) "  " else " ")
        val n = value(index) and 0xff
        append(HEX[n shr 4])
        append(HEX[n and 15])
    }
}
