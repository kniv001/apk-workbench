package io.github.kniv001.apkworkbench

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.github.kniv001.apkworkbench.core.objects.*
import io.github.kniv001.apkworkbench.core.project.Project
import io.github.kniv001.apkworkbench.core.workspace.*
import io.github.kniv001.apkworkbench.features.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class JniNavigationTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    private fun first(tag: String): SemanticsNodeInteraction {
        try {
            ui.waitUntil(5000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        } catch (e: ComposeTimeoutException) {
            val tags = ui.onAllNodes(SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.TestTag))
                .fetchSemanticsNodes().map { it.config[androidx.compose.ui.semantics.SemanticsProperties.TestTag].substringBefore(':') }
            error("Missing $tag, visible tags $tags")
        }
        return ui.onAllNodesWithTag(tag)[0]
    }

    @Test fun selectAbiJumpToExactExportThenBackToTheSameOverload() {
        val assets = InstrumentationRegistry.getInstrumentation().context.assets
        val data = mapOf(
            "classes2.dex" to assets.open("jni-probe.dex").use { it.readBytes() },
            "lib/arm64-v8a/libbridge.so" to assets.open("jni64.elf").use { it.readBytes() },
            "lib/armeabi-v7a/libbridge.so" to assets.open("jni32.elf").use { it.readBytes() },
        )
        ReadWorkspace.open(Project("jni", "demo"), MemorySource("demo", data)).use { ws ->
            val index = ProjectIndex(ws.snapshot)
            var target by mutableStateOf<IndexRef?>(null)
            var cited = emptyList<IndexRef>()
            try {
                ui.runOnUiThread {
                    ui.activity.setContent {
                        MaterialTheme {
                            val jni = jniNavigation(ws, index, target, { target = it }, { true }, { cited = it }) { error(it.name) }
                            CompositionLocalProvider(LocalJni provides jni) {
                                Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                                    val ref = target
                                    when {
                                        ref == null -> StructureScreen(index, null, {}, {}, { _, _ -> }, { true }, {}, jni)
                                        ref.dexClass != null -> DexPane(ws, index.related(ref).single(), ref.dexClass,
                                            {}, { error("Unexpected fallback") }) { error(it.name) }
                                        else -> SoPane(ws, index.related(ref).single(), { error("Unexpected fallback") }) { error(it.name) }
                                    }
                                }
                            }
                        }
                    }
                }
                if (!BuildConfig.JNI_BROWSER) {
                    first("tree")
                    ui.onNodeWithTag("jniOrigins").assertDoesNotExist()
                    return@use
                }
                first("jniOrigins").performSemanticsAction(SemanticsActions.OnClick)
                first("jniSearch").performTextReplacement("tone__I")
                first("abi:armeabi-v7a").performSemanticsAction(SemanticsActions.OnClick)
                first("toDex").performSemanticsAction(SemanticsActions.OnClick)
                first("dexJni").performSemanticsAction(SemanticsActions.OnClick)
                first("abi:arm64-v8a").performSemanticsAction(SemanticsActions.OnClick)
                first("toSo").performSemanticsAction(SemanticsActions.OnClick)
                val symbol = "Java_dev_probe_Bridge_tone__I"
                first("jniExport:$symbol").performSemanticsAction(SemanticsActions.OnClick)
                ui.runOnIdle { check(target?.path == "lib/arm64-v8a/libbridge.so") }
                first("toDex").performSemanticsAction(SemanticsActions.OnClick)
                first("dexJni").assertIsDisplayed()
                ui.onNodeWithText("->tone(I)I", substring = true).assertIsDisplayed()
                first("dexJni").performSemanticsAction(SemanticsActions.OnClick)
                first("abi:armeabi-v7a").performSemanticsAction(SemanticsActions.OnClick)
                first("citeJni").performSemanticsAction(SemanticsActions.OnClick)
                ui.runOnIdle {
                    check(cited.size == 2 && cited.first() == target)
                    check(cited.last().soSymbol == symbol && cited.last().path == "lib/armeabi-v7a/libbridge.so")
                }
            } finally {
                ui.runOnUiThread { ui.activity.setContent {} }
                ui.waitForIdle()
            }
        }
    }
}
