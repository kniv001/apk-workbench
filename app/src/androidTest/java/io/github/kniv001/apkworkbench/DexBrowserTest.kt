package io.github.kniv001.apkworkbench

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.ai.DemoModel
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.dex.*
import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.features.FileOpening
import io.github.kniv001.apkworkbench.features.Viewer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.*

@RunWith(AndroidJUnit4::class)
class DexBrowserTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val data get() = InstrumentationRegistry.getInstrumentation().context.assets
        .open("browse-probe.dex").use { it.readBytes() }

    private fun open(file: File): ReadWorkspace {
        val project = Project("fixture", "apk:demo")
        val source = ApkSource.mount(project.sourceKey, { ApkHandle(file.inputStream(), "own") },
            app.cacheDir, project.id) { false }
        return ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace
    }

    @Test fun multidexStoredAndDeflatedEntriesRetainTheirOwnFileIdentity() {
        val file = File.createTempFile("dex-probe-", ".apk", app.cacheDir)
        val raw = data
        try {
            ZipOutputStream(file.outputStream()).use { out ->
                fun add(path: String, bytes: ByteArray, stored: Boolean = false) {
                    val item = ZipEntry(path)
                    if (stored) {
                        item.method = ZipEntry.STORED
                        item.size = bytes.size.toLong()
                        item.crc = CRC32().apply { update(bytes) }.value
                    }
                    out.putNextEntry(item)
                    out.write(bytes)
                    out.closeEntry()
                }
                add("AndroidManifest.xml", byteArrayOf(1))
                add("classes.dex", raw, true)
                add("classes2.dex", raw)
                add("classes3.dex", raw.copyOf(120))
            }
            val initial = file.readBytes()
            open(file).use { ws ->
                val index = ProjectIndex(ws.snapshot)
                assertEquals(if (BuildConfig.DEX_BROWSER) 3 else 0, index.dexFiles.size)
                assertEquals(0L, ws.stats().bytesRead)
                val entry = ws.snapshot.entries.single { it.ref.path == "apk/classes.dex" }
                val mode = FileOpening.defaultViewer(ws.read(entry.ref))
                if (!BuildConfig.DEX_BROWSER) {
                    assertNull(mode)
                    assertTrue(ws.read(entry.ref).bytes.contentEquals(raw))
                    return@use
                }
                assertEquals(Viewer.DEX, mode)
                val links = (1..2).map { n ->
                    val path = if (n == 1) "apk/classes.dex" else "apk/classes2.dex"
                    val fileEntry = index.dexFiles.single { it.ref.path == path }
                    assertEquals("dev.probe.Palette", DexReader(ws, fileEntry).detail(0).owner.name)
                    val link = index.file(path).copy(dexClass = 0)
                    val selected = ProjectIndex(ws.snapshot, listOf(link))
                    val answer = runBlocking { DemoModel(true).inWorkspace("methods", selected, ws) { false }.toList().joinToString("") }
                    assertTrue("tone(I)I" in answer && "tone(Ljava/lang/String;)Ljava/lang/String;" in answer)
                    assertTrue(path in answer && "classes3.dex" !in answer)
                    assertEquals(listOf(link), selected.evidence)
                    link
                }
                assertNotEquals(links[0].key, links[1].key)
                assertFalse(index.accepts(links.first().copy(revision = "stale")))
                val bad = index.dexFiles.single { it.ref.path == "apk/classes3.dex" }
                assertThrows(DexFailure::class.java) { DexReader(ws, bad) }
                assertEquals(120, ws.read(bad.ref).bytes.size)
                assertEquals("dev.probe.Palette", DexReader(ws, entry).owner(0).name)
            }
            assertArrayEquals(initial, file.readBytes())
        } finally {
            file.delete()
        }
    }

    @Test fun largeDexInOurOwnInstalledPackageUsesBoundedWindows() {
        if (!BuildConfig.DEX_BROWSER) return
        open(File(app.applicationInfo.sourceDir)).use { ws ->
            val dex = ProjectIndex(ws.snapshot).dexFiles.maxBy { it.size }
            val begin = System.nanoTime()
            val reader = DexReader(ws, dex)
            val header = ws.stats()
            val src = ws.indexedSource as ApkSource
            val initial = src.stats()
            val first = reader.owner(0)
            repeat(minOf(96, reader.header.classes)) { reader.owner(it) }
            reader.verify()
            val page = ws.stats()
            val afterPage = src.stats()
            reader.detail(first.index)
            val finish = ws.stats()
            Log.i("AW.Dex", "size=${dex.size} classes=${reader.header.classes} header=${header.bytesRead} " +
                "page=${page.bytesRead} detail=${finish.bytesRead} resident=${finish.resident} " +
                "ms=${(System.nanoTime() - begin) / 1000000} headerInflated=${initial.inflatedBytes} " +
                "pageInflated=${afterPage.inflatedBytes} apk=${src.stats()}")
            assertEquals(BLOCK_BYTES.toLong(), header.bytesRead)
            assertTrue(initial.inflatedBytes <= BLOCK_BYTES)
            assertTrue(reader.checkMap() >= 2)
            assertTrue(page.bytesRead < dex.size)
            assertTrue(finish.resident <= 4 * 1024 * 1024)
        }
    }
}
