package jp.linkserver.yajudrop

import androidx.compose.ui.test.*
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import jp.linkserver.yajudrop.data.*
import jp.linkserver.yajudrop.session.*
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class ScreenTest {
    @get:Rule val rule = createAndroidComposeRule<MainActivity>()
    private val app get() = rule.activity.application as YajuDrop

    @Test fun pairedLogoMovie() {
        val side = androidx.test.platform.app.InstrumentationRegistry.getArguments().getString("movieSide")
        Assume.assumeTrue(side == "drive" || side == "follow" || side == "solo")
        if (side != "solo") rule.waitUntil(20_000) { app.hub.nearbyState.value.peers.any { it.direct } }
        if (side != "follow") {
            val unlocked = app.prefs.calibrationUnlocked.value
            Thread.sleep(2_000)
            val mark = rule.onNodeWithTag("receiver-mark").assertIsDisplayed()
            mark.performTouchInput {
                fun point(id: Int) = center.copy(x = width * if (id == 0) .32f else .68f)
                down(0, point(0))
                repeat(17) {
                    val other = (it + 1) % 2
                    advanceEventTime(40)
                    down(other, point(other))
                    advanceEventTime(20)
                    up(it % 2)
                }
                advanceEventTime(40)
                up(1)
            }
            rule.onNodeWithTag("logo-movie").assertDoesNotExist()
            assertEquals(unlocked, app.prefs.calibrationUnlocked.value)
            mark.performTouchInput { click() }
        }
        rule.waitUntil(12_000) { rule.onAllNodesWithTag("logo-movie").fetchSemanticsNodes().isNotEmpty() }
        if (side == "drive") {
            rule.onNodeWithTag("logo-movie").performTouchInput {
                repeat(5) {
                    click()
                    advanceEventTime(80)
                }
            }
            rule.onNodeWithTag("logo-movie").assertIsDisplayed()
        }
        // Keep advancing Compose while the actual BLE and playback clocks run.
        val start = android.os.SystemClock.elapsedRealtime()
        rule.waitUntil(8_000) { android.os.SystemClock.elapsedRealtime() - start > 6_000 }
        assertTrue(app.prefs.calibrationUnlocked.value)
        assertTrue(Preferences(app).calibrationUnlocked.value)
        rule.onNodeWithTag("logo-movie").assertIsDisplayed().performTouchInput { click() }
        androidx.test.espresso.Espresso.pressBack()
        rule.onNodeWithTag("logo-movie").assertIsDisplayed()
        rule.waitUntil(30_000) { rule.onAllNodesWithTag("logo-movie").fetchSemanticsNodes().isEmpty() }
        assertTrue(android.os.SystemClock.elapsedRealtime() - start > 26_000)
        rule.onNodeWithTag("receiver-mark").assertIsDisplayed()
    }

    @Test fun pairedLogoGesture() {
        val registry = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val args = androidx.test.platform.app.InstrumentationRegistry.getArguments()
        val side = args.getString("logoSide")
        Assume.assumeTrue(side == "drive" || side == "follow")
        rule.waitUntil(20_000) { app.logo.value.synced }
        val turns = args.getString("logoTurns", "1").toInt()
        repeat(turns) { turn ->
            val before = app.logo.value
            val mark = rule.onNodeWithTag("receiver-mark").assertIsDisplayed()
            if (side == "drive") {
                Thread.sleep(3200)
                mark.performTouchInput {
                    down(centerRight - androidx.compose.ui.geometry.Offset(width * .12f, 0f))
                    advanceEventTime(800)
                    moveTo(centerRight - androidx.compose.ui.geometry.Offset(width * .12f, 0f))
                }
                repeat(24) { step ->
                    val theta = (if (turn % 2 == 0) Math.PI else -Math.PI) * (step + 1) / 24
                    mark.performTouchInput {
                        moveTo(center + androidx.compose.ui.geometry.Offset(kotlin.math.cos(theta).toFloat(),
                            kotlin.math.sin(theta).toFloat()) * (width * .38f), 60)
                    }
                    // Let the real BLE controller transmit between batches of simulated events.
                    Thread.sleep(60)
                }
                mark.performTouchInput { up() }
            }
            rule.waitUntil(15000) { app.logo.value != before }
            val now = android.os.SystemClock.elapsedRealtime()
            val change = (app.logo.value.degrees(now) - before.degrees(now)).mod(360f)
            // Allow late advertisements and the follower animation to settle. Compare
            // the resulting monotonic phase across devices, independent of reporting time.
            rule.waitUntil(3500) { android.os.SystemClock.elapsedRealtime() - now >= 2400 }
            val origin = app.logo.value.origin.mod(LogoPhase.PERIOD)
            registry.sendStatus(2, android.os.Bundle().apply {
                putString("sample", "angleChange=$change turn=$turn originMs=$origin")
            })
            assertTrue(change in 110f..200f)
        }
    }

    @Test fun coverStripFollowsEachImageWithNoSpacersInsideTheFrame() {
        val prefs = app.prefs
        val old = prefs.options.value
        try {
            for (preset in Preset.entries) {
                if (rule.onAllNodesWithContentDescription(app.getString(preset.titleRes)).fetchSemanticsNodes().isEmpty()) {
                    rule.onNode(hasScrollToIndexAction()).performScrollToIndex(preset.ordinal)
                }
                val button = rule.onNodeWithContentDescription(app.getString(preset.titleRes))
                button.performClick().assertIsSelected()
                val size = button.fetchSemanticsNode().size
                assertEquals(preset.id, size.height * preset.aspectRatio, size.width.toFloat(), 1f)
            }
        } finally {
            rule.runOnUiThread { prefs.update(old) }
        }
    }

    @Test fun selectedActorFollowsAcrossTabs() {
        val prefs = app.prefs
        val old = prefs.options.value
        fun choose(preset: Preset) {
            if (rule.onAllNodesWithContentDescription(app.getString(preset.titleRes)).fetchSemanticsNodes().isEmpty()) {
                rule.onNode(hasScrollToIndexAction()).performScrollToIndex(preset.ordinal)
            }
            rule.onNodeWithContentDescription(app.getString(preset.titleRes)).performClick()
        }
        try {
            choose(Preset.AKIRA)
            rule.onNodeWithText("変換").performClick()
            choose(Preset.YAJU)
            rule.onNodeWithText("転送").performClick()
            rule.onNodeWithContentDescription(app.getString(Preset.YAJU.titleRes))
                .performScrollTo().assertIsSelected().assertIsDisplayed()
        } finally {
            rule.runOnUiThread { prefs.update(old) }
        }
    }

    @Test fun selectionOffersMediaDocumentsAndClipboard() {
        rule.onNodeWithText("ファイルを選ぶ").performClick()
        rule.onNodeWithText("写真・動画を選ぶ").assertIsDisplayed()
        rule.onNodeWithText("クリップボードから貼り付け").assertIsDisplayed()
        rule.onAllNodesWithText("ファイルを選ぶ").onLast().assertIsDisplayed()
    }

    @Test fun pastedTextStagesAsUtf8WithoutReadingSystemClipboard() {
        val text = "こんにちは\nhttps://example.org/"
        val dir = File(app.cacheDir, UUID.randomUUID().toString()).apply { mkdirs() }
        try {
            rule.runOnUiThread { app.paste(android.content.ClipData.newPlainText(null, text)) }
            rule.waitUntil(5000) { app.files.value.sources.isNotEmpty() }
            val sources = app.files.value.sources
            assertEquals("text/plain", sources.single().mime)
            val part = Storage(app).stage(sources, dir) { _, _ -> }.single()
            assertArrayEquals(text.encodeToByteArray(), part.file.readBytes())
        } finally {
            rule.runOnUiThread { app.clearSelection() }
            dir.deleteRecursively()
        }
    }

    @Test fun editDeviceNameFromTransfer() {
        val prefs = app.prefs
        val old = prefs.options.value
        val name = "Test-" + UUID.randomUUID().toString().take(6)
        try {
            rule.onNodeWithText(old.alias).performClick()
            rule.onNode(hasSetTextAction()).performTextReplacement("   ")
            rule.onNodeWithText("保存").assertIsNotEnabled()
            rule.onNodeWithText("キャンセル").performClick()
            rule.onNodeWithText(old.alias).performClick()
            rule.onNode(hasSetTextAction()).performTextReplacement(" $name ")
            rule.onNodeWithText("保存").performClick()
            rule.onNodeWithText(name).assertIsDisplayed()
            assertEquals(name, Preferences(app).options.value.alias)
            rule.onNodeWithContentDescription("設定").performClick()
            rule.onNodeWithText("端末名").performScrollTo().performClick()
            rule.onNode(hasSetTextAction()).assertTextEquals(name)
        } finally {
            rule.runOnUiThread { prefs.update(old) }
        }
    }

    @Test fun historySwitchIsSharedAndPreservesEntries() {
        val prefs = app.prefs
        val old = prefs.options.value
        val entries = prefs.records.value
        try {
            rule.onNodeWithText("履歴").performClick()
            rule.onNodeWithText("履歴を残す").assertIsDisplayed().performClick()
            assertEquals(!old.history, Preferences(app).options.value.history)
            rule.onNodeWithContentDescription("設定").performClick()
            val toggle = rule.onNodeWithText("履歴を残す").performScrollTo()
            if (old.history) toggle.assertIsOff() else toggle.assertIsOn()
            toggle.performClick()
            rule.onNodeWithContentDescription("戻る").performClick()
            val inTab = rule.onNodeWithText("履歴を残す")
            if (old.history) inTab.assertIsOn() else inTab.assertIsOff()
            assertEquals(old.history, Preferences(app).options.value.history)
            assertEquals(entries, prefs.records.value)
        } finally {
            rule.runOnUiThread { prefs.update(old) }
        }
    }

    @Test fun updateNotificationOpensOverviewAndReturnsHome() {
        val activity = rule.activity
        rule.runOnUiThread {
            activity.startActivity(android.content.Intent(activity, MainActivity::class.java)
                .setAction(jp.linkserver.yajudrop.update.ApkUpdateProfile.ACTION_VIEW_TRANSFER)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP or android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP))
        }
        rule.waitUntil(5000) { rule.onAllNodesWithText("アプリの更新").fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithText("アプリの更新").assertIsDisplayed()
        rule.onNodeWithContentDescription(activity.getString(R.string.goldy_update_back)).performClick()
        rule.onNodeWithText("ファイルを選ぶ").assertIsDisplayed()
    }

    @Test fun checkUpdatesInsideAbout() {
        rule.onNodeWithContentDescription("設定").performClick()
        rule.onNodeWithText("YajuDropについて").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("アップデート").assertDoesNotExist()
        rule.onNodeWithText("YajuDropについて").performClick()
        val model = rule.activity.updates
        val download = rule.activity.updateDownload
        rule.waitUntil(40_000) {
            !download.state.value.restoring && !model.state.value.checking && model.state.value.lastOutcome != null
        }
        rule.onNodeWithText("アップデート").performScrollTo().assertIsDisplayed()
        if (model.state.value.availableUpdate == null && !download.state.value.hasTransfer) {
            rule.onNodeWithText("アップデートを確認").performScrollTo().performClick()
        }
        rule.activityRule.scenario.recreate()
        rule.waitForIdle()
        assertSame(model, rule.activity.updates)
        rule.waitUntil(40_000) { !model.state.value.checking }
        rule.onNodeWithText("アップデート").performScrollTo().assertIsDisplayed()
        rule.onNodeWithContentDescription("戻る").performClick()
        rule.onNodeWithText("YajuDropについて").performScrollTo().assertIsDisplayed()
    }

    @Test fun openSourceLicensesAndBack() {
        rule.onNodeWithContentDescription("設定").performClick()
        rule.onNodeWithText("YajuDropについて").performScrollTo().performClick()
        rule.onNodeWithText("ライセンス一覧を表示").performScrollTo().performClick()
        rule.waitUntil(5_000) { rule.onAllNodesWithText("本文を表示").fetchSemanticsNodes().isNotEmpty() }
        rule.onAllNodesWithText("URLを開く").onFirst().assertIsEnabled()
        rule.onAllNodesWithText("本文を表示").onFirst().performClick()
        rule.onNodeWithText("Apache License", substring = true).assertIsDisplayed()
            .assert(hasText("END OF TERMS AND CONDITIONS", substring = true))
        rule.onNodeWithText(app.getString(android.R.string.ok)).performClick()
        rule.onNodeWithContentDescription("戻る").performClick()
        rule.onNodeWithText("ライセンス一覧を表示").performScrollTo().assertIsDisplayed()
    }

    @Test fun quickShareIsAutomaticAndDeveloperModeIsInternalOnly() {
        rule.onNodeWithContentDescription("設定").performClick()
        rule.onNodeWithText("端末名").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Quick Shareの通信方式").assertDoesNotExist()
        assertEquals(QuickBackend.AUTO, app.prefs.options.value.quickBackendForTest)
        val developer = rule.onNodeWithText(app.getString(R.string.developer_mode))
        if (BuildConfig.VERSION_NAME.endsWith("-IntDev")) {
            developer.performScrollTo().assertIsDisplayed()
        } else {
            developer.assertDoesNotExist()
            assertFalse(app.prefs.options.value.developerMode)
        }
    }

    @Test fun tabsSettingsAndBack() {
        rule.onNodeWithText("ファイルを選ぶ").assertIsDisplayed()
        rule.onNodeWithText("変換").performClick()
        rule.onNodeWithText("元に戻す").performClick()
        rule.onNodeWithText("PNGを選ぶ").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("履歴").performClick()
        rule.onNodeWithContentDescription("設定").performClick()
        for (title in listOf("送信方法を自動で選ぶ", "男優", "受信ファイルの保存先", "Nearby・Quick Share",
            "テーマ", "ダイナミックカラー", "動きを減らす", "外観")) {
            rule.onNodeWithText(title).assertDoesNotExist()
        }
        rule.onNodeWithText("受信した男優も保存").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("YajuDropについて").performScrollTo().performClick()
        rule.onNodeWithText("チャネル").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText(BuildConfig.VERSION_NAME.substringAfter('-', "Stable")).assertIsDisplayed()
        rule.onNodeWithText("v" + BuildConfig.VERSION_NAME.substringBefore('-')).performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("コードネーム").assertDoesNotExist()
        rule.onNodeWithText("近くの端末へ", substring = true).assertDoesNotExist()
        rule.onNodeWithText("PNGへの格納は", substring = true).assertDoesNotExist()
        rule.onNode(hasText("LocalSend") and hasClickAction()).performScrollTo().assertIsDisplayed()
        for (project in listOf("Project Pyrite", "Trickuild", "Goldy")) {
            rule.onNodeWithText(project, substring = true).assertDoesNotExist()
        }
        rule.onNodeWithContentDescription("戻る").performClick()
        rule.onNodeWithText("端末名").performScrollTo().assertIsDisplayed()
    }

    @Test fun themesAndSelectedCoverRemainAccessible() {
        val application = app
        val prefs = application.prefs
        val old = prefs.options.value
        try {
            fun render(theme: Appearance, dynamic: Boolean): Float {
                rule.runOnUiThread {
                    prefs.update(old.copy(theme = theme, dynamic = dynamic, preset = Preset.YAJU))
                }
                rule.waitForIdle()
                rule.onNodeWithContentDescription("設定").assertHasClickAction()
                rule.onNodeWithContentDescription(app.getString(Preset.YAJU.titleRes)).assertIsSelected()
                val screen = rule.onRoot().captureToImage().toPixelMap()
                return screen[4, screen.height / 2].luminance()
            }
            assertTrue(render(Appearance.LIGHT, false) > render(Appearance.DARK, false))
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                assertTrue(render(Appearance.LIGHT, true) > render(Appearance.DARK, true))
            }
        } finally {
            rule.runOnUiThread { prefs.update(old) }
        }
    }

    @Test fun convertRotateAndRestore() {
        val application = app
        val storage = Storage(application)
        val options = application.prefs.options.value
        val file = File(application.cacheDir, "ui-${UUID.randomUUID()}.txt").apply { writeText("round-trip") }
        val cleanup = mutableListOf<Saved>()
        try {
            application.prefs.update(options.copy(history = false, reduced = false))
            val src = storage.save(listOf(Output(file, file.name, "text/plain", false)), { _, _ -> }, {}).single()
            cleanup.add(src)
            rule.onNodeWithText("変換").performClick()
            rule.runOnUiThread { application.select(listOf(src.uri)) }
            rule.waitUntil(8000) { application.files.value.preview != null }
            rule.onNodeWithText("TXT ファイル").performScrollTo().assertIsDisplayed()
            rule.onNodeWithText("PNGに変換して保存").performScrollTo().performClick()
            rule.waitUntil(10000) { application.frame.value?.phase == Phase.ENCODE || application.frame.value?.phase?.ended == true }
            rule.activityRule.scenario.recreate()
            rule.waitUntil(15000) { application.frame.value?.phase?.ended == true }
            assertEquals(application.frame.value?.error, Phase.DONE, application.frame.value?.phase)
            val png = application.frame.value!!.saved.single()
            cleanup.add(png)
            rule.onNodeWithText("閉じる").performScrollTo().performClick()
            rule.onNodeWithText("元に戻す").performClick()
            rule.runOnUiThread { application.select(listOf(png.uri)) }
            rule.waitUntil(8000) { application.files.value.preview != null }
            val size = rule.onNodeWithContentDescription("プレビュー").fetchSemanticsNode().size
            assertEquals(options.preset.aspectRatio * size.height, size.width.toFloat(), 1f)
            rule.onNodeWithText("TXT ファイル").assertDoesNotExist()
            rule.onNodeWithText("復元して保存").performScrollTo().performClick()
            rule.waitUntil(15000) { application.frame.value?.phase?.ended == true }
            assertEquals(application.frame.value?.error, Phase.DONE, application.frame.value?.phase)
            val restored = application.frame.value!!.saved.single()
            cleanup.add(restored)
            rule.onNodeWithText("TXT ファイル").assertIsDisplayed()
            assertEquals("round-trip", application.contentResolver.openInputStream(restored.uri)!!.reader().readText())
            rule.onNodeWithText("閉じる").performScrollTo().performClick()
        } finally {
            cleanup.forEach { application.contentResolver.delete(it.uri, null, null) }
            file.delete()
            application.prefs.update(options)
            rule.runOnUiThread { application.dismiss(); application.clearSelection() }
        }
    }

    @Test fun swipeToLastCollagePage() {
        val application = app
        val file = File(application.cacheDir, "page-${UUID.randomUUID()}").apply { writeText("file") }
        val rows = Storage(application).save(List(7) {
            Output(file, "${file.name}-$it.txt", "text/plain", false)
        }, { _, _ -> }, {})
        try {
            rule.runOnUiThread { application.select(rows.map { it.uri }) }
            rule.waitUntil(6000) { application.files.value.preview is FilePreview.Collage }
            rule.onNodeWithText("1 / 2").performScrollTo().assertIsDisplayed()
            rule.onNodeWithContentDescription(rows.first().name).assertIsDisplayed()
            rule.onNode(hasScrollToIndexAction() and hasAnyDescendant(hasContentDescription(rows.first().name)))
                .performTouchInput { swipeLeft() }
            rule.onNodeWithText("2 / 2").assertIsDisplayed()
            rule.waitUntil(6000) {
                rule.onAllNodesWithContentDescription(rows.last().name).fetchSemanticsNodes().isNotEmpty()
            }
            rule.onNodeWithContentDescription(rows.last().name).assertIsDisplayed()
        } finally {
            rule.runOnUiThread { application.clearSelection() }
            rows.forEach { application.contentResolver.delete(it.uri, null, null) }
            file.delete()
        }
    }

    @Test fun reviewSelectionRemovesOnlyTheChosenFile() {
        val application = app
        val file = File(application.cacheDir, "source-${UUID.randomUUID()}").apply { writeText("file") }
        val rows = Storage(application).save(listOf(
            Output(file, "集計.xlsx", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", false),
            Output(file, "メモ.txt", "text/plain", false),
        ), { _, _ -> }, {})
        try {
            rule.runOnUiThread { application.select(rows.map { it.uri }) }
            rule.waitUntil(6000) { application.files.value.preview != null }
            val collage = application.files.value.preview as FilePreview.Collage
            assertEquals(rows.map { it.name }, collage.tiles.map { it.name })
            assertTrue(collage.tiles.all { it.preview == FilePreview.Generic })
            rule.onNodeWithText("TXT ファイル").performScrollTo().assertIsDisplayed()
            rule.onNodeWithText("XLSX ファイル").performScrollTo().assertIsDisplayed()
            rule.onNodeWithContentDescription("プレビュー").assertDoesNotExist()
            rule.onNodeWithText(rows[0].name).performScrollTo().assertIsDisplayed()
            rule.onNodeWithText("変換").performClick()
            rule.onNodeWithText("XLSX ファイル").performScrollTo().assertIsDisplayed()
            rule.onNodeWithText("選択したファイルを確認").performScrollTo().performClick()
            rule.onNodeWithContentDescription("${rows[0].name} を選択から外す").performClick()
            rule.waitUntil(6000) { application.files.value.sources.size == 1 && application.files.value.preview != null }
            rule.onNodeWithText("XLSX ファイル").assertDoesNotExist()
            rule.onNodeWithText("TXT ファイル").performScrollTo().assertIsDisplayed()
            assertEquals(rows[1].uri, application.files.value.sources.single().uri)
            rule.onNodeWithText(rows[1].name).performScrollTo().assertIsDisplayed()
        } finally {
            rule.runOnUiThread { application.clearSelection() }
            rows.forEach { application.contentResolver.delete(it.uri, null, null) }
            file.delete()
        }
    }
}
