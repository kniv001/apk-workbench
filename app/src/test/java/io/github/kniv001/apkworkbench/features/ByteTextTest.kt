package io.github.kniv001.apkworkbench.features

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ByteTextTest {
    @Test fun multibyteCharactersCanStraddleRows() {
        val text = ByteText("1234567山🌏a".toByteArray())
        assertFalse(text.binary)
        assertEquals("1234567山", text.value.slice(text.characters(0..7)))
        assertEquals("山🌏a", text.value.slice(text.characters(8..14)))
        assertEquals(10, text.byteAt(8))
        assertEquals(10, text.byteAt(9))
        assertEquals(14, text.byteAt(10))
        assertEquals("🌏", text.value.slice(text.characters(12..12)))
    }

    @Test fun malformedTruncatedAndControlBytesCannotShiftFollowingOffsets() {
        val text = ByteText(byteArrayOf(0, -1, -30, 65, 10, -28, -72))
        assertTrue(text.binary)
        assertEquals("···A\n··", text.value)
        for (index in 0..6) {
            assertEquals(index, text.byteAt(index))
            assertEquals(index..index, text.characters(index..index))
        }
    }

    @Test fun phoneRowsRespectGlyphWidthsAndControlBytes() {
        val text = ByteText("AB山🌏\n".toByteArray())
        assertEquals(ByteText.Symbol("山", 3), text.symbol(2, 8))
        assertEquals(ByteText.Symbol("🌏", 3), text.symbol(5, 8))
        assertEquals(ByteText.Symbol("·", 1), text.symbol(8, 10))
        assertEquals(ByteText.Symbol("·", 1), text.symbol(9, 10))
        assertEquals("F3", hexByte(0xf3.toByte()))
    }

    @Test fun emptyAndPartialRows() {
        assertEquals("", ByteText(byteArrayOf()).value)
        assertEquals(0, ByteText(byteArrayOf()).byteAt(0))
        assertEquals("00FFFF", hexAddress(65535))
        assertEquals("1000000", hexAddress(16777216))
        assertEquals("FC FD FE FF", hexRow(252, 256) { it.toByte().toInt() })
    }

    @Test fun allBytesCanBeLocatedInMixedBinaryData() {
        val bytes = ByteArray(4096) { ((it * 73 + it / 3) % 256).toByte() }
        val page = ByteText(bytes)
        for (index in bytes.indices) {
            val chars = page.characters(index..index)
            assertTrue(page.byteAt(chars.first) <= index)
            assertTrue(page.byteAt(chars.last + 1) > index)
        }
    }
}
