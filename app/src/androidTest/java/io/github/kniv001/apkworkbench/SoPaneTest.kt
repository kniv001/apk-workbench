package io.github.kniv001.apkworkbench

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.MemorySource
import io.github.kniv001.apkworkbench.core.workspace.ReadWorkspace
import io.github.kniv001.apkworkbench.features.SoPane
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SoPaneTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun node(tag: String): SemanticsNodeInteraction {
        ui.waitUntil(8000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        return ui.onNodeWithTag(tag)
    }

    @Test fun switchArchitectureFilterExportsAndRequestFallbackOnBadEntry() {
        if (!BuildConfig.SO_BROWSER) return
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val arm = assets.open("palette32.elf").use { it.readBytes() }
        val arm64 = assets.open("palette64.elf").use { it.readBytes() }
        val data = mapOf("lib/x86/palette.so" to arm, "lib/arm64-v8a/palette.so" to arm64, "bad.so" to arm.copyOf(60))
        ReadWorkspace.open(Project("native", "test"), MemorySource("test", data)).use { ws ->
            val entries = data.keys.map { key -> ws.snapshot.entries.single { it.ref.path == key } }
            var selected by mutableIntStateOf(0)
            var fallback = false
            try {
                ui.runOnUiThread {
                    ui.activity.setContent {
                        MaterialTheme {
                            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                                SoPane(ws, entries[selected], { fallback = true }) { error(it.name) }
                            }
                        }
                    }
                }
                node("soOverview").assertIsDisplayed()
                ui.onNodeWithText("x86", substring = true).assertIsDisplayed()
                ui.onNodeWithText("libm.so").assertIsDisplayed()
                node("soExports").performClick()
                node("soSearch").performTextReplacement("java_")
                ui.onNodeWithText("Java_dev_probe_Palette_tone").assertIsDisplayed()
                ui.onNodeWithText("palette_version").assertDoesNotExist()
                ui.runOnIdle { selected = 1 }
                node("soOverview").assertIsDisplayed()
                ui.onNodeWithText("ELF64", substring = true).assertIsDisplayed()
                ui.onNodeWithText("x86", substring = true).assertDoesNotExist()
                ui.runOnIdle { selected = 2 }
                node("soUnavailable").assertIsDisplayed()
                ui.onNodeWithText(ui.activity.getString(R.string.open_with)).performClick()
                ui.runOnIdle { check(fallback) }
            } finally {
                ui.runOnUiThread { ui.activity.setContent {} }
                ui.waitForIdle()
            }
        }
    }
}
