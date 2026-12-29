package io.github.kniv001.apkworkbench

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StructureTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()
    private fun waitFor(matcher: SemanticsMatcher) {
        compose.waitUntil(12000) { compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty() }
    }
    private fun node(tag: String): SemanticsNodeInteraction {
        waitFor(hasTestTag(tag))
        return compose.onNodeWithTag(tag)
    }
    private fun tap(tag: String) { node(tag).performClick() }
    private fun back(id: Int) {
        val label = compose.activity.getString(id)
        waitFor(hasContentDescription(label))
        compose.onNodeWithContentDescription(label).performClick()
    }

    @Test fun hexPositionSurvivesRoundTripFromAllFilesToStructure() {
        compose.onNodeWithText(compose.activity.getString(R.string.try_sample)).performClick()
        waitFor(hasTestTag("sessions") and isEnabled())
        tap("browseStructure")
        tap("browseFiles")
        node("entry:tiles/preview.bin").performScrollTo().performClick()
        tap("viewer:HEX")
        node("hexRow:0").assertIsDisplayed()
        if (compose.onAllNodesWithTag("snapshot").fetchSemanticsNodes().isNotEmpty()) return
        val stride = if (compose.onAllNodesWithTag("hexRow:4").fetchSemanticsNodes().isEmpty()) 8 else 4
        node("hexRows").performScrollToIndex(4480 / stride - 3)
        node("hexRow:4480").performTouchInput { click(androidx.compose.ui.geometry.Offset(10f, center.y)) }
        node("bytePosition").assertTextContains("0x001180", substring = true)
        val top = node("hexRow:4480").fetchSemanticsNode().boundsInRoot.top
        node("fileTitle").performTouchInput { longClick() }
        tap("locateFile")
        node("node:file:tiles/preview.bin").assertIsSelected()
        tap("relatedFiles")
        tap("viewer:HEX")
        node("bytePosition").assertTextContains("0x001180", substring = true)
        node("hexRow:4480").assertIsSelected()
        org.junit.Assert.assertEquals(top, node("hexRow:4480").fetchSemanticsNode().boundsInRoot.top, 1f)
    }

    @Test fun groupToFileToDraftAndAnswerBackToSource() {
        compose.onNodeWithText(compose.activity.getString(R.string.try_sample)).performClick()
        waitFor(hasTestTag("sessions") and isEnabled())
        tap("sessions")
        tap("newChat")
        waitFor(hasText(compose.activity.getString(R.string.chat_intro)))
        node("message").performTextReplacement("largest")
        tap("browseStructure")
        tap("node:area:CONFIG")
        tap("relatedFiles")
        node("entry:config/palette.json").assertIsDisplayed()
        compose.onNodeWithTag("entry:tiles/preview.bin").assertDoesNotExist()
        tap("switchScope")
        node("entry:tiles/preview.bin").assertExists()
        tap("switchScope")
        back(R.string.structure_back)
        node("node:area:CONFIG").assertIsSelected()
        tap("citeObject")
        node("draft:area:CONFIG").assertIsDisplayed()
        node("message").assertTextContains("largest")
        compose.onNodeWithTag("turn").assertDoesNotExist()
        compose.activityRule.scenario.recreate()
        node("draft:area:CONFIG").performClick()
        node("node:area:CONFIG").assertIsSelected()
        tap("node:file:config/palette.json")
        tap("relatedFiles")
        node("fileTitle").assertIsDisplayed()
        tap("citeFile")
        node("draft:file:config/palette.json").assertExists()
        tap("remove:file:config/palette.json")
        node("message").assertTextContains("largest")
        tap("send")
        node("source:file:config/palette.json").performClick()
        node("node:file:config/palette.json").assertIsSelected()
        tap("relatedFiles")
        node("fileTitle").performTouchInput { longClick() }
        tap("locateFile")
        node("node:file:config/palette.json").assertIsSelected()
        back(R.string.chat_back)
        node("sent:area:CONFIG").assertExists()
        node("answer").assertTextContains("config/palette.json", substring = true)
        compose.onNodeWithTag("draft:area:CONFIG").assertDoesNotExist()
    }
}
