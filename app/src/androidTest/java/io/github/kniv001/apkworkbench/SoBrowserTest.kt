package io.github.kniv001.apkworkbench

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.ai.DemoModel
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.elf.*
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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.*

@RunWith(AndroidJUnit4::class)
class SoBrowserTest {
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val assets get() = InstrumentationRegistry.getInstrumentation().context.assets

    @Test fun apkWithTwoAbisAndTruncatedLibraryKeepsIndependentSourcesAndBoundedReads() {
        val file = File.createTempFile("so-probe-", ".apk", app.cacheDir)
        try {
            val small = assets.open("palette32.elf").use { it.readBytes() }
            val raw = assets.open("palette64.elf").use { it.readBytes() }
            // Relocate the section table to EOF. Opening the summary must never seek there.
            val table = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getLong(40).toInt()
            val large = ByteArray(5 * 1024 * 1024)
            java.util.Random(9).nextBytes(large)
            raw.copyInto(large)
            val tail = large.size - (raw.size - table)
            raw.copyInto(large, tail, table)
            ByteBuffer.wrap(large).order(ByteOrder.LITTLE_ENDIAN).putLong(40, tail.toLong())
            ZipOutputStream(file.outputStream()).use { out ->
                fun add(name: String, bytes: ByteArray, stored: Boolean = false) {
                    val item = ZipEntry(name)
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
                add("lib/armeabi-v7a/libpalette.so", small, stored = true)
                add("lib/arm64-v8a/libpalette.so", large)
                add("assets/truncated.so", raw.copyOf(60))
                add("assets/unknown.so", byteArrayOf(0, 1, 2))
            }
            val project = Project("fixture", "apk:native")
            val apk = ApkSource.mount(project.sourceKey, { ApkHandle(file.inputStream(), "own") },
                app.cacheDir, project.id) { false }
            ReadWorkspace.browse(project, apk, ApkSource.LIMITS).workspace.use { ws ->
                val index = ProjectIndex(ws.snapshot)
                assertEquals(0L, ws.stats().bytesRead)
                val big = ws.snapshot.entries.single { it.ref.path.contains("arm64-v8a") }
                if (!BuildConfig.SO_BROWSER) {
                    assertTrue(index.soFiles.isEmpty())
                    assertNull(FileOpening.defaultViewer(ws.read(big.ref)))
                    assertTrue(elfMagic(ws.read(big.ref).bytes))
                    return@use
                }
                assertEquals(4, index.soFiles.size)
                val begin = System.nanoTime()
                val info = ElfReader(ws, big).summary()
                val cold = System.nanoTime()
                assertEquals(64, info.bits)
                assertNull(info.mismatchedAbi(big.ref.path))
                assertEquals(listOf("libm.so", "libc.so"), info.names!!.needed)
                val initial = ws.stats()
                val first = apk.stats()
                assertEquals(BLOCK_BYTES.toLong(), initial.bytesRead)
                assertTrue(first.inflatedBytes <= BLOCK_BYTES)
                assertEquals(info, ElfReader(ws, big).summary())
                val warm = System.nanoTime()
                assertEquals(initial.bytesRead, ws.stats().bytesRead)
                assertEquals(2, ElfReader(ws, big).exports().names.size)
                Log.i("AW.Elf", "size=${big.size} header=${initial.bytesRead} inflated=${first.inflatedBytes} " +
                    "coldUs=${(cold - begin) / 1000} repeatUs=${(warm - cold) / 1000} exports=${ws.stats().bytesRead} " +
                    "resident=${ws.stats().resident} inflatedAfter=${apk.stats().inflatedBytes}")
                assertTrue(ws.stats().bytesRead <= 2 * BLOCK_BYTES)
                assertEquals(Viewer.SO, FileOpening.defaultViewer(ws.read(big.ref)))
                val arm = index.soFiles.first { "armeabi" in it.ref.path }
                val ref = index.file(arm.ref.path)
                val chosen = ProjectIndex(ws.snapshot, listOf(ref))
                val answer = runBlocking {
                    DemoModel(true).inWorkspace("这个 SO 依赖哪些库", chosen, ws) { false }.toList().joinToString("")
                }
                assertTrue("ELF32" in answer && "libm.so" in answer && "arm64" !in answer)
                assertEquals(listOf(ref), chosen.evidence)
                val bad = index.soFiles.single { "truncated" in it.ref.path }
                assertThrows(ElfFailure::class.java) { ElfReader(ws, bad) }
                assertEquals(60, ws.read(bad.ref).bytes.size)
                assertNull(FileOpening.defaultViewer(ws.read(index.soFiles.single { "unknown" in it.ref.path }.ref)))
            }
        } finally {
            file.delete()
        }
    }
}
