package io.github.kniv001.apkworkbench.core.apk

import io.github.kniv001.apkworkbench.core.objects.Area
import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ApkWorkspaceTest {
    @get:Rule val folder = TemporaryFolder()
    private val archive get() = File(folder.root, "sample.apk")
    private val project = Project("Sample", "apk:test", "project")
    private var version = "v1"
    private var granted = true
    private val data = ByteArray(500000) { (it * 37).toByte() }
    private val dexData by lazy { ByteArray(13 * BLOCK_BYTES + 37) { (it * 29 + it / BLOCK_BYTES).toByte() } }
    private val marker = "AndroidManifest.xml"

    private fun pack(vararg paths: String, manifest: Boolean = true, comment: Boolean = false) {
        ZipOutputStream(archive.outputStream()).use { zip ->
            if (comment) zip.setComment("workbench")
            for (path in paths.toList() + if (manifest) listOf(marker) else emptyList()) {
                val bytes = when {
                    path.endsWith('/') || path == "empty" -> byteArrayOf()
                    path == marker -> byteArrayOf(3, 0, 8, 0)
                    path.endsWith(".bin") -> data
                    path.endsWith(".dex") -> dexData
                    else -> path.toByteArray()
                }
                val entry = ZipEntry(path)
                if (path == "raw.bin" || path == "raw.dex" || path.endsWith(".txt")) {
                    entry.method = ZipEntry.STORED
                    entry.size = bytes.size.toLong()
                    entry.crc = CRC32().apply { update(bytes) }.value
                }
                zip.putNextEntry(entry)
                zip.write(bytes)
                zip.closeEntry()
            }
        }
    }

    private fun mount(cancelled: () -> Boolean = { false }) =
        ApkSource.mount(project.sourceKey, {
            if (!granted) throw SecurityException()
            ApkHandle(archive.inputStream(), version)
        }, folder.root, project.id, cancelled)

    private fun open(source: ApkSource = mount()) =
        ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace

    private fun expect(problem: Problem, block: () -> Unit) {
        assertEquals(problem, assertThrows(WorkspaceException::class.java, block).problem)
    }

    private fun ReadWorkspace.ref(path: String) = snapshot.entries.single { it.ref.path == "apk/$path" }.ref

    @Test fun nestedWorkspacePreservesEmptyFoldersAndHasSeparateScratchSpace() {
        pack("empty-dir/", "assets/示例.json", "tmp/keep.txt", "empty", "blob", comment = true)
        val scratch = File(folder.root, "workspaces/project/tmp/keep.txt")
        scratch.parentFile!!.mkdirs()
        scratch.writeText("private")
        val source = mount()
        open(source).use { ws ->
            assertTrue(ws.snapshot.indexed)
            assertEquals(0, source.stats().inflatedBytes)
            assertEquals(0, ws.stats().bytesRead)
            assertTrue(ws.snapshot.directories.containsAll(listOf("apk", "tmp", "apk/empty-dir", "apk/tmp")))
            val index = ProjectIndex(ws.snapshot)
            val group = index.group(Area.CONFIG)
            assertEquals(setOf("apk/AndroidManifest.xml", "apk/assets/示例.json"),
                index.related(group).map { it.ref.path }.toSet())
            assertEquals("assets/示例.json", ws.read(ws.ref("assets/示例.json")).bytes.decodeToString())
            assertEquals("tmp/keep.txt", ws.read(ws.ref("tmp/keep.txt")).bytes.decodeToString())
            assertEquals("private", ws.read(ws.snapshot.entries.single { it.ref.path == "tmp/keep.txt" }.ref).bytes.decodeToString())
            assertEquals(0, ws.read(ws.ref("empty")).bytes.size)
            assertEquals(Area.OTHER, index.file("apk/blob").area)
        }
        assertEquals(0L, source.stats().temporaryBytes)
    }

    @Test fun storedSeekAndIncrementalDeflateHaveDifferentCosts() {
        pack("raw.bin", "packed.bin")
        val before = archive.readBytes()
        val source = mount()
        assertTrue(source.stats().archiveBytes < 2048)
        open(source).use { ws ->
            val raw = ws.ref("raw.bin")
            assertArrayEquals(data.copyOfRange(460000, 460020), ws.read(raw, 460000, 20).bytes)
            assertTrue(source.stats().archiveBytes < 70000)
            assertEquals(0, source.stats().inflatedBytes)
            val zipped = ws.ref("packed.bin")
            assertArrayEquals(data.copyOfRange(65000, 67000), ws.read(zipped, 65000, 2000).bytes)
            assertEquals(131072L, source.stats().inflatedBytes)
            assertArrayEquals(data.takeLast(16).toByteArray(), ws.read(zipped, data.size - 16L, 16).bytes)
            assertEquals(data.size.toLong(), source.stats().inflatedBytes)
            assertArrayEquals(data.copyOfRange(210000, 210016), ws.read(zipped, 210000, 16).bytes)
            assertEquals(data.size.toLong(), source.stats().inflatedBytes)
            ws.trim()
            assertEquals(0, source.stats().temporaryBytes)
            expect(Problem.RANGE) { ws.read(raw, 500001) }
        }
        assertArrayEquals(before, archive.readBytes())
        assertEquals(listOf(archive), folder.root.listFiles()!!.toList())
    }

    @Test fun completeCompressedXmlUsesNoScratchAndRejectsBrokenCrc() {
        val full = ByteArray(BLOCK_BYTES) { (it * 23).toByte() }
        ZipOutputStream(archive.outputStream()).use { zip ->
            for (name in listOf("broken.xml", "good.xml", marker)) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(if (name == marker) byteArrayOf(3, 0, 8, 0) else full)
                zip.closeEntry()
            }
        }
        val bytes = archive.readBytes()
        val first = bytes.u32(bytes.size - 22 + 16).toInt()
        bytes[first + 16] = (bytes[first + 16].toInt() xor 1).toByte()
        archive.writeBytes(bytes)
        val source = mount()
        open(source).use { ws ->
            expect(Problem.APK_ENTRY) { ws.window(ws.ref("broken.xml"), 0, BLOCK_BYTES) }
            assertArrayEquals(full, ws.window(ws.ref("good.xml"), 0, BLOCK_BYTES).bytes)
            assertEquals(0L, source.stats().temporaryBytes)
        }
    }

    @Test fun badEntryDoesNotInvalidateSiblingsOrIndex() {
        pack("wrong.txt", "good.txt", "method", "wrong.bin")
        val bytes = archive.readBytes()
        var i = bytes.size - 22
        i = bytes.u32(i + 16).toInt()
        val first = bytes.u32(i + 42).toInt()
        bytes[first + 30 + "wrong.txt".length] = 0
        repeat(2) { i += 46 + bytes.u16(i + 28) + bytes.u16(i + 30) + bytes.u16(i + 32) }
        bytes[i + 10] = 70
        bytes[bytes.u32(i + 42).toInt() + 8] = 70
        i += 46 + bytes.u16(i + 28) + bytes.u16(i + 30) + bytes.u16(i + 32)
        bytes[i + 16] = (bytes[i + 16].toInt() xor 1).toByte()
        archive.writeBytes(bytes)
        open().use { ws ->
            expect(Problem.APK_ENTRY) { ws.read(ws.ref("wrong.txt")) }
            expect(Problem.APK_METHOD) { ws.read(ws.ref("method")) }
            ws.read(ws.ref("wrong.bin"))
            expect(Problem.APK_ENTRY) { ws.read(ws.ref("wrong.bin"), 499999, 1) }
            expect(Problem.APK_ENTRY) { ws.read(ws.ref("wrong.bin")) }
            ws.verifySnapshot()
            assertEquals("good.txt", ws.read(ws.ref("good.txt")).bytes.decodeToString())
        }
    }

    @Test fun invalidDirectoryPathsAndDuplicatesStopEnumeration() {
        pack("file", manifest = false)
        expect(Problem.NOT_APK) { mount() }
        for (path in listOf("../bad", "/absolute", "bad//name", "a/./b", "c\\d")) {
            pack(path)
            expect(Problem.UNSAFE) { mount() }
        }
        pack("assets", "assets/item")
        expect(Problem.APK_DUPLICATE) { mount() }
        pack("aaa", "bbb")
        val bytes = archive.readBytes()
        val start = bytes.u32(bytes.size - 6).toInt()
        val second = start + 46 + bytes.u16(start + 28) + bytes.u16(start + 30)
        "aaa".toByteArray().copyInto(bytes, second + 46)
        archive.writeBytes(bytes)
        expect(Problem.APK_DUPLICATE) { mount() }
        bytes[start] = 0
        archive.writeBytes(bytes)
        expect(Problem.APK_DIRECTORY) { mount() }
        archive.writeBytes(bytes.copyOf(12))
        expect(Problem.APK_DIRECTORY) { mount() }
    }

    @Test fun revokedAndChangedSourcesCannotReuseCachedData() {
        pack("packed.bin")
        val ws = open()
        val ref = ws.ref("packed.bin")
        ws.read(ref)
        version = "v2"
        expect(Problem.CHANGED) { ws.read(ref) }
        ws.close()
        open().use { next ->
            assertNotEquals(ref.snapshot, next.snapshot.id)
            expect(Problem.CHANGED) { next.read(ref) }
            val fresh = next.ref("packed.bin")
            next.read(fresh)
            granted = false
            expect(Problem.REVOKED) { next.read(fresh) }
        }
    }

    @Test fun cancellationLeavesNoExtractedFilesAndCanReopen() {
        pack("packed.bin", "unknown")
        var polls = 0
        expect(Problem.CANCELLED) { mount { ++polls > 3 } }
        val source = mount()
        open(source).use { ws ->
            expect(Problem.CANCELLED) {
                ws.read(ws.ref("packed.bin"), 470000, 100) { source.stats().inflatedBytes > 32000 }
            }
            assertEquals(0L, source.stats().temporaryBytes)
            assertTrue(source.stats().inflatedBytes in 1L..65536L)
            assertEquals("unknown", ws.read(ws.ref("unknown")).bytes.decodeToString())
        }
        open().use { ws -> assertEquals(3, ws.snapshot.entries.size) }
        assertEquals(listOf(archive), folder.root.listFiles()!!.toList())
    }

    private fun ApkSource.page(path: String, block: Int): ByteArray {
        val at = block * BLOCK_BYTES
        return readRange(Child(path, "apk/$path", false), at.toLong(),
            minOf(BLOCK_BYTES, dexData.size - at)) { false }
    }

    @Test fun interleavedDexEntriesReuseIndependentPrefixesAndResumeAtTheHighWaterMark() {
        pack("classes.dex", "classes2.dex", "raw.dex", "packed.bin")
        val source = mount()
        open(source).use { ws ->
            val expected = dexData.copyOfRange(9 * BLOCK_BYTES, 10 * BLOCK_BYTES)
            assertArrayEquals(expected, source.page("classes.dex", 9))
            assertArrayEquals(expected, source.page("classes2.dex", 9))
            ws.read(ws.ref("packed.bin"))
            val before = source.stats()
            val earlier = dexData.copyOfRange(BLOCK_BYTES, 2 * BLOCK_BYTES)
            assertArrayEquals(earlier, source.page("classes.dex", 1))
            assertArrayEquals(earlier, source.page("classes2.dex", 1))
            val after = source.stats()
            assertEquals(before.archiveBytes, after.archiveBytes)
            assertEquals(before.inflatedBytes, after.inflatedBytes)
            assertEquals(2L * BLOCK_BYTES, after.reusedBytes - before.reusedBytes)
            source.page("classes.dex", 12)
            assertEquals(3L * BLOCK_BYTES, source.stats().inflatedBytes - after.inflatedBytes)
            assertArrayEquals(dexData.takeLast(37).toByteArray(), source.page("classes.dex", 13))
            val last = dexData.takeLast(37).toByteArray()
            assertArrayEquals(last, source.page("raw.dex", 13))
            assertArrayEquals(expected, source.page("raw.dex", 9))
            assertArrayEquals(earlier, source.page("raw.dex", 1))
            val stored = source.stats()
            assertArrayEquals(expected, source.page("raw.dex", 9))
            assertArrayEquals(last, source.page("raw.dex", 13))
            assertArrayEquals(earlier, source.page("raw.dex", 1))
            assertEquals(stored.archiveBytes, source.stats().archiveBytes)
            assertEquals(stored.temporaryBytes, source.stats().temporaryBytes)
            assertEquals(0L, source.stats().evictions)
            ws.trim()
            assertEquals(0L, source.stats().temporaryBytes)
            source.page("classes.dex", 1)
            assertEquals(2L * BLOCK_BYTES, source.stats().temporaryBytes)
        }
        assertEquals(0L, source.stats().temporaryBytes)
    }

    @Test fun leastRecentlyUsedDexIsReleasedAndCanBeRebuilt() {
        pack("one.dex", "two.dex", "three.dex", "four.dex")
        val source = mount()
        open(source).use {
            for (name in listOf("one", "two", "three", "one", "four")) source.page("$name.dex", 5)
            assertEquals(1L, source.stats().evictions)
            assertEquals(18L * BLOCK_BYTES, source.stats().temporaryBytes)
            val before = source.stats().inflatedBytes
            source.page("one.dex", 1)
            assertEquals(before, source.stats().inflatedBytes)
            source.page("two.dex", 1)
            assertEquals(before + 2L * BLOCK_BYTES, source.stats().inflatedBytes)
            assertEquals(2L, source.stats().evictions)
        }
    }

    @Test fun staleOrRevokedMountCannotReuseDexPages() {
        pack("classes.dex", "raw.dex")
        for (problem in listOf(Problem.CHANGED, Problem.REVOKED)) {
            val source = mount()
            open(source).use { ws ->
                ws.read(ws.ref("classes.dex"))
                ws.read(ws.ref("raw.dex"))
                assertEquals(2L * BLOCK_BYTES, source.stats().temporaryBytes)
                if (problem == Problem.CHANGED) version = "v2" else granted = false
                expect(problem) { ws.read(ws.ref("classes.dex")) }
                assertEquals(0L, source.stats().temporaryBytes)
                assertEquals(0, ws.stats().resident)
            }
        }
    }

    @Test fun brokenDexCrcOrCancellationDropsOnlyItsOwnPrefix() {
        pack("bad.dex", "good.dex", "stop.dex")
        val zip = archive.readBytes()
        val central = zip.u32(zip.size - 6).toInt()
        zip[central + 16] = (zip[central + 16].toInt() xor 1).toByte()
        archive.writeBytes(zip)
        val source = mount()
        open(source).use { ws ->
            val first = source.page("good.dex", 0)
            ws.read(ws.ref("bad.dex"))
            expect(Problem.APK_ENTRY) { ws.read(ws.ref("bad.dex"), dexData.size - 1L, 1) }
            expect(Problem.APK_ENTRY) { ws.read(ws.ref("bad.dex")) }
            assertEquals(BLOCK_BYTES.toLong(), source.stats().temporaryBytes)
            val before = source.stats().inflatedBytes
            expect(Problem.CANCELLED) {
                ws.read(ws.ref("stop.dex"), dexData.size - 1L, 1) { source.stats().inflatedBytes > before }
            }
            assertEquals(BLOCK_BYTES.toLong(), source.stats().temporaryBytes)
            val total = source.stats().inflatedBytes
            assertArrayEquals(first, source.page("good.dex", 0))
            assertEquals(total, source.stats().inflatedBytes)
            assertEquals(dexData.last(), ws.read(ws.ref("stop.dex"), dexData.size - 1L, 1).bytes.single())
        }
    }

    @Test fun storedDexStillReadsIfPrivateCacheIsUnavailable() {
        pack("raw.dex")
        val unavailable = folder.newFile("not-a-directory")
        val source = ApkSource.mount(project.sourceKey, { ApkHandle(archive.inputStream(), version) },
            unavailable, project.id) { false }
        open(source).use { ws ->
            assertArrayEquals(dexData.takeLast(37).toByteArray(), ws.read(ws.ref("raw.dex"), dexData.size - 37L, 37).bytes)
            assertEquals(0L, source.stats().temporaryBytes)
            assertEquals(1L, source.stats().fallbacks)
        }
    }

    @Test fun decoderPagesCannotBeChangedThroughPublicSlices() {
        pack("classes.dex")
        open().use { ws ->
            val entry = ws.snapshot.entries.single { it.ref.path.endsWith(".dex") }
            val view = ws.decoderBytes(entry, { false }) {}
            val expected = view[37]
            val public = ws.window(entry.ref, 0, BLOCK_BYTES)
            public.bytes.fill(0)
            assertNotEquals(0, expected)
            assertEquals(expected, view[37])
            assertEquals(expected.toByte(), ws.read(entry.ref, 37, 1).bytes.single())
            assertEquals(BLOCK_BYTES.toLong(), ws.stats().bytesRead)
            assertEquals(2L, ws.stats().hits)
        }
    }
}
