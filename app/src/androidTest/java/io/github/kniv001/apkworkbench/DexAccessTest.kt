package io.github.kniv001.apkworkbench

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.dex.DexReader
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.CRC32
import kotlin.concurrent.thread
import kotlin.random.Random
import org.junit.Assert.*

/** Opt-in. Recreate the mount between trials, never flush the system page cache. */
internal fun measureDexAccess(app: Context) {
    val log = File(app.cacheDir, "access-stats.txt")
    val file = File(app.cacheDir, "access-probe.apk")
    val project = Project("access", "apk:access")
    log.writeText("apk=${file.length()}\n")
    val vm = Runtime.getRuntime()
    fun heap() = (vm.totalMemory() - vm.freeMemory()) / 1024
    repeat(3) { trial ->
        vm.gc()
        val start = SystemClock.elapsedRealtimeNanos()
        val source = ApkSource.mount(project.sourceKey, { ApkHandle(file.inputStream(), "immutable") },
            app.cacheDir, project.id) { false }
        ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace.use { ws ->
            val code = ws.snapshot.entries.single { it.ref.path == "apk/classes2.dex" }
            val annotations = ws.snapshot.entries.single { it.ref.path == "apk/classes3.dex" }
            val mount = (SystemClock.elapsedRealtimeNanos() - start) / 1000
            log.appendText("trial=$trial mountUs=$mount archive=${source.stats().archiveBytes}\n")
            fun measure(stage: String, count: Int, action: (Int) -> Int) {
                val before = source.stats()
                val windows = ws.stats()
                var peak = heap()
                val initial = peak
                var peakPss = Debug.getPss()
                val startPss = peakPss
                val active = AtomicBoolean(true)
                val sampler = thread(name = "access-sample") {
                    while (active.get()) {
                        Thread.sleep(10)
                        peak = maxOf(peak, heap())
                        peakPss = maxOf(peakPss, Debug.getPss())
                    }
                }
                val times = LongArray(count)
                var hash = 1
                try {
                    repeat(count) { i ->
                        val at = SystemClock.elapsedRealtimeNanos()
                        hash = 31 * hash + action(i)
                        times[i] = SystemClock.elapsedRealtimeNanos() - at
                    }
                } finally {
                    active.set(false)
                    sampler.join()
                }
                val end = source.stats()
                val cache = ws.stats()
                times.sort()
                log.appendText("$stage n=$count us=${times.sum()/1000} median=${times[count/2]/1000} " +
                    "p95=${times[(count*95-1)/100]/1000} archive=${end.archiveBytes-before.archiveBytes} " +
                    "inflated=${end.inflatedBytes-before.inflatedBytes} window=${cache.bytesRead-windows.bytesRead} " +
                    "mapped=${end.mappedBytes-before.mappedBytes} reused=${end.reusedBytes-before.reusedBytes} " +
                    "maps=${end.mappings-before.mappings} fallback=${end.fallbacks-before.fallbacks} " +
                    "disk=${end.temporaryBytes} resident=${cache.resident} " +
                    "heapKiB=$initial/$peak pssKiB=$startPss/$peakPss hash=$hash\n")
            }
            fun first(entry: Entry): Int {
                val dex = DexReader(ws, entry)
                val rows = List(16) { dex.owner(it).descriptor }
                assertTrue(rows.any { it.endsWith("/Calculator;") })
                dex.verify()
                return rows.hashCode()
            }
            fun locate(index: Int): Int {
                val dex = DexReader(ws, code)
                val cls = dex.detail(index)
                val calc = cls.members.single { it.signature == "calc0(I)I" }
                val body = dex.body(calc)
                dex.verify()
                return 31 * cls.owner.descriptor.hashCode() + body.words.hashCode()
            }
            measure("first", 1) { first(code) }
            measure("other", 1) { first(annotations) }
            measure("target", 1) { locate(665) }
            val placed = source.stats()
            measure("repeat", 20) { locate(665) }
            assertEquals(placed, source.stats())
            val random = Random(713)
            val classes = List(96) { random.nextInt(1, 1337) }
            measure("random", classes.size) { locate(classes[it]) }
            // Distinct pages force genuine misses even with the 4 MiB workspace LRU.
            val offsets = (8..245).shuffled(random).take(96).mapIndexed { i, block ->
                if (i % 2 == 0 && code.size >= 64L * 1024 * 1024) block * 4 else block
            }
            if (trial == 0) log.appendText("blocks=${offsets.joinToString(",")}\n")
            fun alternate(i: Int): Int {
                val entry = if (i % 2 == 0) code else annotations
                val pos = offsets[i] * 65536L + 127
                return CRC32().apply { update(ws.window(entry.ref, pos, 4096).bytes) }.value.toInt()
            }
            measure("alternate", offsets.size, ::alternate)
            val warmed = source.stats()
            assertTrue(warmed.temporaryBytes <= DeflateCursor.MAX_PREFIX)
            measure("revisit", offsets.size, ::alternate)
            val replayed = source.stats()
            assertEquals(warmed.inflatedBytes, replayed.inflatedBytes)
            assertEquals(warmed.archiveBytes, replayed.archiveBytes)
            assertTrue(replayed.reusedBytes > warmed.reusedBytes)
            assertTrue(replayed.mappedBytes > warmed.mappedBytes || replayed.fallbacks > 0)
            measure("tail", 2) {
                val entry = if (it == 0) code else annotations
                val dex = DexReader(ws, entry)
                dex.checkMap().also { dex.verify() }
            }
            assertEquals(0L, source.stats().evictions)
            if (source.stats().inflatedBytes > 0) {
                assertEquals(code.size + annotations.size, source.stats().inflatedBytes)
            }
            ws.trim()
            assertEquals(0L, source.stats().temporaryBytes)
            assertEquals(0, ws.stats().resident)
            measure("rebuild", 1) { first(code) }
        }
        assertEquals(0L, source.stats().temporaryBytes)
    }
}
