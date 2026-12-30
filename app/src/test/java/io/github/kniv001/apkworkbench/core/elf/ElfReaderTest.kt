package io.github.kniv001.apkworkbench.core.elf

import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class ElfReaderTest {
    private fun fixture(bits: Int = 64) = File("src/androidTest/assets/palette$bits.elf").readBytes()
    private fun ByteArray.edit() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)

    private fun inspect(raw: ByteArray, action: (ElfReader) -> Unit) {
        val before = raw.copyOf()
        val source = MemorySource("test", mapOf("libpalette.so" to raw))
        ReadWorkspace.open(Project("demo", "test"), source).use {
            action(ElfReader(it, it.snapshot.entries.single()))
            assertArrayEquals(before, raw)
        }
    }

    @Test fun matchesNdkReadelfOnBothClasses() {
        for (bits in listOf(32, 64)) inspect(fixture(bits)) { reader ->
            val info = reader.summary()
            assertEquals(bits, info.bits)
            assertEquals(if (bits == 32) "ARM" else "AArch64", info.arch)
            assertNull(info.issue)
            assertEquals(listOf("R-E", "RW-"), info.loads.map { it.access })
            assertEquals(if (bits == 32) 4096L else 16384L, info.loads.first().align)
            assertEquals(DynamicNames("libpalette.so", listOf("libm.so", "libc.so")), info.names)
            assertEquals("x86", info.mismatchedAbi("apk/lib/x86/libpalette.so"))
            assertNull(info.mismatchedAbi("assets/libpalette.so"))
            assertEquals(ElfExports(listOf("Java_dev_probe_Palette_tone", "palette_version"), null), reader.exports())
        }
    }

    @Test fun aMissingOrInvalidSectionTableDoesNotHideDependencies() {
        for (missing in listOf(true, false)) {
            val raw = fixture()
            raw.edit().putLong(40, if (missing) 0 else Long.MAX_VALUE).putShort(60, if (missing) 0 else 100)
            inspect(raw) {
                assertEquals(2, it.summary().names!!.needed.size)
                assertEquals(if (missing) ElfProblem.MISSING else ElfProblem.INVALID, it.exports().issue)
            }
        }
    }

    @Test fun unmappedDynamicStringsPreserveLoadsAndIndependentExports() {
        val raw = fixture()
        val buf = raw.edit()
        val dynamic = (0 until buf.getShort(56)).map { 64 + 56 * it }.single { buf.getInt(it) == 2 }
        val start = buf.getLong(dynamic + 8).toInt()
        val strings = (start until start + buf.getLong(dynamic + 32).toInt() step 16).single { buf.getLong(it) == 5L }
        buf.putLong(strings + 8, Long.MAX_VALUE)
        inspect(raw) {
            val info = it.summary()
            assertNull(info.names)
            assertEquals(ElfProblem.INVALID, info.issue)
            assertEquals(2, info.loads.size)
            assertEquals(2, it.exports().names.size)
        }
    }

    @Test fun rejectTruncationUnknownEndiannessInvalidRangeAndExcessCount() {
        for (data in listOf(fixture().copyOf(3), fixture().copyOf(128), fixture().also { it[5] = 2 },
            fixture().also { it.edit().putLong(32, Long.MAX_VALUE) }, fixture().also { it.edit().putShort(56, 500) })) {
            assertThrows(ElfFailure::class.java) { inspect(data) {} }
        }
    }

    @Test fun rejectUnterminatedNamesWithoutReadingBeyondStringTable() {
        val raw = fixture()
        val buf = raw.edit()
        val dynamic = (0 until buf.getShort(56)).map { 64 + 56 * it }.single { buf.getInt(it) == 2 }
        val start = buf.getLong(dynamic + 8).toInt()
        val fields = start until start + buf.getLong(dynamic + 32).toInt() step 16
        val first = buf.getLong(fields.first { buf.getLong(it) == 1L } + 8)
        buf.putLong(fields.single { buf.getLong(it) == 10L } + 8, first + 1)
        inspect(raw) {
            assertEquals(ElfProblem.INVALID, it.summary().issue)
            assertNull(it.exports().issue)
        }
    }

    @Test fun corruptedExportTableCannotChangeTheVerifiedOverview() {
        val raw = fixture()
        val buf = raw.edit()
        val sections = buf.getLong(40).toInt()
        val dynsym = (0 until buf.getShort(60)).map { sections + it * 64 }.single { buf.getInt(it + 4) == 11 }
        buf.putInt(dynsym + 40, -1)
        inspect(raw) {
            assertEquals(ElfProblem.INVALID, it.exports().issue)
            assertEquals("libpalette.so", it.summary().names!!.soname)
        }
    }

    @Test fun changedWorkspaceIsNeverPresentedAsPartialMetadata() {
        val files = mutableMapOf("file.so" to fixture())
        val source = MemorySource("demo", files)
        ReadWorkspace.open(Project("demo", "demo"), source).use {
            val reader = ElfReader(it, it.snapshot.entries.single())
            files["file.so"] = fixture(32)
            assertEquals(Problem.CHANGED, assertThrows(WorkspaceException::class.java) { reader.summary() }.problem)
        }
    }

    @Test fun cancellationIsNotAFormatError() {
        val source = MemorySource("demo", mapOf("file.so" to fixture()))
        ReadWorkspace.open(Project("demo", "demo"), source).use {
            var stop = false
            val reader = ElfReader(it, it.snapshot.entries.single()) { stop }
            stop = true
            assertEquals(Problem.CANCELLED, assertThrows(WorkspaceException::class.java) { reader.exports() }.problem)
        }
    }
}
