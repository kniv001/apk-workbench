package io.github.kniv001.apkworkbench.core.dex

import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.features.DexResults
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class DexSearchTest {
    private val probe = File("src/androidTest/assets/browse-probe.dex").readBytes()
    private fun read(data: ByteArray = probe) =
        DexReader(data.size) { at, n -> data.copyOfRange(at, at + n) }

    @Test fun overloadedMethodsFieldsAndReferencesAreDistinguishedByTableAndId() {
        val dex = read()
        val methods = dex.search(DexIndex.METHOD, "TONE(", 0)
        assertEquals(2, methods.hits.size)
        for (hit in methods.hits) {
            val cls = dex.declaringClass(DexIndex.METHOD, hit.id)!!
            val member = dex.detail(cls).members.single { it.method && it.index == hit.id }
            assertTrue(hit.text.endsWith("->" + member.signature))
        }
        val fields = dex.search(DexIndex.FIELD, "Palette;", 0)
        assertEquals(2, fields.hits.size)
        for (hit in fields.hits) assertEquals(0, dex.declaringClass(DexIndex.FIELD, hit.id))
        val ref = dex.search(DexIndex.METHOD, "Ljava/lang/Object;", 0).hits.first()
        assertNull(dex.declaringClass(DexIndex.METHOD, ref.id))
        assertTrue(dex.search(DexIndex.STRING, "🌊", 0).hits.any { "山海" in it.text })
    }

    @Test fun brokenClassDataDoesNotBlockIndexSearch() {
        val copy = probe.clone()
        val view = ByteBuffer.wrap(copy).order(ByteOrder.LITTLE_ENDIAN)
        view.putInt(view.getInt(100) + 24, Int.MAX_VALUE)
        val dex = read(copy)
        assertEquals(2, dex.search(DexIndex.METHOD, "tone", 0).hits.size)
        assertThrows(DexFailure::class.java) { dex.detail(0) }
        view.putInt(view.getInt(60), Int.MAX_VALUE)
        val batch = read(copy).search(DexIndex.STRING, "山海", 0)
        assertEquals(1, batch.skipped)
        assertTrue(batch.hits.isNotEmpty())
    }

    // Synthetic table only. The header and bounded string_data ranges are the inputs under test.
    private fun strings(count: Int, value: (Int) -> String): ByteArray {
        val data = 112 + count * 4
        val bytes = ByteBuffer.allocate(7 * 1024 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        bytes.put("dex\n035\u0000".toByteArray())
        bytes.putInt(36, 112).putInt(40, 0x12345678).putInt(52, data)
        bytes.putInt(56, count).putInt(60, 112).putInt(108, data)
        bytes.position(data + 32)
        repeat(count) { id ->
            bytes.putInt(112 + 4 * id, bytes.position())
            val s = value(id)
            var size = s.length
            while (size >= 128) {
                bytes.put((size or 128).toByte())
                size = size ushr 7
            }
            bytes.put(size.toByte()).put(s.toByteArray()).put(0)
        }
        bytes.putInt(32, bytes.position()).putInt(104, bytes.position() - data)
        return bytes.array().copyOf(bytes.position())
    }

    @Test fun sparseTailDensePaginationAndEvictedPreview() {
        val data = strings(33001) { if (it == 33000) "zzz-target" else "entry$it" }
        val first = read(data).search(DexIndex.STRING, "target", 0)
        assertEquals(512, first.next)
        assertTrue(first.hits.isEmpty())
        var offset = first.next
        val ids = mutableListOf<Int>()
        while (offset < 33001) {
            val batch = read(data).search(DexIndex.STRING, "target", offset)
            assertTrue(batch.next in offset + 1..offset + 512)
            ids += batch.hits.map { it.id }
            offset = batch.next
        }
        assertEquals(listOf(33000), ids)
        val state = DexResults()
        repeat(15) {
            val start = state.next
            val page = read(data).search(DexIndex.STRING, "entry", start)
            state.append(start, page)
            state.append(start, page) // stale batch
        }
        assertEquals(720, state.count)
        assertEquals(0 to null, state.lookup(0))
        assertEquals(719, state.lookup(719).second!!.id)
        assertEquals("entry0", read(data).indexText(DexIndex.STRING, state.lookup(0).first))
    }

    @Test fun exhaustingAReaderRetriesTheSameIdAndKeepsLongTailMatches() {
        val data = strings(96) { "x".repeat(60000) + "needle$it" }
        val sparse = read(data).search(DexIndex.STRING, "needle9", 0)
        assertTrue(sparse.next in 1..89)
        val rest = read(data).search(DexIndex.STRING, "needle9", sparse.next)
        assertEquals(listOf(9) + (90..95), (sparse.hits + rest.hits).map { it.id })
        var offset = 0
        while (offset < 96) {
            val batch = read(data).search(DexIndex.STRING, "needle", offset)
            assertEquals(0, batch.skipped)
            assertTrue(batch.next > offset)
            assertEquals((offset until batch.next).toList(), batch.hits.map { it.id })
            assertTrue(batch.hits.all { it.truncated && it.text.length <= 384 && "needle" in it.text })
            offset = batch.next
        }
    }

    @Test fun literalSearchMatchesDecoderAcrossPagesAndFallsBackForUnicode() {
        val values = listOf(
            "a".repeat(22000) + "AbAbABAab",
            "q".repeat(32700) + "12aBaBaBAAb34",
            "B".repeat(1050) + "山海" + "ABABABAAB",
            "山".repeat(12000) + "尾",
            "i".repeat(65000),
        )
        val data = strings(values.size) { values[it] }
        for (needle in listOf("ABabAbaab", "A", "山海", "海aba", "尾", "z", "I".repeat(128))) {
            val found = read(data).search(DexIndex.STRING, needle, 0)
            assertEquals(0, found.skipped)
            assertEquals(values.indices.filter { values[it].contains(needle, true) }, found.hits.map { it.id })
        }
        val view = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        data[view.getInt(112) + 1500] = 0
        assertEquals(1, read(data).search(DexIndex.STRING, "missing", 0).skipped)
    }

    @Test fun invalidInputCancellationAndSourceChange() {
        assertThrows(DexFailure::class.java) { read().search(DexIndex.METHOD, "", -1) }
        assertThrows(DexFailure::class.java) { read().search(DexIndex.FIELD, "", Int.MAX_VALUE) }
        assertThrows(DexFailure::class.java) { read().search(DexIndex.STRING, "x".repeat(129), 0) }
        val files = mutableMapOf("probe.dex" to probe)
        ReadWorkspace.open(Project("demo", "test"), MemorySource("test", files)).use { ws ->
            val entry = ws.snapshot.entries.single()
            var cancel = false
            val reader = DexReader(ws, entry) { cancel }
            cancel = true
            assertEquals(Problem.CANCELLED, assertThrows(WorkspaceException::class.java) {
                reader.search(DexIndex.METHOD, "tone", 0)
            }.problem)
            cancel = false
            files["probe.dex"] = probe.clone().apply { this[0] = 0 }
            assertEquals(Problem.CHANGED, assertThrows(WorkspaceException::class.java) {
                reader.search(DexIndex.METHOD, "tone", 0)
            }.problem)
        }
    }
}
