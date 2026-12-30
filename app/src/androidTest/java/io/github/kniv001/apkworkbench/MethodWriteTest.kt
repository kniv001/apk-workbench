package io.github.kniv001.apkworkbench

import android.graphics.Bitmap
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.edit.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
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
class MethodWriteTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application
    private val proof get() = InstrumentationRegistry.getArguments().getString("methodProof") == "owned"
    private val linear = ".locals 1\nmul-int/lit8 v0, p0, 3\nadd-int/lit8 v0, v0, 1\nreturn v0"
    private val branching = """.locals 1
if-lez p0, :low
invoke-static {p0}, Ldev/kniv001/workbench/flowprobe/Calculator;->twice(I)I
move-result v0
goto :end
:low
neg-int v0, p0
:end
return v0"""

    private fun await(matcher: SemanticsMatcher) {
        compose.waitUntil(16000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun tap(tag: String) {
        await(hasTestTag(tag) and isEnabled())
        compose.onNodeWithTag(tag).performClick()
    }

    private fun capture(name: String, prefix: String) {
        if (!proof) return
        compose.waitForIdle()
        val image = compose.onNode(isDialog()).captureToImage()
        File(app.cacheDir, "$prefix-$name.png").outputStream().use {
            assertTrue(image.asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    @Test fun editSecondDexRecoverDraftUndoRedoAndExport() = exercise(false)

    @Test fun editFlowDiagnoseRepairAndExport() = exercise(true)

    private fun exercise(flow: Boolean) {
        val prefix = if (flow) "flow" else "method"
        val signature = if (flow) "choose(I)I" else "score(I)I"
        val changed = if (flow) branching else linear
        val key = methodKey("Ldev/kniv001/workbench/${prefix}probe/Calculator;", signature)
        val id = prefix + "-" + UUID.randomUUID()
        val project = Project(id, "apk:method-fixture")
        val db = EditDatabase(app, "$id.db")
        val original = File.createTempFile("source-", ".apk", app.cacheDir)
        val signed = File(app.cacheDir, if (proof) "$prefix-saved.apk" else "$id.apk")
        val signer = ProjectSigner(app, project.id)
        try {
            InstrumentationRegistry.getInstrumentation().context.assets.open("$prefix-probe.apk").use { src ->
                original.outputStream().use { src.copyTo(it) }
            }
            val sha = digest(original.readBytes())
            val source = ApkSource.mount(project.sourceKey, { ApkHandle(original.inputStream(), "test") },
                app.cacheDir, project.id) { false }
            ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace.use { ws ->
                val entry = ws.snapshot.entries.single { it.ref.path == "apk/classes2.dex" }
                val editor = Editing(ws, db)
                compose.runOnUiThread {
                    compose.activity.setContent {
                        val scope = rememberCoroutineScope()
                        val host = remember { EditHost(ws, db, scope, Mutex()) }
                        var history by remember { mutableStateOf(false) }
                        MaterialTheme(colorScheme = darkColorScheme()) {
                            Surface(Modifier.fillMaxSize()) {
                                Column(Modifier.safeDrawingPadding()) {
                                    EditError(host)
                                    if (history) EditsScreen(host) { history = false }
                                    else CompositionLocalProvider(LocalFileDraft provides { history = true },
                                        LocalEditHost provides host) {
                                        DexPane(ws, entry, 0, {}, {}) { error(it.name) }
                                    }
                                }
                            }
                        }
                    }
                }
                await(hasTestTag("dexMembers"))
                compose.onNodeWithTag("dexMembers").performScrollToNode(hasText(signature))
                compose.onNodeWithText(signature).performClick()
                tap("editMethod")
                await(hasTestTag("fileContent") and hasText(if (flow) "invoke-static" else "add-int/lit8", substring = true))
                if (flow) {
                    val invalid = branching.replace("goto :end", "goto :absent")
                    compose.onNodeWithTag("fileContent").performTextReplacement(invalid)
                    tap("saveEdit")
                    await(hasTestTag("methodDiagnostic") and hasText("5", substring = true))
                    capture("invalid", prefix)
                    val rejected = editor.load()
                    assertEquals(0, rejected.head.version)
                    assertEquals(invalid, rejected.drafts.single().text)
                    assertTrue(rejected.compiled.isEmpty())
                }
                compose.onNodeWithTag("fileContent").performTextReplacement(changed)
                await(hasTestTag("saveEdit") and isEnabled())
                capture("edit", prefix)
                tap("editBack")
                tap("methodInbox")
                tap("draft:1")
                await(hasTestTag("fileContent") and hasText(changed))
                assertEquals(0, editor.load().head.version)
                tap("saveEdit")
                tap("undo")
                tap("confirmMove")
                await(hasTestTag("redo") and isEnabled())
                assertTrue(editor.load().compiled.isEmpty())
                tap("redo")
                tap("confirmMove")
                tap("candidate")
                tap("verifyNow")
                await(hasTestTag("verified"))
                capture("verified", prefix)
                val book = editor.load()
                assertEquals(changed, book.compiled.single().text)
                assertTrue(book.drafts.isEmpty())
                val reviewed = editor.candidate(book.head, db.candidates)
                assertEquals(listOf("classes2.dex"), reviewed.changed)
                val exporter = ApkExport(editor, db.candidates, signer)
                val review = exporter.review(book, reviewed)
                assertEquals("dev.kniv001.workbench.${prefix}probe", review.packageName)
                if (proof) signer.sign(original, File(app.cacheDir, "$prefix-original.apk"), review.certificate)
                val receipt = exporter.export(review) { fileName ->
                    object : ExportDocument {
                        override val name = fileName
                        override fun write() = signed.outputStream()
                        override fun read() = signed.inputStream()
                        override fun discard() { signed.delete() }
                    }
                }
                assertEquals(receipt.signed, verifyCandidate(original, signed, book.compiled, signed = true))
                verifySignature(signed, review.certificate)
                ZipFile(signed).use {
                    val expected = if (flow) changed.replace(":low", ":L4").replace(":end", ":L5") else changed
                    assertEquals(expected, readMethods(it.part("classes2.dex"), setOf(key), rewritten = true).getValue(key).text)
                }
                assertEquals(sha, digest(original.readBytes()))
            }
        } finally {
            compose.runOnUiThread { compose.activity.setContent {} }
            compose.waitForIdle()
            signer.forget()
            db.forget(project.id)
            db.close()
            app.deleteDatabase("$id.db")
            original.delete()
            if (!proof) signed.delete()
        }
    }
}
