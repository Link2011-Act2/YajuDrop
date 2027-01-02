package jp.linkserver.yajudrop

import android.graphics.Bitmap
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties.ProgressBarRangeInfo
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.pyrite.theme.PyriteTheme
import jp.linkserver.yajudrop.data.FilePreview
import jp.linkserver.yajudrop.data.Preset
import jp.linkserver.yajudrop.session.*
import jp.linkserver.yajudrop.transfer.Route
import jp.linkserver.yajudrop.transfer.TransferLink
import jp.linkserver.yajudrop.transfer.TransferMedium
import jp.linkserver.yajudrop.ui.Approval
import jp.linkserver.yajudrop.ui.MotionStage
import jp.linkserver.yajudrop.ui.PairButtons
import jp.linkserver.yajudrop.ui.ProgressScreen
import jp.linkserver.yajudrop.ui.tileTime
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import kotlin.math.roundToInt

class MotionScreenTest {
    @get:Rule val rule = createComposeRule()
    @Test fun clipboardFitsMultipleLinesOrFallsBackWithoutTruncating() {
        var text by mutableStateOf("一行目\n二行目")
        rule.setContent {
            jp.linkserver.yajudrop.ui.ClipboardPreview(text, Modifier.size(240.dp, 140.dp))
        }
        rule.onNodeWithText(text).assertIsDisplayed()
        text = "あいうえお\n".repeat(30)
        rule.onNodeWithText("クリップボード").assertIsDisplayed()
        rule.onNodeWithText(text).assertDoesNotExist()
    }

