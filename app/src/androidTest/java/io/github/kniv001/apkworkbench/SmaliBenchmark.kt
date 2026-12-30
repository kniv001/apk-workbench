package io.github.kniv001.apkworkbench

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.dex.DexReader
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.data.*
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*

/** Opt-in, on developer-owned D8 fixtures. Every measured invocation uses the actual UI data path. */
internal fun measureSmali(app: Context) = runBlocking {
    val log = File(app.cacheDir, "smali-stats.txt")
    val file = File(app.cacheDir, "access-probe.apk")
    val project = Project("measure", "apk:measure")
    log.writeText("apk=${file.length()}\n")
    fun source() = ApkSource.mount(project.sourceKey, { ApkHandle(file.inputStream(), "bench") },
        app.cacheDir, project.id) { false }
    val vm = Runtime.getRuntime()
    fun heap() = (vm.totalMemory() - vm.freeMemory()) / 1024
    fun now() = SystemClock.elapsedRealtimeNanos()
    class MemorySample {
        private val initial = heap()
        private var peak = initial
        private val startPss = Debug.getPss()
        private var pss = startPss
        private val active = AtomicBoolean(true)
        private val sampler = thread(name = "smali-sample") {
            while (active.get()) {
                Thread.sleep(10)
                peak = maxOf(peak, heap())
                pss = maxOf(pss, Debug.getPss())
            }
        }
        fun stop() {
            active.set(false)
            sampler.join()
        }
        override fun toString() = "heap=$initial/$peak pss=$startPss/$pss"
    }
    // Resolve locators before timing, then close that mount (including any inflated prefixes).
    val ids = ReadWorkspace.browse(project, source(), ApkSource.LIMITS).workspace.use { ws ->
        val entry = ws.snapshot.entries.single { it.ref.path == "apk/classes2.dex" }
        (1..1336).shuffled(Random(713)).take(97).map { owner ->
            val cls = DexReader(ws, entry).detail(owner)
            owner to cls.members.single { it.signature == "calc0(I)I" }.index
        }
    }
    val db = File.createTempFile("measure-", ".db", app.cacheDir)
    val tasksScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    try {
        repeat(3) { trial ->
            android.database.sqlite.SQLiteDatabase.deleteDatabase(db)
            vm.gc()
            val apk = source()
            ReadWorkspace.browse(project, apk, ApkSource.LIMITS).workspace.use { ws ->
                val entry = ws.snapshot.entries.single { it.ref.path == "apk/classes2.dex" }
                val input = SmaliInput(ws, entry)
                log.appendText("trial=$trial dex=${entry.size}\n")
                var store = SmaliStore(app, db)
                var tasks = SmaliTasks(store, tasksScope)
                suspend fun measure(stage: String, indexes: List<Pair<Int, Int>>, expected: Int, cache: Boolean = true): Int {
                    val before = apk.stats()
                    val windows = ws.stats()
                    val memory = MemorySample()
                    val times = LongArray(indexes.size)
                    var hash = 1
                    var hits = 0
                    var chars = 0
                    try {
                        for ((i, pair) in indexes.withIndex()) {
                            val start = now()
                            val result = tasks.open(input, pair.first, pair.second, cache)
                            times[i] = now() - start
                            assertEquals(cache, result.stored)
                            assertTrue(result.text.contains("mul-int/lit8") && result.text.contains("xor-int"))
                            if (result.hit) hits++
                            hash = 31 * hash + result.text.hashCode()
                            chars += result.text.length
                        }
                    } finally {
                        memory.stop()
                    }
                    times.sort()
                    val end = apk.stats()
                    val disk = listOf("", "-wal", "-shm").sumOf { File(db.path + it).length() }
                    log.appendText("$stage n=${times.size} hits=$hits us=${times.sum()/1000} median=${times[times.size/2]/1000} " +
                        "p95=${times[(times.size*95-1)/100]/1000} archive=${end.archiveBytes-before.archiveBytes} " +
                        "inflated=${end.inflatedBytes-before.inflatedBytes} window=${ws.stats().bytesRead-windows.bytesRead} " +
                        "$memory disk=$disk chars=$chars hash=$hash\n")
                    assertEquals(expected, hits)
                    if (hits == indexes.size) {
                        assertEquals(before.inflatedBytes, end.inflatedBytes)
                        assertEquals(before.archiveBytes, end.archiveBytes)
                        assertEquals(windows.bytesRead, ws.stats().bytesRead)
                    }
                    return hash
                }
                fun reopen() {
                    store.close()
                    ws.trim()
                    store = SmaliStore(app, db)
                    tasks = SmaliTasks(store, tasksScope)
                }
                try {
                    val one = listOf(ids.first())
                    val same = List(20) { ids.first() }
                    val jumps = ids.drop(1)
                    val first = measure("first", one, 0)
                    val repeated = measure("repeat", same, 20)
                    assertEquals(repeated, measure("uncachedRepeat", same, 0, false))
                    val cold = measure("random", jumps, 0)
                    assertEquals(cold, measure("uncachedRandom", jumps, 0, false))
                    reopen()
                    assertEquals(first, measure("reopen", one, 1))
                    assertEquals(cold, measure("revisit", jumps, 96))
                    if (trial == 2) {
                        tasks.start(input)
                        suspend fun reached(n: Int) = withTimeout(60000) {
                            tasks.state.first { it.progress.next >= n || !it.busy }.also {
                                assertTrue(it.toString(), it.progress.next >= n)
                            }
                        }
                        reached(10)
                        val t = now()
                        tasks.pause()
                        val pause = withTimeout(15000) { tasks.state.first { it.phase == WorkPhase.PAUSED } }
                        val pauseTime = (now() - t) / 1000
                        val point = pause.progress
                        delay(350)
                        assertEquals(point, tasks.state.value.progress)
                        assertEquals(point, tasks.previous(input))
                        reopen()
                        assertEquals(point, tasks.previous(input))
                        tasks.start(input)
                        val at = reached(point.next + 8)
                        log.appendText("paused=${point.next} restored=${at.progress.next} total=${at.total} pauseUs=$pauseTime\n")
                        if (entry.size > 16L * 1024 * 1024) {
                            val sample = MemorySample()
                            val start = now()
                            val result = try {
                                withTimeout(210000) { tasks.state.first { !it.busy } }
                            } finally {
                                sample.stop()
                            }
                            val elapsed = (now() - start) / 1000000
                            store.readableDatabase.rawQuery("SELECT count(*),sum(length(payload)) FROM sections", null).use {
                                assertTrue(it.moveToFirst())
                                assertTrue(it.getInt(0) in 1..8192)
                                assertTrue(it.getLong(1) in 1..32L * 1024 * 1024)
                                log.appendText("workerFrom=${at.progress.next} ms=$elapsed $sample rows=${it.getInt(0)} packed=${it.getLong(1)}\n")
                            }
                            assertEquals(WorkPhase.DONE, result.phase)
                            assertEquals(result.total, result.progress.next)
                            assertEquals(0, result.progress.skipped)
                            assertNull(tasks.previous(input))
                            log.appendText("completed=${result.total} skipped=${result.progress.skipped}\n")
                            assertEquals(cold, measure("afterWorker", jumps, 96))
                        } else {
                            tasks.pause()
                            withTimeout(15000) { tasks.state.first { !it.busy } }
                            tasks.clearProgress(input)
                            assertNull(tasks.previous(input))
                        }
                    }
                } finally {
                    tasks.pause()
                    withTimeout(10000) { tasks.state.first { !it.busy } }
                    store.close()
                }
            }
        }
    } finally {
        tasksScope.cancel()
        android.database.sqlite.SQLiteDatabase.deleteDatabase(db)
    }
}
