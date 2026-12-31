package jp.linkserver.yajudrop

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import jp.linkserver.goldy.*
import jp.linkserver.pyrite.theme.PyriteTheme
import jp.linkserver.yajudrop.ui.Updates
import jp.linkserver.yajudrop.update.UpdateViewModel
import jp.linkserver.yajudrop.update.updateConfig
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.File

class UpdateScreenTest {
    @get:Rule val rule = createComposeRule()
    private val app get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as YajuDrop

    @Test fun futureReleaseOffersDownloadWithoutStartingIt() {
        val base = updateConfig.repository.url
        val release = GitHubRelease(
            id = 1, tag = "v99.0.0", notes = "テスト用リリース", url = "$base/releases/tag/v99.0.0",
            assets = listOf(GitHubAsset(1, "YajuDrop.apk", "$base/releases/download/v99.0.0/YajuDrop.apk", 123, null))
        )
        val source = Goldy.createWithSource(app, updateConfig, { ReleaseCatalog(listOf(release)) }, InMemoryUpdateStateStore())
        val model = UpdateViewModel(app, source)
        rule.setContent { PyriteTheme { Updates(model) {} } }
        rule.waitUntil(5000) { model.ui.value.update != null }
        rule.onNodeWithText(release.tag).assertIsDisplayed()
        rule.onNodeWithText("変更内容").assertIsDisplayed()
        rule.onNodeWithText("ダウンロード").performScrollTo().assertHasClickAction()
        rule.onNodeWithText("インストール").assertDoesNotExist()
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
