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

    @Test fun editDispatchAndExport() = exercise(false, dispatch = true)

    private val routing = """.locals 3
packed-switch p0, 0=:divide, 1=:large, 2=:divide
sparse-switch p0, -3=:small, 99=:ratio
const-wide/16 v0, -5
return-wide v0
:small
const-wide/16 v0, 16
return-wide v0
:large
const-wide v0, 3000000000
invoke-static {v0, v1}, Ldev/kniv001/workbench/dispatchprobe/Worker;->scale(J)J
move-result-wide v0
return-wide v0
:ratio
int-to-double v0, p0
invoke-static/range {v0 .. v1}, Ldev/kniv001/workbench/dispatchprobe/Worker;->scale(D)D
move-result-wide v0
double-to-long v0, v0
return-wide v0
:divide
int-to-long v0, p0
:start
invoke-static {v0, v1}, Ldev/kniv001/workbench/dispatchprobe/Worker;->split(J)J
:end
move-result-wide v0
return-wide v0
:recover
move-exception v2
const-wide/16 v0, -99
return-wide v0
.catch Ljava/lang/ArithmeticException; {:start .. :end} :recover"""

    private fun exercise(flow: Boolean, dispatch: Boolean = false) {
        val prefix = if (dispatch) "dispatch" else if (flow) "flow" else "method"
        val signature = if (dispatch) "route(I)J" else if (flow) "choose(I)I" else "score(I)I"
        val changed = if (dispatch) routing else if (flow) branching else linear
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
                if (dispatch) ZipFile(original).use { zip ->
                    val leaf = readMethods(zip.part("classes2.dex"), setOf(key), peers = PeerMethods(zip, entry.ref.path))
                    assertTrue(leaf.getValue(key).text.contains("int-to-long"))
                    leaf.getValue(key).assemble(changed)
                }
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
                await(hasTestTag("fileContent") and hasText(if (dispatch) "int-to-long" else if (flow) "invoke-static" else "add-int/lit8", substring = true))
                if (flow || dispatch) {
                    val invalid = if (dispatch) routing.replace("1=:large", "0=:large")
                        else branching.replace("goto :end", "goto :absent")
                    compose.onNodeWithTag("fileContent").performTextReplacement(invalid)
                    tap("saveEdit")
                    await(hasTestTag("methodDiagnostic") and hasText(if (dispatch) "2" else "5", substring = true))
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
                    val expected = ZipFile(original).use { sourceZip ->
                        readMethods(sourceZip.part("classes2.dex"), setOf(key), peers = PeerMethods(sourceZip, entry.ref.path))
                            .getValue(key).assemble(changed).text
                    }
                    assertEquals(expected, readMethods(it.part("classes2.dex"), setOf(key), rewritten = true,
                        peers = PeerMethods(it, entry.ref.path)).getValue(key).text)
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
