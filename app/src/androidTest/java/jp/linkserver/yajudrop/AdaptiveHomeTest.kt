package jp.linkserver.yajudrop

import android.net.Uri
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.pyrite.theme.PyriteTheme
import jp.linkserver.yajudrop.data.FilePreview
import jp.linkserver.yajudrop.data.Preset
import jp.linkserver.yajudrop.data.Source
import jp.linkserver.yajudrop.session.Discovery
import jp.linkserver.yajudrop.session.Options
import jp.linkserver.yajudrop.transfer.Route
import jp.linkserver.yajudrop.ui.Home
import jp.linkserver.yajudrop.ui.Tab
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class AdaptiveHomeTest {
    @get:Rule val rule = createComposeRule()
    private val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as YajuDrop
    private var size by mutableStateOf(DpSize(1133.dp, 755.dp))
    private var selection by mutableStateOf(Selection())
    private var tab by mutableStateOf(Tab.SEND)
    private var restore by mutableStateOf(false)

    private fun render() {
        rule.setContent {
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size)) {
                PyriteTheme {
                    Home(app, Options(alias = "Test"), tab, selection, Discovery(Route.LAN, ready = true),
                        Discovery(Route.QUICK_SHARE), Discovery(Route.NEARBY),
                        extract = restore, access = null, tap = false, reduced = true,
                        updateAction = {}, openSettings = {}, onTab = { tab = it }, onExtract = { restore = it },
                        pick = {}, convertFiles = {}, search = {}, changeRoute = {})
                }
            }
        }
    }

    private fun bounds(tag: String) = rule.onNodeWithTag(tag).assertIsDisplayed().fetchSemanticsNode().boundsInRoot

    @Test fun widePortraitAndCompactLayouts() {
        render()
        assertTrue(bounds("navigation-rail").right <= bounds("source-pane").left)
        assertTrue(bounds("source-pane").right < bounds("actions-pane").left)
        fun allPresetsVisible() {
            Preset.entries.forEach { rule.onNodeWithContentDescription(app.getString(it.titleRes)).assertIsDisplayed() }
        }
        allPresetsVisible()
        size = DpSize(755.dp, 1133.dp)
        rule.onNodeWithTag("navigation-rail").assertIsDisplayed()
        rule.onNodeWithTag("actions-pane").assertDoesNotExist()
        allPresetsVisible()
        size = DpSize(390.dp, 790.dp)
        rule.onNodeWithTag("navigation-rail").assertDoesNotExist()
        val bottom = rule.onNodeWithText("転送").assertIsSelected().fetchSemanticsNode().boundsInRoot
        assertTrue(bottom.top > bounds("receiver-mark").bottom)
        rule.onNodeWithText("ファイルを選ぶ").assertIsDisplayed()
    }

    @Test fun previewAndDestinationsShareOneWindow() {
        val file = Source(Uri.EMPTY, "sample.txt", "text/plain", 0)
        selection = Selection(listOf(file), FilePreview.Generic)
        render()
        val preview = rule.onNodeWithText(file.name).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val target = rule.onNodeWithText("送信先").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertTrue(preview.right < target.left)
        assertTrue(target.bottom <= rule.onNodeWithText("男優").fetchSemanticsNode().boundsInRoot.top)
        rule.onNodeWithText("変換").performClick()
        rule.onNodeWithText("PNGに変換して保存").assertIsDisplayed()
        size = DpSize(420.dp, 660.dp)
        rule.onNodeWithText(file.name).assertIsDisplayed()
        rule.onNodeWithText("PNGに変換して保存").performScrollTo().assertIsDisplayed()
    }

    @Test fun conversionModeStaysInPlace() {
        tab = Tab.CONVERT
        render()
        val button = rule.onNodeWithText("元に戻す")
        val top = button.fetchSemanticsNode().boundsInRoot.top
        button.performClick()
        rule.onNodeWithText("PNGを選ぶ").assertIsDisplayed()
        rule.onNodeWithText("男優").assertDoesNotExist()
        assertTrue(kotlin.math.abs(button.fetchSemanticsNode().boundsInRoot.top - top) < 2f)
        rule.onNodeWithText("PNGに変換").performClick()
        rule.onNodeWithText("男優").assertIsDisplayed()
    }
}