    @Test fun receiverMarkUsesSvgColorsAndRotatesOnlyWhileEnabled() {
        var spinning by mutableStateOf(false)
        var dynamic by mutableStateOf(false)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            jp.linkserver.yajudrop.ui.ReceiverMark(spinning, dynamic, Modifier.size(120.dp).testTag("mark"))
        }
        fun palette(): List<androidx.compose.ui.graphics.Color> {
            rule.mainClock.advanceTimeByFrame()
            val pixels = rule.onNodeWithTag("mark").captureToImage().toPixelMap()
            val n = pixels.width
            return listOf(pixels[n / 4, n / 4], pixels[n * 3 / 4, n / 4],
                pixels[n / 2, n * 7 / 8], pixels[n / 2, n / 2])
        }
        val original = palette()
        assertEquals(listOf(0xFF979F9B, 0xFFC9BFB6, 0xFF3E343F, 0xFFA1736B)
            .map { androidx.compose.ui.graphics.Color(it) }, original)
        spinning = true
        rule.mainClock.advanceTimeBy(6000)
        assertNotEquals(original, palette())
        spinning = false
        assertEquals(original, palette())
        dynamic = true
        val themed = palette()
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            assertEquals(4, themed.distinct().size)
            assertTrue(original.zip(themed).all { (a, b) -> a != b })
        } else assertEquals(original, themed)
    }

    private val source = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }
    private val cover = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.BLUE) }
    private fun initial(action: Action, phase: Phase, percent: Int) = Frame(action, phase, "cover",
        original = FilePreview.Image(source), cover = cover, bytes = percent.toLong(), total = 100,
        started = SystemClock.elapsedRealtime() - 3000)
    private fun render(frame: Frame, reduced: Boolean = false) {
        rule.setContent {
            PyriteTheme(dynamicColor = false) {
                MotionStage(frame, reduced, Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 170.dp).testTag("stage"))
            }
        }
    }

    @Test fun collageShowsBothPhotosAndCountsRemainingFiles() {
        val collage = FilePreview.Collage(listOf(
            FilePreview.Collage.Tile("red.png", FilePreview.Image(source)),
            FilePreview.Collage.Tile("blue.png", FilePreview.Image(cover))
        ))
        render(initial(Action.SEND, Phase.CONNECT, 0).copy(original = collage, cover = null, count = 5))
        val pixels = rule.onNodeWithTag("stage").captureToImage().toPixelMap()
        assertEquals(androidx.compose.ui.graphics.Color.Red, pixels[pixels.width / 4, pixels.height / 2])
        assertEquals(androidx.compose.ui.graphics.Color.Blue, pixels[3 * pixels.width / 4, pixels.height / 2])
        rule.onNodeWithText("+3").assertIsDisplayed()
    }

    @Test fun clipboardOfferHidesTransportNameButKeepsPinAndNormalFiles() {
        var clipboard by mutableStateOf(true)
        rule.setContent {
            PyriteTheme(dynamicColor = false) {
                Approval("A", "0321", listOf("メッセージ.txt"), 22, "Quick Share", {}, {}, clipboard = clipboard)
            }
        }
        rule.onNodeWithText("クリップボード").assertDoesNotExist()
        rule.onNodeWithContentDescription("受信内容の詳細").performClick()
        rule.onNodeWithText("クリップボード").assertIsDisplayed()
        rule.onNodeWithText("0321").assertIsDisplayed()
        rule.onNodeWithText("メッセージ.txt").assertDoesNotExist()
        rule.runOnIdle { clipboard = false }
        rule.onNodeWithText("メッセージ.txt").assertIsDisplayed()
        rule.onNodeWithText("クリップボード").assertDoesNotExist()
    }

    @Test fun verificationDefaultsToIconsAndDoesNotAcceptTheOffer() {
        val code = "0123456789ABCDEF".repeat(8)
        var decided = false
        rule.setContent {
            PyriteTheme(dynamicColor = false) {
                Approval("Phone", null, listOf("test.pdf"), 512L, "LocalSend", { decided = true },
                    { decided = true }, verification = code)
            }
        }
        rule.onNodeWithText("検証").performClick()
        rule.onNodeWithText("アイコン").assertIsSelected()
        rule.onNodeWithText(code).assertDoesNotExist()
        rule.onNodeWithText("テキスト").performClick()
        rule.onNodeWithText(code).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("閉じる").performClick()
        rule.onNodeWithText("受信").assertIsDisplayed()
        rule.runOnIdle { assertFalse(decided) }
    }

    @Test fun bundleDetailsDistinguishOriginalNamesFromTheWrapper() {
        val wrapper = "YajuDrop-abcdef12.png"
        var originals by mutableStateOf(emptyList<String>())
        rule.setContent {
            PyriteTheme(dynamicColor = false) {
                Approval("Phone", null, listOf(wrapper), 5432L, null, {}, {}, yaju = true, originalNames = originals)
            }
        }
        rule.onNodeWithContentDescription("受信内容の詳細").performClick()
        rule.onNodeWithText("1個のファイル", substring = true).assertDoesNotExist()
        rule.onNodeWithText(wrapper).assertDoesNotExist()
        rule.runOnIdle { originals = listOf(wrapper, "写真.jpg", "写真.jpg") }
        rule.onNodeWithText("3個のファイル", substring = true).assertIsDisplayed()
        rule.onNodeWithText(wrapper).performScrollTo().assertIsDisplayed()
        rule.onAllNodesWithText("写真.jpg").assertCountEquals(2)
    }

    @Test fun inspectingDestinationDoesNotSend() {
        var sent = false
        val peer = jp.linkserver.yajudrop.transfer.Peer(Route.LAN, "Phone", "192.0.2.1", 53317)
        rule.setContent {
            PyriteTheme(dynamicColor = false) {
                jp.linkserver.yajudrop.ui.DestinationCard(peer) { sent = true }
            }
        }
        rule.onNodeWithText(peer.address, substring = true).assertDoesNotExist()
        rule.onNodeWithContentDescription("端末の詳細").performClick()
        rule.onNodeWithText(peer.address, substring = true).assertIsDisplayed()
        rule.onNodeWithText("閉じる").performClick()
        rule.runOnIdle { assertFalse(sent) }
        rule.onNodeWithText(peer.alias).performClick()
        rule.runOnIdle { assertTrue(sent) }
    }

    @Test fun receiverCanReviewEveryAttachmentBeforeDeciding() {
        val title = "手続き".repeat(45) + ".pdf\u202egnp.apk"
        val files = listOf("a.xlsx", "b.pdf", "c.txt", title, "final.zip")
        var decision: Boolean? = null
        rule.setContent {
            PyriteTheme(dynamicColor = false) {
                Approval("YajuDrop", "0321", files, 12345, "Quick Share",
                    { decision = true }, { decision = false })
            }
        }
        rule.onNodeWithText("0321").assertIsDisplayed()
        rule.onNodeWithText("a.xlsx").assertDoesNotExist()
        rule.onNodeWithContentDescription("受信内容の詳細").performClick()
        rule.onNodeWithText("final.zip").assertDoesNotExist()
        rule.onNodeWithText("残り2件を表示").performScrollTo().performClick()
        rule.onNodeWithText(title.replace('\u202e', '_')).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("final.zip").performScrollTo().assertIsDisplayed()
        assertNull(decision)
        rule.onNodeWithText("拒否").performClick()
        rule.runOnIdle { assertEquals(false, decision) }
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

    @Test fun resizingAndReversingRebuildsTheMosaic() {
        var frame by mutableStateOf(initial(Action.ENCODE, Phase.ENCODE, 50))
        rule.setContent {
            PyriteTheme(dynamicColor = false) {
                MotionStage(frame, false, Modifier.sizeIn(maxWidth = 260.dp, maxHeight = 220.dp).testTag("grid"))
            }
        }
        val stage = rule.onNodeWithTag("grid")
        for (reverse in listOf(false, true)) {
            for (width in listOf(32, 60, 24)) {
                val blue = Bitmap.createBitmap(width, 32, Bitmap.Config.ARGB_8888)
                    .apply { eraseColor(android.graphics.Color.BLUE) }
                rule.runOnUiThread {
                    frame = frame.copy(cover = blue, action = if (reverse) Action.RECEIVE else Action.ENCODE,
                        phase = if (reverse) Phase.DECODE else Phase.ENCODE)
                }
                val pixels = stage.captureToImage().toPixelMap()
                val rows = (13f * pixels.height / pixels.width).roundToInt().coerceIn(5, 16)
                // Compare the hue at every interior tile, outside the rounded frame corners.
                for (row in 1 until rows - 1) for (col in 1..11) {
                    val color = pixels[(2 * col + 1) * pixels.width / 26, (2 * row + 1) * pixels.height / (2 * rows)]
                    val delay = tileTime(col, row, 13, rows)
                    val start = if (reverse) .77f - delay else delay
                    val switched = (.5f - start) / .23f >= .5f
                    assertEquals("reverse=$reverse width=$width tile=$col,$row",
                        switched != reverse, color.blue > color.red)
                }
            }
        }
    }

    private fun assertHeight(action: Action, filled: Float, reduced: Boolean = false) {
        render(initial(action, Phase.TRANSFER, 25), reduced)
        val pixels = rule.onNodeWithTag("stage").captureToImage().toPixelMap()
        assertEquals(cover.width.toFloat() / cover.height, pixels.width.toFloat() / pixels.height, .005f)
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
                PairButtons(listOf("LocalSend", "Quick Share"), selected, reduced, network = true) { selected = it }
            }
        }
        val local = rule.onNodeWithText("LocalSend")
        val quick = rule.onNodeWithText("Quick Share")
        fun width() = quick.fetchSemanticsNode().boundsInRoot.width
        val small = width()
        val large = local.fetchSemanticsNode().boundsInRoot.width
        assertTrue(small < large)
        rule.mainClock.autoAdvance = false
        try {
            quick.performClick()
            rule.mainClock.advanceTimeBy(80)
            val intermediate = width()
            assertTrue("Width $small → $intermediate → $large", intermediate > small && intermediate < large)
            rule.mainClock.advanceTimeBy(1000)
            quick.assertIsSelected()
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

    @Test fun bothRoutesAnimateAndRemainSelectableWithLargeText() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val labels = Route.entries.map { context.getString(it.titleRes) }
        var large by mutableStateOf(false)
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density,
                if (large) 1.8f else 1f)) {
                PyriteTheme(darkTheme = large, dynamicColor = false) {
                    var selected by remember { mutableIntStateOf(0) }
                    Box(Modifier.width(if (large) 280.dp else 320.dp)) {
                        PairButtons(labels, selected, reduced = large, network = true) { selected = it }
                    }
                }
            }
        }
        fun mode(route: Route) = rule.onNode(hasText(context.getString(route.titleRes)) and isSelectable())
        fun bounds(route: Route) = mode(route).fetchSemanticsNode().boundsInRoot
        val small = bounds(Route.QUICK_SHARE).width
        val big = bounds(Route.LAN).width
        assertTrue(small < big)
        rule.mainClock.autoAdvance = false
        try {
            mode(Route.QUICK_SHARE).performClick()
            rule.mainClock.advanceTimeBy(80)
            val moving = bounds(Route.QUICK_SHARE).width
            assertTrue(moving > small && moving < big)
            rule.mainClock.advanceTimeBy(1000)
            mode(Route.QUICK_SHARE).assertIsSelected()
            assertEquals(big, bounds(Route.QUICK_SHARE).width, 2f)
        } finally {
            rule.mainClock.autoAdvance = true
        }
        rule.runOnUiThread { large = true }
        assertTrue(bounds(Route.LAN).bottom <= bounds(Route.QUICK_SHARE).top)
        Route.entries.forEach { mode(it).assertIsDisplayed().performClick().assertIsSelected() }
    }

    @Test fun knownCoverAtZeroStillShowsAnActivityIndicator() {
        render(initial(Action.RECEIVE, Phase.TRANSFER, 0))
        val pixels = rule.onNodeWithTag("stage").captureToImage().toPixelMap()
        val background = pixels[pixels.width / 8, pixels.height / 2]
        val middle = pixels[pixels.width / 2, pixels.height / 2]
        assertNotEquals("The receiver appears blank", background, middle)
        assertFalse("The cover moved before the first byte", middle.blue > .95f && middle.green < .05f)
    }

    @Test fun unidentifiedIncomingFileDoesNotShowAnAssumedPreset() {
        var frame by mutableStateOf(initial(Action.RECEIVE, Phase.TRANSFER, 80)
            .copy(cover = null, original = null, title = "表.xlsx", route = Route.QUICK_SHARE))
        rule.setContent {
            PyriteTheme(dynamicColor = false) {
                MotionStage(frame, false, Modifier.widthIn(max = 220.dp).testTag("stage"))
            }
        }
        rule.onNodeWithText("XLSX ファイル").assertIsDisplayed()
        rule.runOnUiThread { frame = frame.copy(cover = cover) }
        rule.onNodeWithText("XLSX ファイル").assertDoesNotExist()
        val pixels = rule.onNodeWithTag("stage").captureToImage().toPixelMap()
        val center = pixels[pixels.width / 2, pixels.height / 2]
        assertTrue(center.blue > .95f && center.green < .05f && center.red < .05f)
    }

    @Test fun fileTypeLabelTurnsIntoTheCoverAndBack() {
        var frame by mutableStateOf(initial(Action.SEND, Phase.ENCODE, 0).copy(
            original = FilePreview.Generic, title = "売上.xlsx"
        ))
        rule.setContent {
            PyriteTheme(darkTheme = true, dynamicColor = false) {
                MotionStage(frame, false, Modifier.widthIn(max = 220.dp).testTag("stage"))
            }
        }
        val stage = rule.onNodeWithTag("stage")
        fun blueFraction(): Float {
            val pixels = stage.captureToImage().toPixelMap()
            var blue = 0
            for (x in 2..17) for (y in 2..17) {
                val pixel = pixels[pixels.width * x / 20, pixels.height * y / 20]
                if (pixel.blue > .95f && pixel.red < .05f) blue++
            }
            return blue / 256f
        }
        rule.onNodeWithText("XLSX ファイル").assertIsDisplayed()
        assertEquals(0f, blueFraction(), .01f)
        rule.runOnUiThread { frame = frame.copy(bytes = 50) }
        assertTrue(blueFraction() in 0.15f..0.85f)
        rule.runOnUiThread { frame = frame.copy(bytes = 100, finished = true) }
        assertEquals(1f, blueFraction(), .01f)
        rule.runOnUiThread { frame = frame.copy(action = Action.RECEIVE, phase = Phase.DECODE) }
        assertEquals(0f, blueFraction(), .01f)
        rule.onNodeWithText("XLSX ファイル").assertIsDisplayed()
    }

    @Test fun allCoversFillTheirFrameFromPreparationToLanding() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        var frame by mutableStateOf(initial(Action.SEND, Phase.PREPARE, 0))
        var narrow by mutableStateOf(false)
        rule.setContent {
            PyriteTheme(dynamicColor = false) {
                Box(Modifier.size(if (narrow) 185.dp else 280.dp, 205.dp)) {
                    MotionStage(frame, reduced = true, modifier = Modifier.testTag("cover"))
                }
            }
        }
        val stage = rule.onNodeWithTag("cover")
        for (preset in Preset.entries) {
            val bitmap = preset.image(context)
            val ratio = bitmap.width.toFloat() / bitmap.height
            val solid = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888)
            solid.eraseColor(android.graphics.Color.BLUE)
            for (compact in listOf(false, true)) {
                rule.runOnUiThread {
                    narrow = compact
                    frame = initial(Action.SEND, Phase.PREPARE, 0).copy(cover = null, outgoingCover = preset)
                }
                val prepared = stage.fetchSemanticsNode().size
                assertEquals(preset.id, ratio * prepared.height, prepared.width.toFloat(), 1f)
                for ((action, phase) in listOf(Action.SEND to Phase.ENCODE, Action.SEND to Phase.TRANSFER,
                    Action.RECEIVE to Phase.TRANSFER, Action.ENCODE to Phase.DONE)) {
                    rule.runOnUiThread {
                        frame = initial(action, phase, 100).copy(cover = solid, finished = true)
                    }
                    assertEquals(preset.id, prepared, stage.fetchSemanticsNode().size)
                }
                val pixels = stage.captureToImage().toPixelMap()
                val x = pixels.width / 2
                val y = pixels.height / 2
                listOf(pixels[x / 10, y], pixels[pixels.width - x / 10, y],
                    pixels[x, y / 10], pixels[x, pixels.height - y / 10]).forEach {
                    assertTrue(preset.id, it.blue > .98f && it.green < .02f && it.red < .02f)
                }
            }
        }
    }

    @Test fun senderShowsPinInlineUntilReceiverAccepts() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as YajuDrop
        var frame by mutableStateOf(Frame(Action.SEND, Phase.APPROVAL, "sample.pdf", pairingCode = "0321"))
        rule.setContent { PyriteTheme(dynamicColor = false) { ProgressScreen(app, frame, true) } }
        rule.onNodeWithText("PIN: 0321").assertIsDisplayed()
        rule.onNodeWithText("相手と合っているか確認してください").assertIsDisplayed()
        rule.onNodeWithText("相手を確認").assertDoesNotExist()
        rule.onNode(hasText("送信") and hasClickAction()).assertDoesNotExist()
        rule.onNodeWithText("キャンセル").assertIsDisplayed()
        rule.runOnIdle { frame = initial(Action.SEND, Phase.TRANSFER, 42) }
        rule.onNodeWithText("PIN: 0321").assertDoesNotExist()
        rule.onNodeWithText("42%").assertIsDisplayed()
    }

    @Test fun progressFollowsSamplesWithoutPredictingCompletionOrCarryingOver() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as YajuDrop
        var frame by mutableStateOf(initial(Action.SEND, Phase.TRANSFER, 0))
        var reduced by mutableStateOf(false)
        rule.setContent { PyriteTheme(dynamicColor = false) { ProgressScreen(app, frame, reduced) } }
        rule.onNodeWithText("0%").assertExists()
        rule.mainClock.autoAdvance = false
        fun sample(bytes: Long, advance: Long): Float {
            rule.runOnUiThread { frame = frame.copy(bytes = bytes) }
            rule.mainClock.advanceTimeBy(advance)
            val bar = rule.onNode(SemanticsMatcher.keyIsDefined(ProgressBarRangeInfo)).fetchSemanticsNode()
            return bar.config[ProgressBarRangeInfo].current
        }
        try {
            val first = sample(53, 80)
            assertTrue(first > 0 && first < .53f)
            val next = sample(60, 64)
            assertTrue(next > first && next < .60f)
            rule.onNodeWithText("60%").assertDoesNotExist()
            assertEquals(.60f, sample(60, 600), .0001f)
            rule.onNodeWithText("60%").assertExists()
            assertEquals(.99f, sample(100, 1000), .0001f)
            rule.onNodeWithText("99%").assertExists()
            rule.runOnUiThread { frame = frame.copy(finished = true) }
            rule.mainClock.advanceTimeBy(500)
            rule.onNodeWithText("100%").assertExists()
            rule.runOnUiThread { frame = frame.copy(phase = Phase.SAVE, finished = false, bytes = 3) }
            rule.mainClock.advanceTimeByFrame()
            rule.onNodeWithText("3%").assertExists()
            rule.runOnUiThread { reduced = true }
            assertEquals(.53f, sample(53, 32), .0001f)
            rule.onNodeWithText("53%").assertExists()
        } finally {
            rule.mainClock.autoAdvance = true
        }
    }

    @Test fun diagnosticsFollowTheActiveTransferAndLeaveCancelReachable() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as YajuDrop
        var enabled by mutableStateOf(false)
        var frame by mutableStateOf(initial(Action.SEND, Phase.TRANSFER, 35).copy(
            route = Route.NEARBY, transferLink = TransferLink(TransferMedium.BLE)))
        rule.setContent {
            PyriteTheme(dynamicColor = false) {
                Box(Modifier.size(340.dp, 510.dp)) { ProgressScreen(app, frame, true, enabled) }
            }
        }
        rule.onNodeWithText("BLE", substring = true).assertDoesNotExist()
        rule.runOnIdle { enabled = true }
        rule.onNodeWithText("BLE", substring = true).assertIsDisplayed()
        rule.runOnIdle {
            frame = frame.copy(transferLink = TransferLink(TransferMedium.DIRECT, 5500, false, groupOwner = true))
        }
        rule.onNodeWithText("Wi-Fi Direct · 親機 · IPv4", substring = true).assertIsDisplayed()
        rule.runOnIdle { frame = frame.copy(transferLink = frame.transferLink!!.copy(groupOwner = false)) }
        val panel = rule.onNodeWithText("Wi-Fi Direct · 子機 · IPv4\n5500 MHz · ch 100 · 幅", substring = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val cancel = rule.onNodeWithText("キャンセル").assertIsDisplayed().assertHasClickAction()
            .fetchSemanticsNode().boundsInRoot
        assertTrue(panel.top >= cancel.bottom)
        assertTrue(panel.right > cancel.center.x && panel.right <= cancel.right)
        rule.runOnIdle { frame = frame.copy(phase = Phase.VERIFY) }
        rule.onNodeWithText("5500 MHz", substring = true).assertDoesNotExist()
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

    @Test fun artworkStaysAnchoredAcrossPinProgressAndScrolling() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as YajuDrop
        val start = initial(Action.SEND, Phase.CONNECT, 0).copy(total = 0)
        var frame by mutableStateOf(start)
        rule.setContent {
            PyriteTheme(dynamicColor = false) {
                Box(Modifier.size(340.dp, 510.dp)) { ProgressScreen(app, frame, true) }
            }
        }
        fun bounds() = rule.onNodeWithContentDescription(app.getString(frame.statusRes)).fetchSemanticsNode().boundsInRoot
        val anchor = bounds()
        assertTrue(anchor.height > 0)
        rule.runOnIdle { frame = start.copy(phase = Phase.APPROVAL, pairingCode = "0321") }
        assertEquals(anchor, bounds())
        rule.runOnIdle {
            frame = start.copy(phase = Phase.TRANSFER, title = "長い名前".repeat(25), peer = "宛先",
                total = 100_000_000, bytes = 5_000_000, speed = 1_000_000, measuredAt = SystemClock.elapsedRealtime())
        }
        assertEquals(anchor, bounds())
        rule.onNodeWithText("宛先").performScrollTo().assertIsDisplayed()
        assertEquals(anchor, bounds())
        rule.runOnIdle { frame = frame.copy(speed = 0, peer = null, title = "x") }
        assertEquals(anchor, bounds())
    }

    @Test fun cancelStaysVisibleWithLongTitlesAndAnEstimate() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as YajuDrop
        val now = SystemClock.elapsedRealtime()
        val frame = initial(Action.SEND, Phase.ENCODE, 47).copy(
            title = "長いファイル名".repeat(12) + ".bin", count = 3, peer = "受信する端末",
            bytes = 2_030_000_000L, total = 4_294_967_330L, speed = 70_000_000L,
            started = now - 30_000L, measuredAt = now, route = Route.QUICK_SHARE,
        )
        var large by mutableStateOf(false)
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, if (large) 1.7f else 1f)) {
                PyriteTheme(dynamicColor = false) {
                    Box(Modifier.size(340.dp, if (large) 470.dp else 720.dp)) { ProgressScreen(app, frame, true) }
                }
            }
        }
        fun checkButton() {
            val button = rule.onNodeWithText("キャンセル").assertIsDisplayed().assertHasClickAction().fetchSemanticsNode()
            assertEquals(button.size.height, button.boundsInRoot.height.roundToInt())
        }
        checkButton()
        rule.onNodeWithText("残り約33秒").assertIsDisplayed()
        rule.onNodeWithText("受信する端末").assertIsDisplayed()
        rule.runOnIdle { large = true }
        checkButton()
        rule.onNodeWithText("受信する端末").performScrollTo().assertIsDisplayed()
        checkButton()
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
