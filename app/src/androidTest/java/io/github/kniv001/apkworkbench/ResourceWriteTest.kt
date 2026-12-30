package io.github.kniv001.apkworkbench

import android.os.Build
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.resources.*
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.data.*
import io.github.kniv001.apkworkbench.features.*
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
class ResourceWriteTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application
    private val shell get() = InstrumentationRegistry.getArguments().getString("resourceSample") == "owned"
    private val first get() = if (shell) "apk/res/SN.xml" else "apk/res/layout/first.xml"
    private val second get() = if (shell) "apk/res/eG.xml" else "apk/res/layout/second.xml"

    private fun open(apk: File, project: Project): ReadWorkspace {
        val source = ApkSource.mount(project.sourceKey, { ApkHandle(apk.inputStream(), "test") },
            app.cacheDir, project.id) { false }
        return ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace
    }

    private fun sample(run: (File, ReadWorkspace, EditDatabase) -> Unit) {
        val dir = app.cacheDir
        val source = if (shell) File(dir, "owned-shell-7.apk") else File.createTempFile("edit-", ".apk", dir)
        if (!shell) InstrumentationRegistry.getInstrumentation().context.assets.open("edit-probe.apk").use { input ->
            source.outputStream().use { input.copyTo(it) }
        }
        val original = digest(source.readBytes())
        val name = "resource-" + UUID.randomUUID() + ".db"
        try {
            EditDatabase(app, name).use { db ->
                val project = Project("edits", "apk:fixture")
                try { open(source, project).use { run(source, it, db) } } finally { db.forget(project.id) }
            }
            assertEquals(original, digest(source.readBytes()))
        } finally {
            app.deleteDatabase(name)
            if (!shell) source.delete()
        }
    }

    private fun checkLayouts(file: File, expected: List<String>) {
        val values = mutableListOf<String>()
        val id = if (shell) 0x7f030007 else 0x7f040000
        open(file, Project("fresh", "apk:independent")).use { ws ->
            for (path in listOf(first, second)) {
                val doc = ResourceReader(ws) { false }.open(ws.snapshot.entries.single { it.ref.path == path })
                doc.xml!!.walk { node ->
                    if (node.attr("layout_height")?.reference == id) {
                        for (name in listOf("layout_width", "layout_height")) {
                            val raw = node.attr(name)!!
                            values.add((raw.reference?.let { doc.table.select(it, 320, 35).value } ?: raw).editText())
                        }
                    }
                }
            }
        }
        assertEquals(expected, values)
        Log.i("AW.Verified", "layout values=$values")
    }

    @Test fun signCandidateAndRejectDifferentCertificate() = sample { source, ws, db ->
        val editor = Editing(ws, db)
        val row = ResourceReader(ws) { false }.open(ws.snapshot.entries.first { it.ref.path == first })
            .table.entries.single { it.key == "dimen/notification_action_icon_size" }
        val draft = editor.resources.inspect(editor.load(), TABLE_FILE, row.editKey()!!).draft
        editor.commit(editor.preflight(editor.checkpoint(draft, "28dp").drafts.last()))
        val book = editor.load()
        val signing = ProjectSigner(app, book.scope.project)
        val temp = File.createTempFile("signed-", ".apk", app.cacheDir)
        try {
            val fingerprint = signing.certificate()
            assertEquals(fingerprint, ProjectSigner(app, book.scope.project).certificate())
            val verified = editor.candidate(book.head, db.candidates)
            val delivery = ApkExport(editor, db.candidates, signing)
            val review = delivery.review(book, verified)
            assertEquals(fingerprint, review.certificate)
            val input = db.candidates.resolve(book.scope.binding + ".apk")
            signing.sign(input, temp, fingerprint)
            verifySignature(temp, fingerprint)
            verifyCandidate(source, temp, book.compiled, signed = true)
            checkLayouts(temp, List(4) { "28dp" })
            assertEquals(EditIssue.CERTIFICATE, assertThrows(EditFailure::class.java) {
                verifySignature(temp, "0".repeat(64))
            }.issue)
            assertEquals(EditIssue.CERTIFICATE, assertThrows(EditFailure::class.java) {
                delivery.export(review.copy(certificate = "0".repeat(64))) { error("Unexpected write") }
            }.issue)
            java.io.RandomAccessFile(temp, "rw").use {
                it.seek(12)
                val changed = it.read() xor 1
                it.seek(12)
                it.write(changed)
            }
            assertThrows(EditFailure::class.java) { verifySignature(temp, fingerprint) }
            val original = input.readBytes()
            input.writeBytes(original.clone().apply { this[7] = (this[7].toInt() xor 1).toByte() })
            assertEquals(EditIssue.CANDIDATE, assertThrows(EditFailure::class.java) {
                delivery.export(review) { error("Changed cache must not be exported") }
            }.issue)
            input.writeBytes(original)
            val moved = editor.move(book.head, false)
            editor.move(moved.head, true)
            assertEquals(EditIssue.STALE, assertThrows(EditFailure::class.java) {
                delivery.export(review) { error("Approval must expire after undo/redo") }
            }.issue)
        } finally {
            signing.forget()
            temp.delete()
        }
    }

    @Test fun editOneOrFourAndCheckUnselectedFiles() = sample { source, ws, db ->
        val editor = Editing(ws, db)
        val doc = ResourceReader(ws) { false }.open(ws.snapshot.entries.first { it.ref.path == first })
        val row = doc.table.entries.single { it.key == "dimen/notification_action_icon_size" }
        val width = doc.xml!!.attributesByKey().values.single {
            it.name == "layout_width" && it.value.reference == row.id
        }
        val local = editor.resources.inspect(editor.load(), first, width.editKey(doc.table)!!)
        val shared = editor.resources.inspect(editor.load(), TABLE_FILE, row.editKey()!!)
        assertEquals(4, shared.references.size)
        assertEquals("32dp", shared.draft.text)
        val a = editor.checkpoint(local.draft, "28dp").drafts.last()
        val ticket = editor.preflight(a)
        val b = editor.checkpoint(shared.draft, "28dp").drafts.last()
        val committed = editor.commit(editor.preflight(b))
        assertEquals(EditIssue.STALE, assertThrows(EditFailure::class.java) { editor.commit(ticket) }.issue)
        fun verify(label: String, path: String): File {
            val book = editor.load()
            val start = System.nanoTime()
            val report = editor.candidate(book.head, db.candidates)
            val cached = db.candidates.resolve(book.scope.binding + ".apk")
            Log.i("AW.Verified", "$label ${(System.nanoTime() - start) / 1000000} ms $report")
            assertEquals(listOf(path.removePrefix("apk/")), report.changed)
            assertEquals(report.sha256, digest(cached.readBytes()))
            if (shell) cached.copyTo(File(app.cacheDir, "verified-$label.apk"), overwrite = true)
            return cached
        }
        val four = verify("shared", TABLE_FILE)
        checkLayouts(four, List(4) { "28dp" })
        val restored = editor.move(editor.load().head, false)
        assertEquals("32dp", editor.resources.inspect(restored, TABLE_FILE, row.editKey()!!).draft.text)
        assertEquals(committed, editor.commit(committed.review))
        val forked = editor.fork(a, restored.head).drafts.last()
        editor.commit(editor.preflight(forked))
        val one = verify("local", first)
        checkLayouts(one, listOf("28dp", "32dp", "32dp", "32dp"))
        assertEquals(3, editor.resources.inspect(editor.load(), TABLE_FILE, row.editKey()!!).references.size)
        checkLayouts(source, List(4) { "32dp" })
        if (!shell) {
            val base = editor.move(editor.load().head, false)
            val image = doc.table.select(0x7f010000, 160, 35)
            val info = editor.resources.inspect(base, TABLE_FILE, image.editKey()!!)
            val swap = editor.checkpoint(info.draft, "res/green").drafts.last()
            editor.commit(editor.preflight(swap))
            val icon = verify("image", TABLE_FILE)
            open(icon, Project("new", "apk:icon")).use { reader ->
                val parsed = ResourceReader(reader) { false }.open(reader.snapshot.entries.single { it.ref.path == TABLE_FILE })
                fun pixel(id: Int, dpi: Int) = ResourceReader(reader) { false }.trace(parsed, id, dpi, Build.VERSION.SDK_INT)
                    .images.single().bitmap()!!.getPixel(4, 4)
                assertEquals(0xff18a478.toInt(), pixel(0x7f010000, 160))
                assertEquals(0xff2686de.toInt(), pixel(0x7f020000, 160))
                assertEquals(0xff18a478.toInt(), pixel(0x7f010000, 320))
            }
        }
    }

    private fun await(matcher: SemanticsMatcher) {
        compose.waitUntil(16000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun tap(tag: String) {
        await(hasTestTag(tag) and isEnabled())
        compose.onNodeWithTag(tag).performClick()
    }

    @Test fun longPressLocalWidthLeaveAsDraftThenSaveAndUndo() = sample { _, ws, db ->
        val entry = ws.snapshot.entries.single { it.ref.path == first }
        val doc = ResourceReader(ws) { false }.open(entry)
        val row = doc.table.entries.single { it.key == "dimen/notification_action_icon_size" }
        val attr = doc.xml!!.attributesByKey().values.single { it.name == "layout_width" && it.value.reference == row.id }
        val tag = "xml:" + attr.editKey(doc.table)
        withPane(ws, db, entry) {
            await(hasTestTag("xmlTree"))
            compose.onNodeWithTag("xmlTree").performScrollToNode(hasTestTag(tag))
            compose.onNodeWithTag(tag).performTouchInput { longClick() }
            await(hasTestTag("fileContent"))
            compose.onNodeWithTag("fileContent").performTextReplacement("28dp")
            tap("editBack")
            tap("patchMenu")
            tap("resourceInbox")
            tap("draft:1")
            await(hasTestTag("fileContent") and hasText("28dp"))
            tap("saveEdit")
            tap("undo")
            tap("confirmMove")
            tap("redo")
            tap("confirmMove")
            await(hasTestTag("undo") and isEnabled())
            tap("editBack")
            await(hasTestTag("xmlTree"))
            compose.onNodeWithTag("xmlTree").performScrollToNode(hasTestTag(tag))
            compose.onNodeWithTag(tag).assertTextContains("28.0dp", substring = true)
        }
    }

    private fun withPane(ws: ReadWorkspace, db: EditDatabase, entry: Entry, test: () -> Unit) {
        try {
            compose.runOnUiThread {
                compose.activity.setContent {
                    val scope = rememberCoroutineScope()
                    val host = remember { EditHost(ws, db, scope, Mutex()) }
                    var history by remember { mutableStateOf(false) }
                    MaterialTheme {
                        Surface(Modifier.fillMaxSize()) {
                            Box(Modifier.safeDrawingPadding()) {
                                EditError(host)
                                if (history) EditsScreen(host) { history = false }
                                else CompositionLocalProvider(LocalFileDraft provides { history = true },
                                    LocalEditHost provides host) {
                                    ResourcePane(ws, entry, {}) { error(it.name) }
                                }
                            }
                        }
                    }
                }
            }
            test()
        } finally {
            compose.runOnUiThread { compose.activity.setContent {} }
            compose.waitForIdle()
        }
    }
    @Test fun saveSharedValueFromResourcePaneAndVerify() = sample { _, ws, db ->
        val entry = ws.snapshot.entries.single { it.ref.path == TABLE_FILE }
        withPane(ws, db, entry) {
            await(hasTestTag("resourceSearch"))
            compose.onNodeWithTag("resourceSearch").performTextInput("notification_action_icon_size")
            await(hasText("dimen/notification_action_icon_size"))
            compose.onNodeWithText("dimen/notification_action_icon_size").performClick()
            await(hasTestTag("directCount") and hasText("4", substring = true))
            compose.onNodeWithTag("fileContent").performTextReplacement("28dp")
            tap("saveEdit")
            await(hasText("28.0dp"))
            tap("patchMenu")
            tap("resourceInbox")
            tap("candidate")
            tap("verifyNow")
            await(hasTestTag("verified"))
        }
    }
}
