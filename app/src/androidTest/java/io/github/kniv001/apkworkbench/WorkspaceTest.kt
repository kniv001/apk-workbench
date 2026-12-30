package io.github.kniv001.apkworkbench

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.kniv001.apkworkbench.features.ByteText
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class WorkspaceTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    private fun present(matcher: SemanticsMatcher) =
        compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()

    private fun await(matcher: SemanticsMatcher) {
        compose.waitUntil(timeoutMillis = 10_000) { present(matcher) }
    }

    private fun openWithFromMenu(tag: String) {
        compose.onNodeWithTag(tag).performTouchInput { longClick() }
        await(hasTestTag("menuOpenWith"))
        compose.onNodeWithTag("openWithDialog").assertDoesNotExist()
        compose.onNodeWithTag("menuOpenWith").performClick()
        await(hasTestTag("openWithDialog"))
    }

    private fun openSiblingFolder(folder: String) {
        compose.onNodeWithTag("quickUp").performClick()
        compose.onNodeWithTag("quickPath").assertTextEquals("./")
        compose.onNodeWithTag("quickUp").assertDoesNotExist()
        compose.onNodeWithTag("quickFolder:$folder").performClick()
        compose.onNodeWithTag("quickPath").assertTextEquals("./$folder")
    }

    private fun seekToEnd() {
        compose.onNodeWithTag("seek").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.SetProgress) {
            it(1f)
        }
    }

    @Test
    fun twoPanesKeepIndependentDirectoriesWhenSwappedRecreatedAndReturningFromDetail() {
        val app = compose.activity.application
        compose.onNodeWithText(app.getString(R.string.try_sample)).performClick()
        await(hasTestTag("browseStructure"))
        compose.onNodeWithTag("browseStructure").performClick()
        await(hasTestTag("browseFiles"))
        compose.onNodeWithTag("browseFiles").performClick()
        await(hasTestTag("snapshot"))
        if (!present(hasTestTag("pane:0"))) return // Wide screens keep the file/preview split.
        compose.onNodeWithTag("pane:0").assertTextEquals("./")
        fun tap(tag: String) = compose.onNodeWithTag(tag).performClick()
        fun checkFolders() {
            compose.onNodeWithTag("pane:0").assertTextEquals("./config")
            compose.onNodeWithTag("pane:1").assertTextEquals("./notes")
            compose.onNodeWithTag("tree:config/palette.json").assertIsDisplayed()
            compose.onNodeWithTag("entry:notes/locations.csv").assertIsDisplayed()
            compose.onNodeWithTag("entry:tiles/preview.bin").assertDoesNotExist()
        }
        tap("folder:0:config")
        tap("pane:1")
        tap("goUp")
        tap("folder:1:notes")
        checkFolders()
        compose.onNodeWithTag("pane:1").assertIsSelected()
        val x = compose.onNodeWithTag("pane:1").fetchSemanticsNode().boundsInRoot.left
        tap("swapPanes")
        org.junit.Assert.assertTrue(compose.onNodeWithTag("pane:1").fetchSemanticsNode().boundsInRoot.left < x)
        compose.activityRule.scenario.recreate()
        checkFolders()
        tap("entry:notes/locations.csv")
        await(hasText("Fuzhou", substring = true))
        compose.onNodeWithContentDescription(app.getString(R.string.back_files)).performClick()
        await(hasTestTag("pane:1"))
        checkFolders()
        compose.onNodeWithTag("pane:1").assertIsSelected()
        tap("up:0")
        compose.onNodeWithTag("pane:0").assertTextEquals("./")
        compose.onNodeWithTag("folder:0:config").assertIsDisplayed()
        compose.onNodeWithTag("entry:notes/locations.csv").assertIsDisplayed()
        compose.onNodeWithTag("goUp").assertIsNotEnabled()
    }

    @Test
    fun sidebarStaysScopedToOneDirectoryAndKeepsPreviewAndBrowserIndependent() {
        val app = compose.activity.application
        fun tap(tag: String) = compose.onNodeWithTag(tag).performClick()
        compose.onNodeWithText(app.getString(R.string.try_sample)).performClick()
        await(hasTestTag("browseStructure"))
        tap("browseStructure")
        await(hasTestTag("browseFiles"))
        tap("browseFiles")
        await(hasTestTag("snapshot"))
        val phone = present(hasTestTag("pane:0"))
        if (phone) tap("folder:0:notes")
        tap("entry:config/palette.json")
        await(hasText("ocean", substring = true))
        if (phone) tap("toggleFiles")
        compose.onNodeWithTag("quickPath").assertTextEquals("./config")
        compose.onNodeWithTag("quick:config/palette.json").assertIsSelected()
        compose.onNodeWithTag("quick:notes/locations.csv").assertDoesNotExist()
        openSiblingFolder("notes")
        compose.onNodeWithTag("quick:config/palette.json").assertDoesNotExist()
        compose.activityRule.scenario.recreate()
        await(hasTestTag("quickFiles"))
        compose.onNodeWithTag("quickPath").assertTextEquals("./notes")
        compose.onNodeWithTag("fileContent").assertTextContains("ocean", substring = true)
        tap("quick:notes/locations.csv")
        await(hasText("Fuzhou", substring = true))
        compose.onNodeWithTag("quick:notes/locations.csv").assertIsSelected()
        if (phone) {
            tap("quickUp")
            tap("toggleFiles")
            tap("toggleFiles")
            compose.onNodeWithTag("quickPath").assertTextEquals("./notes")
            compose.onNodeWithTag("quick:notes/locations.csv").assertIsSelected()
            tap("toggleFiles")
            compose.onNodeWithContentDescription(app.getString(R.string.back_files)).performClick()
            compose.onNodeWithTag("pane:0").assertTextEquals("./notes")
            compose.onNodeWithTag("entry:config/palette.json").assertIsDisplayed()
        }
    }

    @Test
    fun sidebarUsesOnlyFoldersFromTheCurrentStructureGroup() {
        val app = compose.activity.application
        fun tap(tag: String) = compose.onNodeWithTag(tag).performClick()
        compose.onNodeWithText(app.getString(R.string.try_sample)).performClick()
        await(hasTestTag("browseStructure"))
        tap("browseStructure")
        await(hasTestTag("node:area:CONFIG"))
        tap("node:area:CONFIG")
        tap("relatedFiles")
        await(hasTestTag("entry:config/palette.json"))
        tap("entry:config/palette.json")
        await(hasText("ocean", substring = true))
        if (present(hasTestTag("toggleFiles"))) tap("toggleFiles")
        tap("quickUp")
        compose.onNodeWithTag("quickPath").assertTextEquals("./")
        compose.onNodeWithTag("quickFolder:config").assertIsDisplayed()
        compose.onNodeWithTag("quickFolder:tiles").assertDoesNotExist()
        compose.onNodeWithTag("quickFolder:notes").assertDoesNotExist()
    }

    @Test
    fun longPressTargetsTheRequestedFileWithoutSwitchingUntilConfirmed() {
        val app = compose.activity.application
        compose.onNodeWithText(app.getString(R.string.try_sample)).performClick()
        await(hasTestTag("browseStructure"))
        compose.onNodeWithTag("browseStructure").performClick()
        await(hasTestTag("browseFiles"))
        compose.onNodeWithTag("browseFiles").performClick()
        await(hasTestTag("snapshot"))
        compose.onNodeWithTag("entry:config/palette.json").performScrollTo()
        openWithFromMenu("entry:config/palette.json")
        compose.onNodeWithTag("viewer:TEXT").performClick()
        await(hasText("ocean", substring = true))
        compose.onNodeWithText(app.getString(R.string.open_with)).assertDoesNotExist()
        compose.onNodeWithTag("fileTitle").performTouchInput { click(center) }
        compose.onNodeWithTag("fileMenu").assertDoesNotExist()
        if (present(hasTestTag("toggleFiles"))) {
            compose.onNodeWithTag("toggleFiles").performClick()
            compose.onNodeWithTag("quick:config/palette.json").assertIsSelected()
            openSiblingFolder("notes")
            openWithFromMenu("quick:notes/locations.csv")
            compose.onNodeWithText("notes/locations.csv").assertIsDisplayed()
            compose.onNodeWithText(app.getString(R.string.cancel)).performClick()
            compose.onNodeWithTag("quickPath").assertTextEquals("./notes")
            compose.onNodeWithTag("quick:notes/locations.csv").assertIsNotSelected()
            compose.onNode(hasText("palette.json") and hasAnyAncestor(hasTestTag("fileTitle"))).assertIsDisplayed()
            compose.onNodeWithTag("fileContent").assertTextContains("ocean", substring = true)
            openWithFromMenu("quick:notes/locations.csv")
            compose.onNodeWithTag("viewer:HEX").performClick()
            await(hasTestTag("hexGrid"))
            compose.onNodeWithTag("quick:notes/locations.csv").assertIsSelected()
        }
    }

    @Test
    fun scrollAcrossFormerPageRecreateSeekEndAndReopen() {
        val app = compose.activity.application
        val sample = app.getString(R.string.sample_name)
        val files = app.getString(R.string.back_files)
        val close = app.getString(R.string.close_project)
        fun closeProject() {
            if (present(hasContentDescription(files))) compose.onNodeWithContentDescription(files).performClick()
            compose.onNodeWithContentDescription(app.getString(R.string.structure_back)).performClick()
            compose.onNodeWithContentDescription(app.getString(R.string.chat_back)).performClick()
            await(hasContentDescription(close))
            compose.onNodeWithContentDescription(close).performClick()
        }

        compose.onNodeWithText(app.getString(R.string.try_sample)).performClick()
        await(hasTestTag("browseStructure"))
        compose.onNodeWithTag("browseStructure").performClick()
        await(hasTestTag("browseFiles"))
        compose.onNodeWithTag("browseFiles").performClick()
        await(hasTestTag("snapshot"))
        val revision = compose.onNodeWithTag("snapshot").fetchSemanticsNode()
            .config[androidx.compose.ui.semantics.SemanticsProperties.Text].single().text
        compose.onNodeWithTag("entry:tiles/preview.bin").performScrollTo().performClick()
        await(hasTestTag("openWithDialog"))
        compose.onNodeWithTag("hexGrid").assertDoesNotExist()
        compose.onNodeWithTag("viewer:HEX").performClick()
        await(hasTestTag("hexRow:0"))
        val stride = when {
            present(hasTestTag("hexRow:4")) -> 4
            present(hasTestTag("hexRow:8")) -> 8
            else -> 16
        }
        compose.onNodeWithTag("hexRows").performScrollToIndex(4096 / stride - 2)
        await(hasTestTag("hexRow:4096"))
        compose.onNodeWithTag("hexRow:${4096 - stride}").assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        await(hasTestTag("hexRow:4096"))
        compose.onNodeWithTag("hexRow:${4096 - stride}").assertIsDisplayed()
        seekToEnd()
        await(hasTestTag("hexRow:8192"))
        compose.onNodeWithTag("position").assertTextContains("100%", substring = true)
        closeProject()

        compose.onNodeWithTag("search").performTextInput(sample)
        compose.onNode(hasText(sample) and hasClickAction() and !hasSetTextAction()).performScrollTo().performClick()
        await(hasTestTag("browseStructure"))
        compose.onNodeWithTag("browseStructure").performClick()
        await(hasTestTag("browseFiles"))
        compose.onNodeWithTag("browseFiles").performClick()
        await(hasTestTag("snapshot"))
        compose.onNodeWithTag("snapshot").assertTextEquals(revision)
        closeProject()
    }

    @Test
    fun textTapsNeverOpenHexAndOnlyExplicitChoiceChangesTheViewer() {
        val app = compose.activity.application
        compose.onNodeWithText(app.getString(R.string.try_sample)).performClick()
        await(hasTestTag("browseStructure"))
        compose.onNodeWithTag("browseStructure").performClick()
        await(hasTestTag("browseFiles"))
        compose.onNodeWithTag("browseFiles").performClick()
        await(hasTestTag("snapshot"))
        compose.onNodeWithTag("entry:config/palette.json").performScrollTo().performClick()
        await(hasText("ocean", substring = true))
        compose.onNodeWithTag("openWithDialog").assertDoesNotExist()
        compose.onNodeWithTag("fileContent").performTouchInput { click(center) }
        compose.onNodeWithTag("hexGrid").assertDoesNotExist()
        if (present(hasTestTag("toggleFiles"))) {
            compose.onNodeWithTag("toggleFiles").performClick()
            compose.onNodeWithTag("fileContent").performTouchInput { click(center) }
            compose.onNodeWithTag("quickFiles").assertDoesNotExist()
            compose.onNodeWithTag("hexGrid").assertDoesNotExist()
            compose.onNodeWithTag("toggleFiles").performClick()
            compose.onNodeWithTag("previewBody").performTouchInput { click(bottomCenter - Offset(0f, 12f)) }
            compose.onNodeWithTag("quickFiles").assertDoesNotExist()
        }
        openWithFromMenu("fileTitle")
        compose.onNodeWithTag("viewer:HEX").performClick()
        await(hasTestTag("hexRow:0"))
        if (present(hasTestTag("toggleFiles"))) {
            compose.onNodeWithTag("chars:0", useUnmergedTree = true).performTouchInput {
                click(Offset(width * 0.42f, height * 0.5f))
            }
            compose.onNodeWithTag("hexRow:0").assertIsSelected()
        }
        openWithFromMenu("fileTitle")
        compose.onNodeWithTag("viewer:TEXT").performClick()
        await(hasText("ocean", substring = true))
        compose.onNodeWithTag("hexGrid").assertDoesNotExist()
    }

    @Test
    fun unknownTypeAsksEachTimeAndCancelKeepsThePreviousFile() {
        val app = compose.activity.application
        compose.onNodeWithText(app.getString(R.string.try_sample)).performClick()
        await(hasTestTag("browseStructure"))
        compose.onNodeWithTag("browseStructure").performClick()
        await(hasTestTag("browseFiles"))
        compose.onNodeWithTag("browseFiles").performClick()
        await(hasTestTag("snapshot"))
        compose.onNodeWithTag("entry:tiles/preview.bin").performScrollTo().performClick()
        await(hasTestTag("openWithDialog"))
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("viewer:TEXT").performClick()
        await(hasText("@ABCDEFG", substring = true))
        compose.onNodeWithTag("hexGrid").assertDoesNotExist()
        if (present(hasTestTag("toggleFiles"))) {
            compose.onNodeWithTag("toggleFiles").performClick()
            openSiblingFolder("config")
            compose.onNodeWithTag("quick:config/palette.json").performClick()
            await(hasText("ocean", substring = true))
            openSiblingFolder("tiles")
            compose.onNodeWithTag("quick:tiles/preview.bin").performClick()
            await(hasTestTag("openWithDialog"))
            compose.onNodeWithText(app.getString(R.string.cancel)).performClick()
            compose.onNodeWithTag("quick:tiles/preview.bin").assertIsNotSelected()
            openSiblingFolder("config")
            compose.onNodeWithTag("quick:config/palette.json").assertIsSelected()
            compose.onNodeWithTag("fileContent").assertTextContains("ocean", substring = true)
        }
    }

    @Test
    fun everyInvalidByteHasItsOwnPositionOnAndroid() {
        val bytes = ByteArray(4096) { (it % 251).toByte() }
        val page = ByteText(bytes)
        assertEquals(bytes.size, page.value.length)
        for (i in bytes.indices) {
            assertEquals(i, page.byteAt(i))
            assertEquals(i..i, page.characters(i..i))
            val code = bytes[i].toInt()
            val symbol = if (code in 32..126 || code == 9 || code == 10 || code == 13) code.toChar() else '·'
            assertEquals("byte $i", symbol, page.value[i])
        }
        val mixed = ByteText(byteArrayOf(-1, -1) + "山🌏".toByteArray() + byteArrayOf(-30, -128))
        assertEquals("··山🌏··", mixed.value)
        assertEquals(5, mixed.byteAt(4))
    }

    @Test
    fun compareIsBidirectionalAndRetainsTheScrollAnchor() {
        val app = compose.activity.application
        compose.onNodeWithText(app.getString(R.string.try_sample)).performClick()
        await(hasTestTag("browseStructure"))
        compose.onNodeWithTag("browseStructure").performClick()
        await(hasTestTag("browseFiles"))
        compose.onNodeWithTag("browseFiles").performClick()
        await(hasTestTag("snapshot"))
        compose.onNodeWithTag("entry:tiles/preview.bin").performScrollTo().performClick()
        await(hasTestTag("openWithDialog"))
        compose.onNodeWithTag("hexGrid").assertDoesNotExist()
        compose.onNodeWithTag("viewer:HEX").performClick()
        await(hasTestTag("hexRow:0"))
        if (present(hasTestTag("snapshot"))) {
            compose.onNodeWithTag("hexRow:16").performClick()
            compose.onNodeWithTag("byteRange").assertDoesNotExist()
            compose.onNodeWithText(app.getString(R.string.compare)).performClick()
            compose.onNodeWithTag("byteRange").assertTextContains("0x000010", substring = true)
            compose.onNodeWithContentDescription(app.getString(R.string.show_files)).performClick()
            compose.onNodeWithTag("snapshot").assertIsDisplayed()
            compose.onNodeWithTag("hexRow:16").assertIsSelected()
            compose.onNodeWithContentDescription(app.getString(R.string.hide_files)).performClick()
            compose.onNodeWithTag("fileContent").performTouchInput { click(Offset(2f, 3f)) }
            compose.onNodeWithTag("hexRow:0").assertIsSelected()
            compose.onNodeWithText(app.getString(R.string.close_compare)).performClick()
            return
        }

        compose.onNodeWithText("Hex").assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.compare)).assertDoesNotExist()
        compose.onNodeWithTag("charHeading").assertIsDisplayed()
        // Tap the address gutter. A tap in the middle now selects an individual byte.
        compose.onNodeWithTag("hexRow:16").performTouchInput { click(Offset(10f, center.y)) }
        compose.onNodeWithTag("bytePosition").assertTextContains("0x000010", substring = true)
        val stride = if (present(hasTestTag("hexRow:4"))) 4 else 8
        compose.onNodeWithTag("hexRows").performScrollToIndex(4480 / stride - 3)
        val target = "hexRow:4480"
        fun row() = compose.onNodeWithTag(target)
        row().performTouchInput { click(Offset(10f, center.y)) }
        val originalTop = row().fetchSemanticsNode().boundsInRoot.top
        val originalLeft = row().fetchSemanticsNode().boundsInRoot.left
        compose.onNodeWithTag("toggleFiles").performClick()
        compose.onNodeWithTag("quickFiles").assertIsDisplayed()
        compose.onNodeWithTag("charHeading").assertDoesNotExist()
        row().assertIsSelected()
        assertEquals(originalTop, row().fetchSemanticsNode().boundsInRoot.top, 1f)
        org.junit.Assert.assertTrue(row().fetchSemanticsNode().boundsInRoot.left > originalLeft)
        compose.onNodeWithContentDescription(app.getString(R.string.return_preview)).performClick()
        compose.onNodeWithTag("charHeading").assertIsDisplayed()
        row().assertIsSelected()

        compose.onNodeWithTag("toggleFiles").performClick()
        openSiblingFolder("config")
        compose.onNodeWithTag("quick:config/palette.json").performClick()
        await(hasTestTag("fileContent"))
        compose.onNodeWithTag("fileContent").assertTextContains("ocean", substring = true)
        compose.onNodeWithTag("quick:config/palette.json").assertIsSelected()
        openSiblingFolder("notes")
        compose.onNodeWithTag("quick:notes/locations.csv").performClick()
        await(hasText("Fuzhou", substring = true))
        compose.onNodeWithTag("quick:notes/locations.csv").assertIsSelected()
        openSiblingFolder("tiles")
        compose.onNodeWithTag("quick:tiles/preview.bin").performClick()
        await(hasTestTag("openWithDialog"))
        compose.onNodeWithTag("viewer:HEX").performClick()
        await(hasTestTag(target))
        compose.onNodeWithTag("quick:tiles/preview.bin").assertIsSelected()
        row().assertIsSelected()
        assertEquals(originalTop, row().fetchSemanticsNode().boundsInRoot.top, 1f)
        row().performTouchInput { click(Offset(10f, center.y)) }
        compose.onNodeWithTag("quickFiles").assertDoesNotExist()
        compose.onNodeWithTag("charHeading").assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithTag("bytePosition").assertTextContains("0x001180", substring = true)
        await(hasTestTag(target))
        row().assertIsSelected()
        compose.onNodeWithTag("toggleFiles").performClick()
        compose.onNodeWithTag("quickFiles").assertIsDisplayed()
        seekToEnd()
        await(hasTestTag("hexRow:8192"))
        compose.onNodeWithTag("quickFiles").assertDoesNotExist()
        compose.onNodeWithTag("bytePosition").assertTextContains("0x001180", substring = true)
        compose.onNodeWithTag("hexRow:8192").assertIsDisplayed()
        compose.onNodeWithTag("toggleFiles").performClick()
        compose.onNodeWithTag("quickFiles").assertIsDisplayed()
        compose.onNodeWithTag("charHeading").assertDoesNotExist()
        compose.onNodeWithTag("toggleFiles").performClick()
        compose.onNodeWithTag("quickFiles").assertDoesNotExist()
        compose.onNodeWithTag("charHeading").assertIsDisplayed()
        compose.onNodeWithTag("hexRow:8192").assertIsDisplayed()
    }
}
