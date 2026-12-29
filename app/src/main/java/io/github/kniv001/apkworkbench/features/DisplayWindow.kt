package io.github.kniv001.apkworkbench.features

import io.github.kniv001.apkworkbench.core.workspace.ReadSlice

internal data class TextPart(val start: Int, val end: Int, val characters: IntRange, val value: String)

internal class DisplayWindow(val slice: ReadSlice) {
    val text = ByteText(slice.bytes)
    private val bytes = slice.bytes

    /** Both neighbours derive exactly the same break from the absolute byte boundary. */
    private fun boundary(index: Int): Int {
        if (index <= 0 || index >= bytes.size || bytes[index - 1] == 10.toByte()) return index
        for (i in index until minOf(bytes.size, index + 256)) {
            if (bytes[i] == 10.toByte()) return i + 1
        }
        // A very long line is soft-wrapped in bounded pieces without dropping characters.
        val chars = text.characters(index..index)
        return if (text.byteAt(chars.first) == index) index else text.byteAt(chars.last + 1)
    }

    fun part(nominal: Long, unit: Int): TextPart? {
        val next = minOf(nominal + unit, slice.total)
        if (nominal < slice.offset || minOf(next + 256, slice.total) > slice.offset + bytes.size) return null
        val start = boundary((nominal - slice.offset).toInt())
        val end = boundary((next - slice.offset).toInt())
        if (start >= end) return TextPart(start, end, IntRange.EMPTY, "")
        val chars = text.characters(start until end)
        // The item boundary itself supplies one visual newline.
        val value = text.value.substring(chars.first, chars.last + 1).removeSuffix("\n").removeSuffix("\r")
        return TextPart(start, end, chars, value)
    }
}
