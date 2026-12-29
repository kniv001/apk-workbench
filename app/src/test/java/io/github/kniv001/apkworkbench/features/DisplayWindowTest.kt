package io.github.kniv001.apkworkbench.features

import io.github.kniv001.apkworkbench.core.workspace.*
import org.junit.Assert.*
import org.junit.Test

class DisplayWindowTest {
    private val ref = ObjectRef(SnapshotId("p", "s", "v"), "text")

    @Test fun successiveWindowsAgreeAcrossUtf8NewlinesAndVeryLongLines() {
        val original = "a".repeat(1023) + "🌏" + "山景".repeat(16000) +
            "\r\n" + "竹".repeat(89) + "\n" + "中文🙂🚆123456789\n".repeat(2000) + "终"
        val bytes = original.toByteArray()
        var previousEnd = 0
        for (base in bytes.indices step TEXT_UNIT) {
            val block = base / 4096
            val lo = maxOf(0, (block - 1) * 4096 - 16)
            val hi = minOf(bytes.size, (block + 3) * 4096 + 512)
            val display = DisplayWindow(ReadSlice(ref, lo.toLong(), bytes.copyOfRange(lo, hi), bytes.size.toLong()))
            val part = requireNotNull(display.part(base.toLong(), TEXT_UNIT))
            assertEquals(previousEnd, lo + part.start)
            previousEnd = lo + part.end
            val expected = bytes.copyOfRange(lo + part.start, previousEnd).decodeToString(throwOnInvalidSequence = true)
            assertEquals(expected.removeSuffix("\n").removeSuffix("\r"), part.value)
            assertTrue(part.end - part.start <= TEXT_UNIT + 256)
        }
        assertEquals(bytes.size, previousEnd)
    }

    @Test fun outOfWindowIsNotMistakenForAnEmptyFile() {
        val display = DisplayWindow(ReadSlice(ref, 4096L, ByteArray(2048), 20000L))
        assertNull(display.part(1024, TEXT_UNIT))
        assertNull(display.part(5120, TEXT_UNIT))
        assertNotNull(display.part(4096, TEXT_UNIT))
    }
}
