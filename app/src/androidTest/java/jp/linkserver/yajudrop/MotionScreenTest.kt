package jp.linkserver.yajudrop

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.pyrite.theme.PyriteTheme
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.ui.MotionStage
import jp.linkserver.yajudrop.ui.PairButtons
import jp.linkserver.yajudrop.ui.ProgressScreen
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test

class MotionScreenTest {
    @get:Rule val rule = createComposeRule()
    private val source = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }
    private val cover = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
    private fun initial(action: Action, phase: Phase, percent: Int) = Frame(action, phase, "cover",
        original = source, cover = cover, bytes = percent.toLong(), total = 100,
        started = SystemClock.elapsedRealtime() - 3000)
    private fun render(frame: Frame, reduced: Boolean = false) {
        rule.setContent {
            PyriteTheme(dynamicColor = false) {
                MotionStage(frame, reduced, Modifier.size(260.dp, 170.dp).testTag("stage"))
            }
        }
    }

    @Test fun mosaicUsesBothSourcesAndDoesNotCrossfade() {
        render(initial(Action.ENCODE, Phase.ENCODE, 50))
        val pixels = rule.onNodeWithTag("stage").captureToImage().toPixelMap()
        var red = 0
        var blue = 0
        for (x in 3..16) for (y in 3..16) {
            val pixel = pixels[pixels.width * x / 20, pixels.height * y / 20]
            if (pixel.red > .95f && pixel.blue < .05f) red++
            if (pixel.blue > .95f && pixel.red < .05f) blue++
        }
        assertTrue("Red=$red, blue=$blue", red > 12 && blue > 12)
    }

    private fun assertHeight(action: Action, filled: Float, reduced: Boolean = false) {
        render(initial(action, Phase.TRANSFER, 25), reduced)
        val pixels = rule.onNodeWithTag("stage").captureToImage().toPixelMap()
        val blue = (0 until pixels.height).count { y ->
            val color = pixels[pixels.width / 2, y]
            color.blue > .95f && color.red < .05f
        }
        assertEquals(filled, blue.toFloat() / pixels.height, .04f)
    }

    @Test fun incomingQuarter() = assertHeight(Action.RECEIVE, .25f)
    @Test fun outgoingQuarter() = assertHeight(Action.SEND, .75f)
    @Test fun reducedMotionKeepsImageInFrame() = assertHeight(Action.SEND, 1f, true)

    @Test fun switchingRoutesMorphsTheButtonsAndHonorsReducedMotion() {
        var reduced by mutableStateOf(false)
        rule.setContent {
            PyriteTheme(dynamicColor = false) {
                var selected by remember { mutableIntStateOf(0) }
                PairButtons(listOf("LocalSend", "Nearby"), selected, reduced, network = true) { selected = it }
            }
        }
        val local = rule.onNodeWithText("LocalSend")
        val nearby = rule.onNodeWithText("Nearby")
        fun width() = nearby.fetchSemanticsNode().boundsInRoot.width
        val small = width()
        val large = local.fetchSemanticsNode().boundsInRoot.width
        assertTrue(small < large)
        rule.mainClock.autoAdvance = false
        try {
            nearby.performClick()
            rule.mainClock.advanceTimeBy(80)
            val intermediate = width()
            assertTrue("Width $small → $intermediate → $large", intermediate > small && intermediate < large)
            rule.mainClock.advanceTimeBy(1000)
            nearby.assertIsSelected()
            assertEquals(large, width(), 1f)
            rule.runOnUiThread { reduced = true }
            rule.mainClock.advanceTimeByFrame()
            local.performClick()
            rule.mainClock.advanceTimeBy(80)
            local.assertIsSelected()
            assertEquals(small, width(), 1f)
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    @Test fun decodingRevealsTheActualOriginal() {
        render(initial(Action.RECEIVE, Phase.DECODE, 100).copy(finished = true))
        val pixels = rule.onNodeWithTag("stage").captureToImage().toPixelMap()
        val color = pixels[pixels.width / 2, pixels.height / 2]
        assertTrue(color.red > .95f && color.blue < .05f)
    }

    @Test fun confirmationRequiredForFullProgressAndCancelTracksCommit() {
        val transfer = initial(Action.SEND, Phase.TRANSFER, 100)
        assertTrue(transfer.fraction < 1f)
        assertTrue(transfer.canCancel)
        assertFalse(transfer.copy(finished = true).canCancel)
        assertEquals(1f, transfer.copy(finished = true).fraction, 0f)
        assertFalse(transfer.copy(phase = Phase.SAVE).canCancel)
        assertTrue(transfer.copy(action = Action.RECEIVE, phase = Phase.SAVE).canCancel)
        assertFalse(transfer.copy(action = Action.RECEIVE, phase = Phase.COMMIT).canCancel)
    }

    @Test fun compactErrorScreenAllowsLargeFontsAndDarkTheme() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as YajuDrop
        val error = "ファイルを読み込めません"
        val frame = initial(Action.EXTRACT, Phase.FAILED, 0).copy(error = error, title = "長い名前".repeat(120))
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, 1.7f)) {
                PyriteTheme(darkTheme = true, dynamicColor = false) {
                    Box(Modifier.size(310.dp, 460.dp)) { ProgressScreen(app, frame, true) }
                }
            }
        }
        rule.onNodeWithText(error).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("閉じる").performScrollTo().assertHasClickAction().assertIsDisplayed()
    }
}
