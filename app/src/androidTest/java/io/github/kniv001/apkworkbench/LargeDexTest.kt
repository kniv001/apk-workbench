package io.github.kniv001.apkworkbench

import android.os.Debug
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.dex.DexReader
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.data.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile
import kotlin.concurrent.thread

/** The default run uses the small built-in fixture. Large generated APKs stay out of version control. */
@RunWith(AndroidJUnit4::class)
class LargeDexTest {
    @Volatile private var pressure: List<ByteArray> = emptyList()

    @Test fun readEditAndReopen() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val mode = InstrumentationRegistry.getArguments().getString("dexProbe")
        if (mode == "smali") return measureSmali(app)
        if (mode == "access") return measureDexAccess(app)
        val probe = mode != null
        val file = if (probe) File(app.cacheDir, "dex-probe.apk")
            else File.createTempFile("small-", ".apk", app.cacheDir).also { sample ->
                instrumentation.context.assets.open("method-probe.apk").use { src ->
                    sample.outputStream().use { src.copyTo(it) }
                }
            }
        val log = File(app.cacheDir, "dex-stats.txt")
        val args = InstrumentationRegistry.getArguments()
        val prefix = if (probe) args.getString("dexProfile") ?: "large" else "method"
        require(prefix in setOf("large", "code", "annotations", "method"))
        val heldMiB = args.getString("dexHoldMiB")?.toInt() ?: 0
        require(heldMiB in 0..128 && heldMiB <= Runtime.getRuntime().maxMemory() / (1024 * 1024) - 48)
        val project = Project("dex-" + UUID.randomUUID(), "apk:large-test")
        val key = methodKey("Ldev/kniv001/workbench/${prefix}probe/Calculator;", "score(I)I")
        val db = EditDatabase(app, "${project.id}.db")
        val apk = ApkSource.mount(project.sourceKey, { ApkHandle(file.inputStream(), "test") },
            app.cacheDir, project.id) { false }
        val runtime = Runtime.getRuntime()
        fun heap() = (runtime.totalMemory() - runtime.freeMemory()) / 1024
        try {
            // Private to this instrumented process. Touch every page and retain the blocks until teardown.
            if (heldMiB > 0) {
                pressure = List(heldMiB) { ByteArray(1024 * 1024).apply { fill(1) } }
                runtime.gc()
            }
            ReadWorkspace.browse(project, apk, ApkSource.LIMITS).workspace.use { ws ->
                val entry = ws.snapshot.entries.single { it.ref.path == "apk/classes2.dex" }
                val editor = Editing(ws, db)
                if (probe) log.writeText("apk=${file.length()} dex=${entry.size} profile=$prefix heldMiB=$heldMiB limitKiB=${runtime.maxMemory()/1024}\n")
                fun <T> measure(stage: String, run: () -> T): T {
                    if (!probe) return run()
                    val start = apk.stats()
                    val windows = ws.stats()
                    val meter = MethodMeter()
                    val used = heap()
                    var peak = used
                    val pss = Debug.getPss()
                    var maxPss = pss
                    val active = AtomicBoolean(true)
                    val sample = thread(name = "dex-memory-sample") {
                        while (active.get()) {
                            peak = maxOf(peak, heap())
                            maxPss = maxOf(maxPss, Debug.getPss())
                            Thread.sleep(15)
                        }
                    }
                    MethodMeter.current.set(meter)
                    val time = SystemClock.elapsedRealtimeNanos()
                    try {
                        return run()
                    } finally {
                        val ms = (SystemClock.elapsedRealtimeNanos() - time) / 1_000_000
                        MethodMeter.current.remove()
                        active.set(false)
                        sample.join()
                        val end = apk.stats()
                        log.appendText("$stage ms=$ms archive=${end.archiveBytes-start.archiveBytes} " +
                            "inflated=${end.inflatedBytes-start.inflatedBytes} window=${ws.stats().bytesRead-windows.bytesRead} " +
                            "dexRead=${meter.input} index=${meter.pages} decoded=${meter.decoded} written=${meter.written} " +
                            "heapKiB=$used/${maxOf(peak, heap())} pssKiB=$pss/${maxOf(maxPss, Debug.getPss())}\n")
                    }
                }
                fun browse() = DexReader(ws, entry).run {
                    val owners = List(minOf(16, header.classes)) { owner(it).descriptor }
                    assertTrue(owners.any { it.endsWith("/Calculator;") })
                    header.classes
                }
                val count = measure("browse") { browse() }
                assertEquals(count, measure("warm") { browse() })
                if (probe) log.appendText("classes=$count\n")
                fun open() = editor.resources.inspect(editor.load(), entry.ref.path, key).draft
                if (mode == "reject") {
                    val problem = assertThrows(EditFailure::class.java) { measure("denied") { open() } }
                    assertTrue(problem.issue == EditIssue.METHOD || problem.issue == EditIssue.SIZE)
                    assertTrue(editor.load().versions.isEmpty())
                    return@use
                }
                val original = measure("open") { open() }
                assertTrue(original.text.contains("add-int/lit8"))
                val text = ".locals 1\nmul-int/lit8 v0, p0, 3\nadd-int/lit8 v0, v0, 1\nreturn v0"
                val draft = measure("draft") { editor.checkpoint(original, text).drafts.single() }
                val review = measure("preflight") { editor.preflight(draft) }
                measure("commit") { editor.commit(review) }
                val book = editor.load()
                val result = measure("candidate") { editor.candidate(book.head, db.candidates) }
                val candidate = db.candidates.resolve(book.scope.binding + ".apk")
                assertEquals(listOf("classes2.dex"), result.changed)
                val verified = measure("reopen") { verifyCandidate(file, candidate, book.compiled) }
                assertEquals(result, verified)
                ZipFile(candidate).use { archive ->
                    ZipFile(file).use { src ->
                        assertArrayEquals(src.part("classes.dex"), archive.part("classes.dex"))
                    }
                }
                if (probe) {
                    log.appendText("checked=${result.checked} size=${result.bytes} sha256=${result.sha256}\n")
                    candidate.copyTo(File(app.cacheDir, "dex-result.apk"), overwrite = true)
                }
                if (mode == "sign") {
                    // Only the generated, unsigned fixture. No production keys or existing projects.
                    val signer = ProjectSigner(app, project.id)
                    try {
                        val exporter = ApkExport(editor, db.candidates, signer)
                        val approval = exporter.review(book, result)
                        assertEquals("dev.kniv001.workbench.${prefix}probe", approval.packageName)
                        val signed = File(app.cacheDir, "dex-signed.apk")
                        signer.sign(file, File(app.cacheDir, "dex-original.apk"), approval.certificate)
                        val receipt = measure("export") {
                            exporter.export(approval) { fileName ->
                                object : ExportDocument {
                                    override val name = fileName
                                    override fun write() = signed.outputStream()
                                    override fun read() = signed.inputStream()
                                    override fun discard() { signed.delete() }
                                }
                            }
                        }
                        assertEquals(receipt.signed, verifyCandidate(file, signed, book.compiled, signed = true))
                        verifySignature(signed, approval.certificate)
                    } finally {
                        signer.forget()
                    }
                }
                editor.move(book.head, false)
                assertTrue(editor.load().compiled.isEmpty())
                editor.move(editor.load().head, true)
                assertEquals(text, editor.load().compiled.single().text)
            }
        } finally {
            pressure = emptyList()
            db.forget(project.id)
            db.close()
            app.deleteDatabase("${project.id}.db")
            if (!probe) file.delete()
        }
    }
}
