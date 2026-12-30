package io.github.kniv001.apkworkbench.core.dex

import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

class DexReaderTest {
    private val good = File("src/androidTest/assets/browse-probe.dex").readBytes()
    private fun inspect(raw: ByteArray, action: (DexReader) -> Unit) {
        val source = MemorySource("test", mapOf("classes.dex" to raw))
        ReadWorkspace.open(Project("demo", "test"), source).use {
            val before = raw.clone()
            action(DexReader(it, it.snapshot.entries.single()))
            assertArrayEquals(before, raw)
        }
    }

    @Test fun standaloneClassHierarchyOverloadsAndLazyBody() = inspect(good) { dex ->
        assertEquals(1, dex.header.classes)
        assertEquals(8, dex.header.methods)
        val def = dex.detail(0)
        assertEquals("dev.probe.Palette", def.owner.name)
        assertEquals("Ljava/lang/Object;", def.parent)
        assertEquals(listOf("Ljava/lang/Runnable;"), def.interfaces)
        assertEquals(setOf("tone(I)I", "tone(Ljava/lang/String;)Ljava/lang/String;"),
            def.members.filter { it.signature.startsWith("tone") }.map { it.signature }.toSet())
        assertEquals(4, def.members.count { it.method })
        assertEquals(2, def.members.count { !it.method })
        assertTrue(dex.body(def.members.first { it.signature == "run()V" }).units > 0)
        assertTrue((0 until dex.header.strings).any { dex.string(it) == "山海🌊" })
        assertThrows(DexFailure::class.java) { dex.detail(1) }
    }

    @Test fun unsupportedContainerAndHostileOffsetsStopWithinBounds() {
        for (bytes in listOf(good.copyOf(111), good.copyOf(160), good.clone().also { it[0] = 1 },
            good.clone().also { "041".toByteArray().copyInto(it, 4) })) {
            assertThrows(DexFailure::class.java) { inspect(bytes) {} }
        }
        for (off in listOf(32, 36, 40, 52, 56, 60, 68, 84, 88, 100, 108)) {
            val bytes = good.clone()
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).putInt(off, Int.MAX_VALUE)
            assertThrows(DexFailure::class.java) { inspect(bytes) { it.detail(0) } }
        }
    }

    @Test fun badClassDataDoesNotInvalidateUnrelatedNamesOrRunPastTheWindow() {
        val bytes = good.clone()
        val view = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val data = view.getInt(view.getInt(100) + 24)
        bytes.fill(0x80.toByte(), data, data + 6)
        inspect(bytes) {
            assertEquals("dev.probe.Palette", it.owner(0).name)
            assertThrows(DexFailure::class.java) { it.detail(0) }
        }
    }

    @Test fun malformedInputsOnlyReturnBoundedResultsOrAFormatFailure() {
        val random = java.util.Random(71)
        repeat(240) {
            val bytes = good.clone()
            bytes[random.nextInt(bytes.size)] = random.nextInt(256).toByte()
            try {
                inspect(bytes) { dex ->
                    dex.detail(0).members.filter { it.codeOffset != 0 }.forEach { dex.body(it) }
                    for (i in 0 until minOf(48, dex.header.strings)) dex.string(i)
                }
            } catch (_: DexFailure) { /* A malformed record is a supported outcome. */ }
        }
    }

    @Test fun forgedSizeAndInvalidStringOffsetDoNotEscapeTheEntry() {
        val raw = good.clone()
        val view = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        view.putInt(view.getInt(60), Int.MAX_VALUE)
        inspect(raw) { reader -> assertThrows(DexFailure::class.java) { reader.string(0) } }
        ReadWorkspace.open(Project("demo", "test"), MemorySource("test", mapOf("classes.dex" to good))).use {
            val fake = it.snapshot.entries.single().copy(size = 4096L)
            assertEquals(Problem.CHANGED, assertThrows(WorkspaceException::class.java) { DexReader(it, fake) }.problem)
        }
    }

    @Test fun cancellationAndStaleSnapshotPropagate() {
        val rows = mutableMapOf("standalone.dex" to good)
        ReadWorkspace.open(Project("demo", "test"), MemorySource("test", rows)).use {
            val entry = it.snapshot.entries.single()
            assertEquals(Problem.CANCELLED, assertThrows(WorkspaceException::class.java) {
                DexReader(it, entry) { true }
            }.problem)
            val reader = DexReader(it, entry)
            rows["standalone.dex"] = good.clone().apply { this[0] = 0 }
            assertEquals(Problem.CHANGED, assertThrows(WorkspaceException::class.java) { reader.verify() }.problem)
        }
    }
}
