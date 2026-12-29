package io.github.kniv001.apkworkbench

import android.os.Build
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class LaunchTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun projectsAndBuildDetailsSurviveRecreation() {
        val activity = compose.activity
        val title = activity.getString(R.string.app_name)
        val details = activity.getString(R.string.build_details)
        val close = activity.getString(R.string.close)
        val summary = activity.getString(
            R.string.build_summary,
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE,
            activity.packageName,
            Build.VERSION.SDK_INT,
        )

        compose.onNodeWithText(title).assertIsDisplayed()
        compose.onNodeWithContentDescription(details).performClick()
        compose.onNodeWithText(summary).assertIsDisplayed()
        compose.activityRule.scenario.recreate()
        compose.onNodeWithText(summary).assertIsDisplayed()
        compose.onNodeWithText(close).performClick()
        compose.onNodeWithText(summary).assertDoesNotExist()
        compose.onNodeWithText(title).assertIsDisplayed()
    }
}
