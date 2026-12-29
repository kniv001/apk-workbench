package io.github.kniv001.apkworkbench.features

import io.github.kniv001.apkworkbench.core.workspace.ObjectRef
import io.github.kniv001.apkworkbench.core.workspace.ReadSlice
import io.github.kniv001.apkworkbench.core.workspace.SnapshotId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FileOpeningTest {
    private fun route(
        name: String, bytes: ByteArray = "text".toByteArray(), total: Long = bytes.size.toLong(),
    ): Viewer? {
        val ref = ObjectRef(SnapshotId("project", "source", "version"), name)
        return FileOpening.defaultViewer(ReadSlice(ref, 0L, bytes, total))
    }

    @Test fun knownTextAndEmptyFilesUseText() {
        for (path in listOf("hello.TXT", "notes/a.json", "README.md", "地点.csv", "src/test.kt")) {
            assertEquals(Viewer.TEXT, route(path, "山海图集🌏".toByteArray()))
            assertEquals(Viewer.TEXT, route(path, byteArrayOf()))
        }
    }

    @Test fun unsupportedEvenWhenPrintableNeedsAnExplicitChoice() {
        for (path in listOf("preview.bin", "classes.dex", "resources.arsc", "lib.so", "app.apk", "unknown", "a.zzz")) {
            assertNull(route(path))
            assertNull(route(path, byteArrayOf(0, 1, -1)))
        }
    }

    @Test fun mismatchedTextExtensionDoesNotSilentlyOpenHex() {
        assertNull(route("fake.txt", byteArrayOf(65, 0, 66)))
        assertNull(route("bad.json", byteArrayOf(-1, -2)))
        assertNull(route("manifest.xml", byteArrayOf(3, 0, 8)))
    }

    @Test fun splitUtf8CharacterIsValidOnlyAtAnIntermediatePageBoundary() {
        val prefix = "ab山".toByteArray().copyOf(4)
        assertEquals(Viewer.TEXT, route("a.txt", prefix, 5L))
        assertNull(route("a.txt", prefix))
    }
}
