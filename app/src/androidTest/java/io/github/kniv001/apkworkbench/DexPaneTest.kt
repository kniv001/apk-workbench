package io.github.kniv001.apkworkbench

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.kniv001.apkworkbench.core.apk.*
import io.github.kniv001.apkworkbench.core.dex.DexReader
import io.github.kniv001.apkworkbench.core.objects.ProjectIndex
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.features.DexPane
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class DexPaneTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    private fun node(tag: String): SemanticsNodeInteraction {
        ui.waitUntil(15000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        return ui.onNodeWithTag(tag)
    }

    @Test fun scrollAndSearchClassesThenOpenTheStringPool() {
        if (!BuildConfig.DEX_BROWSER) return
        val context = ui.activity.application
        val file = File(context.applicationInfo.sourceDir)
        val project = Project("self", "apk:self")
        val source = ApkSource.mount(project.sourceKey, { ApkHandle(file.inputStream(), "own") },
            context.cacheDir, project.id) { false }
        ReadWorkspace.browse(project, source, ApkSource.LIMITS).workspace.use { ws ->
            val entry = ProjectIndex(ws.snapshot).dexFiles.maxBy { it.size }
            val target = DexReader(ws, entry).owner(600)
            val search = DexReader(ws, entry)
            val alias = (0 until search.header.classes).filter { i -> search.owner(i).name.contains(target.name, true) }
            org.junit.Assert.assertTrue(600 in alias)
            try {
                ui.runOnUiThread {
                    ui.activity.setContent {
                        var owner by remember { mutableStateOf<Int?>(null) }
                        MaterialTheme {
                            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                                DexPane(ws, entry, owner, { owner = it }, { error("Unexpected fallback") }) { error(it.name) }
                            }
                        }
                    }
                }
                node("dexRow:0").assertIsDisplayed()
                node("dexRows").performScrollToIndex(600)
                node("dexRow:600").assertIsDisplayed()
                node("dexSearch").performTextReplacement(target.name)
                node("dexMatches").performScrollToIndex(alias.indexOf(600))
                node("dexRow:600").assertIsDisplayed()
                node("dexRow:600").performClick()
                node("dexMembers").assertIsDisplayed()
                ui.onNodeWithText(target.name).assertIsDisplayed().performClick()
                node("dexStrings").performClick()
                node("dexRows").performScrollToIndex(900)
                node("dexRow:900").assertIsDisplayed()
                node("dexClasses").performClick()
                node("dexRow:0").assertIsDisplayed()
            } finally {
                ui.runOnUiThread { ui.activity.setContent {} }
                ui.waitForIdle()
            }
        }
    }
}
