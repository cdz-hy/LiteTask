package com.litetask.app.data.model

/**
 * SHA-256 摘要来源
 */
enum class Sha256Source {
    /** GitHub Releases API `assets[].digest` 原生字段 */
    GITHUB_ASSET_DIGEST,
    /** Release 附带的 `.sha256` / `sha256sums.txt` 校验文件 */
    SHA256_ASSET,
    /** Release 说明正文中解析出的 SHA-256 摘要 */
    RELEASE_BODY,
    /** Release 未提供有效的 SHA-256 校验值 */
    NONE
}

/**
 * GitHub Release 更新信息
 */
data class AppUpdateRelease(
    val tagName: String,
    val versionName: String,
    val title: String,
    val releaseNotes: String,
    val htmlUrl: String,
    val publishedAt: String,
    val apkName: String,
    val apkDownloadUrl: String,
    val apkSizeBytes: Long,
    val expectedSha256: String?,
    val sha256Source: Sha256Source
) {
    val hasDownloadableApk: Boolean
        get() = apkDownloadUrl.isNotBlank()

    val hasValidSha256: Boolean
        get() = !expectedSha256.isNullOrBlank() && sha256Source != Sha256Source.NONE
}

enum class UpdateSkipReason {
    DISABLED,
    THROTTLED
}

/**
 * 更新检查结果
 */
sealed class UpdateCheckOutcome {
    data class UpdateAvailable(
        val release: AppUpdateRelease,
        val isIgnored: Boolean
    ) : UpdateCheckOutcome()

    data class UpToDate(
        val currentVersion: String,
        val latestVersion: String
    ) : UpdateCheckOutcome()

    data class Skipped(
        val reason: UpdateSkipReason
    ) : UpdateCheckOutcome()

    data class Failed(
        val message: String,
        val htmlUrl: String? = null
    ) : UpdateCheckOutcome()
}

/**
 * APK 下载与 SHA-256 校验状态
 */
sealed class UpdateDownloadState {
    data object Idle : UpdateDownloadState()

    data class Downloading(
        val bytesRead: Long,
        val totalBytes: Long,
        val progress: Float?,
        val isConnecting: Boolean = false,
        val bytesPerSecond: Long = 0L
    ) : UpdateDownloadState()

    data object VerifyingSha256 : UpdateDownloadState()

    data class ReadyToInstall(
        val apkFilePath: String,
        val sha256Hex: String
    ) : UpdateDownloadState()

    data class Error(
        val message: String
    ) : UpdateDownloadState()
}

/**
 * 启动系统安装器结果
 */
enum class InstallLaunchResult {
    INSTALLER_LAUNCHED,
    NEEDS_UNKNOWN_SOURCES_PERMISSION,
    APK_VERIFICATION_FAILED,
    LAUNCH_FAILED
}
