package io.github.kniv001.apkworkbench.core.resources

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

class ResourceTraceTest {
    private fun read(path: String) = ZipFile(File("src/androidTest/assets/resource-probe.apk")).use { zip ->
        zip.getInputStream(zip.getEntry(path)).readBytes()
    }
    private val manifest = read("AndroidManifest.xml")
    private val table = read("resources.arsc")

    @Test fun knownAnswersForBothDensitiesAcrossAllLauncherIds() {
        val root = binaryXml(manifest)
        val info = root.manifest()
        assertEquals("dev.probe.icons", info.packageName)
        assertEquals("1.2 · 8", info.version)
        assertEquals("26 → 36", info.sdk)
        assertEquals(listOf(null, "dev.probe.icons.Main", "dev.probe.icons.Main"), info.launchers.map { it.target })
        val ids = listOf(0x7f010000, 0x7f020000, 0x7f010002)
        assertEquals(ids, info.launchers.map { it.icon?.reference })
        val resources = resourceTable(table)
        for (id in ids) for ((dpi, file) in listOf(160 to "res/blue", 320 to "res/green")) {
            val trace = resources.trace(id, dpi, 35, root, ::read)
            assertTrue(trace.gaps.toString(), trace.gaps.isEmpty())
            assertEquals(file, trace.steps.last().file)
            assertEquals(dpi, trace.steps.last().entry.config.dpi)
            assertArrayEquals(read(file), trace.images.single().bytes)
            assertTrue(trace.users.any { "drawable/mark" in it })
            assertTrue(trace.users.any { "mipmap/mark" in it })
            assertTrue(trace.users.any { ".Alternate" in it })
            if (id == ids.last()) assertEquals(listOf(id, 0x7f010001, ids.first()), trace.steps.map { it.entry.id })
        }
    }

    @Test fun unsupportedConfigurationsAndBrokenLinksNeverBecomeSuccessfulMatches() {
        fun row(id: Int, alias: Int, config: Config = Config(0, 0)) =
            ResourceEntry(id, "probe", "drawable", "shared", config, ResourceValue(1, alias))
        val entries = listOf(row(1, 2), row(2, 1), row(3, 9), row(4, 1, Config(160, 36)),
            row(5, 1, Config(0, 0, true)), row(6, 1), row(6, 2))
        val resources = ResourceTable(entries)
        fun gap(id: Int) = resources.trace(id, 160, 35, null, { error("Unexpected read") }).gaps.single()
        assertEquals(Gap.CYCLE, gap(1))
        assertEquals(Gap.MISSING, gap(3))
        assertEquals(Gap.CONFIG, gap(4))
        assertEquals(Gap.CONFIG, gap(5))
        assertEquals(Gap.AMBIGUOUS, gap(6))
        assertNull(resources.reference(ResourceValue(3, 0, "@drawable/shared")))
        val missing = resourceTable(table).trace(0x7f010000, 160, 35, null, { throw DecodeFailure(Gap.MISSING) })
        assertEquals(setOf(Gap.MISSING), missing.gaps)
        assertTrue(missing.images.isEmpty())
    }

    @Test fun densityAndSdkAreSelectedIndependently() {
        val table = resourceTable(table)
        assertEquals(320, table.select(0x7f010000, 240, 35).config.dpi)
        assertEquals(320, table.select(0x7f010000, 640, 35).config.dpi)
        val base = table.entries.first()
        val variants = ResourceTable(listOf(base.copy(config = Config(160, 0)),
            base.copy(config = Config(65534, 26)), base.copy(config = Config(65534, 37))))
        assertEquals(Config(160, 0), variants.select(base.id, 160, 23).config)
        assertEquals(Config(65534, 26), variants.select(base.id, 160, 35).config)
    }

    @Test fun sparseShortAndCompactEntriesPreserveResourceIdentity() {
        val expected = resourceTable(table).entries
        for (format in listOf(1, 2)) {
            val bytes = table.clone()
            val data = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            // Re-encode the one-entry mipmap configurations in-place with their original values.
            var edited = 0
            Chunk(bytes).children { pkg ->
                if (pkg.type == 0x200) pkg.children { type ->
                    if (type.type == 0x201 && type.byte(8) == 2) {
                        assertEquals(1, type.int(12))
                        assertEquals(0, type.int(type.header))
                        data.put(type.base + 9, format.toByte())
                        val at = type.base + type.int(16)
                        val key = data.getInt(at + 4)
                        val value = data.getInt(at + 12)
                        assertEquals(3, data.get(at + 11).toInt())
                        data.putShort(at, key.toShort())
                        data.putShort(at + 2, 0x308)
                        data.putInt(at + 4, value)
                        edited++
                    }
                }
            }
            assertEquals(2, edited)
            assertEquals(expected, resourceTable(bytes).entries)
            val row = resourceTable(bytes).select(0x7f020000, 160, 35)
            val change = io.github.kniv001.apkworkbench.core.edit.Draft(
                io.github.kniv001.apkworkbench.core.edit.EditScope("probe", "test"), 1, 1,
                io.github.kniv001.apkworkbench.core.edit.Head(), TABLE_FILE, "test",
                "res/blue", "res/green", row.editKey()!!,
            )
            val modified = resourceTable(patchTable(bytes, listOf(change)))
            assertEquals("res/green", modified.select(row.id, 160, 35).value.text)
            assertEquals("res/blue", resourceTable(bytes).select(row.id, 160, 35).value.text)
            assertEquals(expected.filterNot { it == row }, modified.entries.filterNot { it.editKey() == row.editKey() })
        }
    }

    @Test fun truncatedAndMutatedInputIsEitherReadableOrAControlledFailure() {
        val random = java.util.Random(42)
        for (original in listOf(manifest, table)) repeat(180) {
            val bytes = original.clone()
            val at = random.nextInt(bytes.size)
            bytes[at] = random.nextInt(256).toByte()
            try {
                if (original === manifest) binaryXml(bytes).manifest() else resourceTable(bytes)
            } catch (_: DecodeFailure) {
                // No index, arithmetic or decoding exceptions may escape to the viewer.
            }
        }
    }

    @Test fun invalidChunkLengthPoolAndTruncatedXmlFailClosed() {
        for (bytes in listOf(manifest, table)) {
            val bad = bytes.clone()
            val child = Chunk(bytes).header
            bad.fill(0, child + 4, child + 8)
            assertThrows(DecodeFailure::class.java) {
                if (bytes === manifest) binaryXml(bad) else resourceTable(bad)
            }
            val pool = bytes.clone()
            pool.fill(127, child + 8, child + 12)
            assertThrows(DecodeFailure::class.java) {
                if (bytes === manifest) binaryXml(pool) else resourceTable(pool)
            }
        }
        assertThrows(DecodeFailure::class.java) { binaryXml(manifest.copyOf(80)) }
    }
}
