package io.github.kniv001.apkworkbench

import android.os.Debug
import android.os.SystemClock
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

@RunWith(AndroidJUnit4::class)
class ApkImportTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun generate(file: File, large: Boolean) {
        val manifest = ZipFile(context.applicationInfo.sourceDir).use { zip ->
            zip.getInputStream(zip.getEntry("AndroidManifest.xml")).use { it.readBytes() }
        }
        ZipOutputStream(file.outputStream().buffered()).use { zip ->
            fun put(name: String, bytes: ByteArray, copies: Int = 1, stored: Boolean = false) {
                val entry = ZipEntry(name)
                if (stored) {
                    entry.method = ZipEntry.STORED
                    entry.size = bytes.size.toLong() * copies
                    entry.crc = CRC32().apply { repeat(copies) { update(bytes) } }.value
                }
                zip.putNextEntry(entry)
                repeat(copies) { zip.write(bytes) }
                zip.closeEntry()
            }
            put("AndroidManifest.xml", manifest)
            put("assets/palette.json", """{"ocean":"blue"}""".toByteArray())
            put("assets/readme.txt", "hello".toByteArray(), stored = true)
            put("assets/unknown", byteArrayOf(0, 1, 2), stored = true)
            if (large) {
                val block = ByteArray(65536) { it.toByte() }
                put("assets/raw.bin", block, 256, stored = true)
                put("assets/packed.bin", block, 512)
                repeat(3072) { put("assets/notes/$it.txt", "line $it".toByteArray()) }
            }
        }
    }

    @Test fun compareFirstMountReopenRangesAndCancellation() {
        for (large in listOf(false, true)) {
            val root = File(context.cacheDir, "apk-test-${UUID.randomUUID()}")
            check(root.mkdir())
            val file = File(root, "owned.apk")
            try {
                generate(file, large)
                val project = Project("fixture", "apk:owned")
                val opener = { ApkHandle(file.inputStream(), file.lastModified().toString()) }
                var revision: String? = null
                repeat(2) { pass ->
                    val running = AtomicBoolean(true)
                    val initial = Debug.getPss()
                    var peak = initial
                    val sampler = thread {
                        while (running.get()) {
                            peak = maxOf(peak, Debug.getPss())
                            Thread.sleep(30)
                        }
                    }
                    try {
                        val start = SystemClock.elapsedRealtimeNanos()
                        val source = ApkSource.mount(project.sourceKey, opener, root, project.id) { false }
                        val opened = ReadWorkspace.browse(project, source, ApkSource.LIMITS)
                        opened.workspace.use { ws ->
                            val index = ProjectIndex(ws.snapshot)
                            val ms = (SystemClock.elapsedRealtimeNanos() - start) / 1000000.0
                            val first = source.stats()
                            assertNull(opened.firstPage)
                            assertEquals(0L, first.inflatedBytes)
                            assertTrue(first.archiveBytes < file.length())
                            assertEquals(if (large) 3078 else 4, index.count)
                            if (revision == null) revision = ws.snapshot.id.revision
                            assertEquals(revision, ws.snapshot.id.revision)
                            fun ref(name: String) = index.related(index.file("apk/assets/$name")).single().ref
                            assertEquals("hello", ws.read(ref("readme.txt")).bytes.decodeToString())
                            assertEquals("""{"ocean":"blue"}""", ws.read(ref("palette.json")).bytes.decodeToString())
                            val preview = source.stats()
                            if (large) {
                                val raw = ref("raw.bin")
                                assertEquals(27, ws.read(raw, 15000091, 1).bytes.single().toInt() and 255)
                                val packed = ref("packed.bin")
                                assertEquals(7, ws.read(packed, 1048583, 1).bytes.single().toInt() and 255)
                                val loaded = source.stats()
                                assertEquals(1114112L, loaded.temporaryBytes)
                                ws.read(packed, 4096, 40)
                                assertEquals(loaded.inflatedBytes, source.stats().inflatedBytes)
                                val cancelled = assertThrows(WorkspaceException::class.java) {
                                    ws.read(packed, 28000000, 1) { source.stats().temporaryBytes > 2097152 }
                                }
                                assertEquals(Problem.CANCELLED, cancelled.problem)
                                assertEquals(0L, source.stats().temporaryBytes)
                                assertEquals("hello", ws.read(ref("readme.txt")).bytes.decodeToString())
                            }
                            running.set(false)
                            sampler.join()
                            peak = maxOf(peak, Debug.getPss())
                            Log.i("AW.ApkTest", "large=$large pass=$pass size=${file.length()} ms=$ms count=${index.count} " +
                                "index=${first.archiveBytes} preview=$preview total=${source.stats()} pssKiB=$initial..$peak")
                        }
                        assertEquals(0L, source.stats().temporaryBytes)
                        assertEquals(listOf(file), root.listFiles()!!.toList())
                    } finally {
                        running.set(false)
                        sampler.join()
                    }
                }
            } finally {
                file.delete()
                root.delete()
            }
        }
    }
}
