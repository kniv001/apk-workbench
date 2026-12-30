package io.github.kniv001.apkworkbench

import android.os.Build
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.resources.*
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.data.*
import io.github.kniv001.apkworkbench.features.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ResourceReaderTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private val app get() = compose.activity.application

    private fun mount(file: File): ReadWorkspace {
        val project = Project("probe", "apk:resource-probe")
        val source = ApkSource.mount(project.sourceKey,
            { ApkHandle(file.inputStream(), file.lastModified().toString()) }, app.cacheDir, project.id) { false }
        return ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace
    }

    private fun probe(block: (ReadWorkspace) -> Unit) {
        val file = File.createTempFile("probe", ".apk", app.cacheDir)
        try {
            InstrumentationRegistry.getInstrumentation().context.assets.open("resource-probe.apk").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val original = file.readBytes()
            mount(file).use(block)
            assertArrayEquals(original, file.readBytes())
        } finally {
            file.delete()
        }
    }

    @Test fun mountedApkMatchesSixPathsAndPixels() = probe { ws ->
        fun entry(path: String) = ws.snapshot.entries.single { it.ref.path == path }
        val manifest = entry(MANIFEST_PATH)
        for (path in listOf(MANIFEST_PATH, TABLE_PATH, "apk/res/drawable/linked.xml")) {
            assertEquals(Viewer.RESOURCES, FileOpening.defaultViewer(ws.read(entry(path).ref)))
        }
        val doc = ResourceReader(ws) { false }.open(manifest)
        assertTrue(doc.gaps.isEmpty())
        for (launcher in doc.info!!.launchers) {
            val id = requireNotNull(launcher.icon?.reference)
            for ((dpi, color) in listOf(160 to 0xff2686de.toInt(), 320 to 0xff18a478.toInt())) {
                val trace = ResourceReader(ws) { false }.trace(doc, id, dpi, Build.VERSION.SDK_INT)
                assertTrue(trace.gaps.toString(), trace.gaps.isEmpty())
                val swatch = requireNotNull(trace.images.single().bitmap())
                assertEquals(color, swatch.getPixel(12, 12))
                assertEquals(if (dpi == 160) "res/blue" else "res/green", trace.steps.last().file)
            }
        }
        val direct = ResourceReader(ws) { false }.open(entry(TABLE_PATH))
        val linked = ResourceReader(ws) { false }.trace(direct, 0x7f010000, 160, 35)
        assertTrue(linked.users.any { ".Alternate" in it })
        assertEquals(io.github.kniv001.apkworkbench.core.objects.Area.ASSETS,
            io.github.kniv001.apkworkbench.core.objects.Area.of("apk/res/blue"))
        val stale = assertThrows(WorkspaceException::class.java) {
            val old = direct.copy(snapshot = direct.snapshot.copy(revision = "another"))
            ResourceReader(ws) { false }.trace(old, 0x7f010000, 160, 35)
        }
        assertEquals(Problem.CHANGED, stale.problem)
        val cancelled = assertThrows(WorkspaceException::class.java) { ResourceReader(ws) { true }.open(manifest) }
        assertEquals(Problem.CANCELLED, cancelled.problem)
    }

    @Test fun actualWorkbenchApkResolvesAdaptiveIconWithoutInstallingTheInput() {
        mount(File(app.applicationInfo.sourceDir)).use { ws ->
            val entry = ws.snapshot.entries.single { it.ref.path == MANIFEST_PATH }
            val doc = ResourceReader(ws) { false }.open(entry)
            assertEquals(app.packageName, doc.info?.packageName)
            assertTrue(doc.info!!.launchers.single().name.endsWith("MainActivity"))
            assertTrue("gaps=${doc.gaps}", doc.table.entries.isNotEmpty())
            val id = requireNotNull(doc.info.application?.attr("icon")?.reference)
            val trace = ResourceReader(ws) { false }.trace(doc, id, 320, Build.VERSION.SDK_INT)
            assertTrue(trace.gaps.toString(), trace.steps.any { it.entry.name == "ic_launcher" })
            assertTrue(trace.steps.any { it.entry.name == "ic_layers" })
            assertTrue(trace.images.any { it.vector != null && it.bitmap() != null })
            assertTrue(trace.images.any { it.color != null })
        }
    }

    @Test fun textManifestRemainsReadableWhenTheTableIsMissing() {
        val manifest = """<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="demo" split="x">
            <application android:icon="@drawable/mark"><activity android:name=".Other">
            <intent-filter><action android:name="android.intent.action.MAIN"/></intent-filter>
            <intent-filter><category android:name="android.intent.category.LAUNCHER"/></intent-filter>
            </activity></application></manifest>"""
        ReadWorkspace.open(Project("probe", "apk:test"),
            MemorySource("apk:test", mapOf(MANIFEST_PATH to manifest.toByteArray()))).use { ws ->
            val doc = ResourceReader(ws) { false }.open(ws.snapshot.entries.single())
            assertEquals("demo", doc.info?.packageName)
            assertTrue(doc.info!!.launchers.isEmpty())
            assertEquals(setOf(Gap.MISSING, Gap.SPLIT), doc.gaps)
        }
        assertThrows(DecodeFailure::class.java) { decodeXml("<!DOCTYPE test><manifest/>".toByteArray()) }
    }

    private fun await(tag: String) {
        compose.waitUntil(9000) { compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun switchDensityBrowseXmlSearchIdAndLocateSource() = probe { ws ->
        val entry = ws.snapshot.entries.single { it.ref.path == MANIFEST_PATH }
        var located: Entry? = null
        compose.runOnUiThread {
            compose.activity.setContent {
                MaterialTheme {
                    Surface(Modifier.fillMaxSize()) {
                        Box(Modifier.safeDrawingPadding()) {
                            ResourcePane(ws, entry, { located = it }) { error(it.name) }
                        }
                    }
                }
            }
        }
        await("manifestInfo")
        compose.onNodeWithTag("manifestInfo").performScrollToNode(hasTestTag("launcher:2"))
        compose.onNodeWithTag("launcher:2").performClick()
        await("density:160")
        compose.onNodeWithTag("density:160").performClick()
        await("staticImage")
        compose.onNodeWithTag("traceList").performScrollToNode(hasTestTag("traceFile:apk/res/blue"))
        compose.onNodeWithTag("density:320").performClick()
        await("traceList")
        compose.onNodeWithTag("traceList").performScrollToNode(hasTestTag("traceFile:apk/res/green"))
        compose.onNodeWithTag("closeTrace").performClick()
        compose.onNodeWithTag("resourceTab:1").performClick()
        compose.onNodeWithTag("xmlTree").performScrollToNode(hasText("activity-alias", substring = true))
        compose.onNodeWithTag("resourceTab:2").performClick()
        compose.onNodeWithTag("resourceSearch").performTextInput("0x7f010002")
        compose.waitUntil(5000) { compose.onAllNodesWithTag("res:0x7f010000").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithTag("res:0x7f010002").performClick()
        await("traceList")
        compose.onNodeWithTag("traceList").performScrollToNode(hasTestTag("traceFile:apk/res/drawable/linked.xml"))
        compose.onNodeWithTag("traceFile:apk/res/drawable/linked.xml").performClick()
        compose.runOnIdle { assertEquals("apk/res/drawable/linked.xml", located?.ref?.path) }
    }
}
