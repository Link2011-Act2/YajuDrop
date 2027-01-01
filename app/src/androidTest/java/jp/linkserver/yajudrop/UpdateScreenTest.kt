package jp.linkserver.yajudrop

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.goldy.*
import jp.linkserver.pyrite.theme.PyriteTheme
import androidx.compose.runtime.*
import jp.linkserver.yajudrop.ui.UpdateSection
import jp.linkserver.yajudrop.ui.UpdateOverviewContent
import jp.linkserver.yajudrop.update.UpdateDownloadState
import jp.linkserver.yajudrop.update.UpdateTransferNotifications
import jp.linkserver.yajudrop.update.transferIdentity
import jp.linkserver.goldy.compose.UpdateAction
import jp.linkserver.goldy.compose.UpdateTransferState
import jp.linkserver.yajudrop.update.UpdateViewModel
import jp.linkserver.yajudrop.update.updateConfig
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class UpdateScreenTest {
    @get:Rule val rule = createComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as YajuDrop

    @Test fun handoffNotificationShowsInstallerOpenedWithoutCancelAction() {
        val state = UpdateDownloadState(transfer = UpdateTransferState.HandedOff, restoring = false)
        val notification = UpdateTransferNotifications.create(app, "test", state)
        assertEquals(app.getString(R.string.goldy_update_handed_off),
            notification.extras.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString())
        assertTrue(notification.actions.isNullOrEmpty())
    }

    @Test fun futureReleaseOffersDownloadWithoutStartingIt() {
        val base = updateConfig.repository.url
        val release = GitHubRelease(
            id = 1, tag = "v99.0.0", notes = "テスト用リリース", url = "$base/releases/tag/v99.0.0",
            assets = listOf(GitHubAsset(1, "YajuDrop.apk", "$base/releases/download/v99.0.0/YajuDrop.apk", 123, null))
        )
        val source = Goldy.createWithSource(app, updateConfig, { ReleaseCatalog(listOf(release)) }, InMemoryUpdateStateStore())
        val model = UpdateViewModel(app, source)
        var details by mutableStateOf(false)
        rule.setContent {
            PyriteTheme {
                val state by model.state.collectAsState()
                if (details) UpdateOverviewContent(state.availableUpdate, UpdateDownloadState(restoring = false),
                    { details = false }, { fail("Unexpected action: $it") })
                else UpdateSection(state, false, { model.check() }, { details = true })
            }
        }
        rule.onNodeWithText("アップデートを確認").performClick()
        rule.waitUntil(5000) { model.state.value.availableUpdate != null }
        rule.onNodeWithText("リリースノート").assertDoesNotExist()
        rule.onNodeWithText("更新内容を確認").performClick()
        rule.onNodeWithText(release.tag).assertIsDisplayed()
        rule.onNodeWithText("リリースノート").assertIsDisplayed()
        rule.onNodeWithText("更新をダウンロード").performScrollTo().assertHasClickAction()
        rule.onNodeWithText("インストール").assertDoesNotExist()
        model.ignoreVersion(release.tag)
        rule.waitUntil(5000) { model.state.value.notificationUpdate == null }
        assertEquals(release, model.state.value.availableUpdate?.release)
    }

    @Test fun savedTransferRemainsAccessibleEvenWhileChecking() {
        var opens = 0
        rule.setContent {
            PyriteTheme {
                UpdateSection(GoldyState(checking = true), true, { fail("Unexpected check") }, { opens++ })
            }
        }
        rule.onNodeWithText("更新内容を確認").performClick()
        assertEquals(1, opens)
    }

    @Test fun interruptedDownloadWaitsForExplicitResume() {
        val base = updateConfig.repository.url
        val candidate = UpdateCandidate(GitHubRelease(11, "v99.0.0", url = "$base/releases/tag/v99.0.0",
            assets = listOf(GitHubAsset(1, "YajuDrop.apk", "$base/releases/download/v99.0.0/YajuDrop.apk", 123, null))))
        val actions = mutableListOf<UpdateAction>()
        rule.setContent {
            PyriteTheme {
                UpdateOverviewContent(candidate, UpdateDownloadState(restoring = false, waiting = true,
                    transfer = UpdateTransferState.Failed("中断"),
                    releaseIdentity = transferIdentity(candidate), retainedProgress = ApkProgress(50, 123, 1)),
                    {}, { actions.add(it) })
            }
        }
        rule.onNodeWithText("ダウンロードを再開").performScrollTo().assertIsDisplayed()
        assertTrue(actions.isEmpty())
        rule.onNodeWithText("ダウンロードを再開").performClick()
        assertEquals(listOf(UpdateAction.Download), actions)
    }

    @Test fun bundledVerifierAuthenticatesInstalledApk() {
        val inspector = AndroidApkInspector(app)
        val installed = inspector.installed()
        val archive = inspector.inspect(File(app.applicationInfo.sourceDir))
        assertEquals(installed, archive)
        val installer = ApkInstaller.create(app)
        assertNotEquals(InstallPermission.MissingManifestPermission, installer.permissionStatus())
        val provider = app.packageManager.resolveContentProvider(app.packageName + ".goldy.fileprovider", 0)
        assertFalse(checkNotNull(provider).exported)
        assertTrue(provider.grantUriPermissions)
    }
}
