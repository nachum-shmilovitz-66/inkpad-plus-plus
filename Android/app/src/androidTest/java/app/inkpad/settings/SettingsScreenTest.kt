package app.inkpad.settings

import android.content.res.Configuration
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import app.inkpad.TestWorkbench
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test

class SettingsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private lateinit var bench: TestWorkbench
    private lateinit var feature: SettingsFeature

    @Before
    fun open() = compose.runOnUiThread {
        bench = TestWorkbench()
        feature = SettingsFeature(bench, extraCards = { Text("Updates card") }, aboutAndHelp = { Text("About card") })
    }

    @After
    fun close() = compose.runOnUiThread { bench.close() }

    private fun show(width: Int, category: SettingsCategory? = null) {
        compose.setContent {
            val configuration = Configuration(LocalConfiguration.current).apply { screenWidthDp = width }
            CompositionLocalProvider(LocalConfiguration provides configuration) {
                MaterialTheme {
                    Box(Modifier.requiredSize(width.dp, 700.dp)) { feature.Overlays() }
                }
            }
        }
        compose.runOnUiThread { feature.open(category) }
    }

    private fun scrollTo(text: String) = compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))

    @Test
    fun aPhoneScrollsThroughTheCardsAndASwitchChangesItsSetting() {
        show(360)
        compose.onNodeWithText("Updates card").assertIsDisplayed()
        compose.onNodeWithText("App theme").assertIsDisplayed()
        scrollTo("Display line number")
        compose.onNodeWithText("Display line number").performClick()
        compose.runOnUiThread { assertFalse(feature.preferences.current.showLineNumbers) }
        compose.onNodeWithText("Dynamic width").assertIsNotEnabled()
        scrollTo("About card")
        compose.onNodeWithText("About card").assertIsDisplayed()
    }

    @Test
    fun openingACategoryShowsIt() {
        show(360, SettingsCategory.SEARCHING)
        compose.onNodeWithText("Fill Find Field with Selected Text").assertIsDisplayed()
    }

    @Test
    fun aNumberHasAButtonOnEachSide() {
        show(360, SettingsCategory.RECENT_FILES)
        compose.onNodeWithContentDescription("Increase: Max. number of recent files").performScrollTo().performClick()
        compose.runOnUiThread { assertEquals(11, feature.preferences.current.maxRecentFiles) }
    }

    @Test
    fun aWideWindowShowsTheListBesideThePage() {
        show(700)
        compose.onNodeWithText("Updates card").assertIsDisplayed()
        compose.onNodeWithText("Misc.").performClick()
        compose.onNodeWithText("SQL: treat backslash as escape character").assertIsDisplayed().performClick()
        compose.runOnUiThread { assertFalse(feature.preferences.current.sqlBackslashEscapes) }
    }

    @Test
    fun theStyleConfiguratorPicksAColourByItsValue() {
        compose.setContent { MaterialTheme { Box(Modifier.fillMaxSize()) { feature.BottomDock() } } }
        compose.runOnUiThread {
            feature.openStyleConfigurator()
            feature.configurator.selectStyle("Default Style")
        }
        compose.onNodeWithText("Foreground colour").performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performTextReplacement("#12ab34")
        compose.onNodeWithText("OK").performClick()
        compose.runOnUiThread { assertEquals("#12AB34", "#" + StyleDocument.hex(feature.configurator.controls.foreground!!)) }
        compose.onNodeWithText("Cancel").performClick()
        compose.runOnUiThread { assertFalse(feature.configurator.isOpen) }
    }
}
