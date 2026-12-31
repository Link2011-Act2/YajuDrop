package jp.linkserver.yajudrop.update

import jp.linkserver.goldy.*
import jp.linkserver.yajudrop.R
import org.junit.Assert.*
import org.junit.Test

class UpdatePolicyTest {
    private val release = GitHubRelease(
        id = 1, tag = "v0.2.0", url = "https://github.com/Link2011-Act2/YajuDrop/releases/tag/v0.2.0",
        assets = listOf(GitHubAsset(1, "YajuDrop.apk",
            "https://github.com/Link2011-Act2/YajuDrop/releases/download/v0.2.0/YajuDrop.apk", 123, null))
    )

    private fun select(candidate: GitHubRelease, version: String = "0.1.0-IntDev") =
        ReleaseSelector.select(ReleaseCatalog(listOf(candidate)), InstalledVersion(version, 1), updateConfig.policy)
            .screenState { it.toString() }

    @Test fun internalBuildAcceptsPublicReleaseButStableIgnoresPreviews() {
        assertEquals(GitHubRepository("Link2011-Act2", "YajuDrop"), updateConfig.repository)
        val state = select(release)
        assertEquals(release, state.update?.release)
        assertTrue(state.apkAvailable)
        assertNull(select(release.copy(tag = "v0.2.0-Beta", prerelease = true), "0.1.0").update)
        assertEquals(R.string.update_latest.toString(), select(release, "0.2.0").message)
    }

    @Test fun missingOrAmbiguousApksDoNotEnableDownloads() {
        val extra = release.assets.single().copy(id = 2, name = "other.apk")
        for (assets in listOf(emptyList(), release.assets + extra)) {
            val state = select(release.copy(assets = assets))
            assertNotNull(state.update)
            assertFalse(state.apkAvailable)
        }
    }

    @Test fun privateAndIncompleteCatalogsAreNotReportedAsCurrent() {
        for (result in listOf(CheckOutcome.Failure(GoldyError.Http(404)),
            CheckOutcome.Incomplete(UpdateCandidate(release)), CheckOutcome.Throttled(123))) {
            val state = result.screenState { it.toString() }
            assertNotNull(state.message)
            assertNotEquals(R.string.update_latest.toString(), state.message)
            assertFalse(state.apkAvailable)
        }
    }

    @Test fun publishedApkMustMatchAppSignerAndVersion() {
        val installed = ApkMetadata("jp.linkserver.yajudrop", "0.1.0-IntDev", 1, ApkSigners(setOf("a".repeat(64)), false))
        val next = installed.copy(versionName = "0.2.0", versionCode = 2)
        val binding = updateConfig.toApkDownloadConfig().versionBinding
        assertEquals(next, ApkVerifier.verify(installed, next, release, binding))
        for (other in listOf(next.copy(packageName = "other"), next.copy(versionName = "0.2.1"),
            next.copy(versionCode = 0), next.copy(signers = ApkSigners(setOf("b".repeat(64)), false)))) {
            assertThrows(ApkException::class.java) { ApkVerifier.verify(installed, other, release, binding) }
        }
    }
}
