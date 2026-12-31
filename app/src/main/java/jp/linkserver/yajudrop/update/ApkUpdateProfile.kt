package jp.linkserver.yajudrop.update

import jp.linkserver.goldy.GitHubRepository
import jp.linkserver.goldy.GoldyConfig
import jp.linkserver.yajudrop.BuildConfig

internal val updateConfig = GoldyConfig(
    repository = GitHubRepository("Link2011-Act2", "YajuDrop"),
    userAgent = "YajuDrop/" + BuildConfig.VERSION_NAME,
)

internal object ApkUpdateProfile {
    const val ACTION_VIEW_TRANSFER = "jp.linkserver.yajudrop.VIEW_APK_UPDATE"
    const val JOB_ID = 0x4741504b
    const val NOTIFICATION_ID = 0x4741504b
    const val WORK_NAME = "yajudrop-apk-update-transfer-v1"
    const val CHANNEL = "yajudrop-apk-update-transfer"
    const val JOB_NAMESPACE = "yajudrop-apk-updates"
}
