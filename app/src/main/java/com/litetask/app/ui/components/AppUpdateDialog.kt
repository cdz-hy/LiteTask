package com.litetask.app.ui.components

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.VerifiedUser
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.litetask.app.data.model.AppUpdateRelease
import com.litetask.app.data.model.Sha256Source
import com.litetask.app.data.model.UpdateCheckOutcome
import com.litetask.app.data.model.UpdateDownloadState
import com.litetask.app.ui.update.AppUpdateViewModel
import com.litetask.app.util.AppLocaleManager
import com.litetask.app.util.AppUpdateSupport
import java.util.Locale

/**
 * 关于界面内置的版本更新检查卡片：进入界面时自动检查 GitHub Release，支持手动重试与弹窗更新。
 */
@Composable
fun AboutUpdateCard(
    updateViewModel: AppUpdateViewModel = hiltViewModel()
) {
    val context = LocalContext.current
    val isZh = AppLocaleManager.isChinese(context)
    val isChecking by updateViewModel.isChecking.collectAsState()
    val checkOutcome by updateViewModel.checkOutcome.collectAsState()
    val dialogRelease by updateViewModel.dialogRelease.collectAsState()
    val downloadState by updateViewModel.downloadState.collectAsState()
    val installStatusMessage by updateViewModel.installStatusMessage.collectAsState()

    LaunchedEffect(Unit) {
        updateViewModel.checkForUpdateManual(openDialogWhenAvailable = false)
    }

    val availableOutcome = checkOutcome as? UpdateCheckOutcome.UpdateAvailable
    val currentNormalized = AppUpdateSupport.normalizeVersionString(updateViewModel.getCurrentVersionName())
        .ifEmpty { updateViewModel.getCurrentVersionName() }

    val openGitHubReleases: (String?) -> Unit = { targetUrl ->
        runCatching {
            val url = targetUrl?.takeIf { it.isNotBlank() } ?: AppUpdateSupport.RELEASES_PAGE_URL
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(modifier = Modifier.padding(20.dp)) {
            // 与关于界面 AboutCard 统一的标题栏 + 右侧状态胶囊
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Default.SystemUpdate,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = if (isZh) "版本更新" else "Software Update",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                AboutUpdateStatusBadge(
                    isChecking = isChecking,
                    checkOutcome = checkOutcome,
                    isZh = isZh
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

            Spacer(modifier = Modifier.height(12.dp))

            when {
                isChecking -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(vertical = 4.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = if (isZh) {
                                "正在连接 GitHub 检查最新正式版本…"
                            } else {
                                "Checking GitHub Releases for the latest version…"
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                availableOutcome != null -> {
                    val release = availableOutcome.release
                    val ignoredHint = if (availableOutcome.isIgnored) {
                        if (isZh) "（曾忽略此版本）" else " (ignored)"
                    } else {
                        ""
                    }
                    Text(
                        text = if (isZh) {
                            "发现新版本 ${release.tagName}$ignoredHint"
                        } else {
                            "New version ${release.tagName} available$ignoredHint"
                        },
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (isZh) {
                            "当前 v$currentNormalized → ${release.tagName} · 支持 SHA-256 校验后直接安装"
                        } else {
                            "v$currentNormalized → ${release.tagName} · SHA-256 verified in-app install"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Button(
                            onClick = { updateViewModel.openUpdateDialog(release) },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Default.SystemUpdate,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (isZh) "查看更新并安装" else "View & Update")
                        }
                        OutlinedButton(
                            onClick = { updateViewModel.checkForUpdateManual(openDialogWhenAvailable = false) },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = if (isZh) "重新检查" else "Recheck",
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                checkOutcome is UpdateCheckOutcome.UpToDate -> {
                    val outcome = checkOutcome as UpdateCheckOutcome.UpToDate
                    Text(
                        text = if (isZh) "当前已是最新版本" else "LiteTask is up to date",
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (isZh) {
                            "当前版本 v${outcome.currentVersion} 已与 GitHub 最新正式版同步"
                        } else {
                            "v${outcome.currentVersion} matches the latest GitHub release"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = { updateViewModel.checkForUpdateManual(openDialogWhenAvailable = true) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isZh) "重新检查更新" else "Check Again")
                    }
                }

                checkOutcome is UpdateCheckOutcome.Failed -> {
                    val outcome = checkOutcome as UpdateCheckOutcome.Failed
                    Text(
                        text = outcome.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        lineHeight = MaterialTheme.typography.bodyMedium.lineHeight * 1.35f
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        FilledTonalButton(
                            onClick = { updateViewModel.checkForUpdateManual(openDialogWhenAvailable = true) },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (isZh) "重试检查" else "Retry")
                        }
                        OutlinedButton(
                            onClick = { openGitHubReleases(outcome.htmlUrl) },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.OpenInBrowser,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("GitHub")
                        }
                    }
                }

                else -> {
                    Text(
                        text = if (isZh) {
                            "自动检查 GitHub Releases 最新版本，下载安装包后强制校验 SHA-256"
                        } else {
                            "Check GitHub Releases with mandatory SHA-256 verification before install"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedButton(
                        onClick = { updateViewModel.checkForUpdateManual(openDialogWhenAvailable = true) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isZh) "检查版本更新" else "Check for Updates")
                    }
                }
            }
        }
    }

    dialogRelease?.let { release ->
        val isIgnored = availableOutcome?.let {
            it.release.versionName == release.versionName && it.isIgnored
        } ?: false
        AppUpdateDialog(
            release = release,
            currentVersionName = updateViewModel.getCurrentVersionName(),
            downloadState = downloadState,
            installStatusMessage = installStatusMessage,
            isIgnored = isIgnored,
            onStartUpdate = { updateViewModel.startDownloadAndInstall(context) },
            onInstallReady = { path, sha -> updateViewModel.installDownloadedApk(context, path, sha) },
            onIgnoreVersion = { updateViewModel.ignoreCurrentRelease() },
            onDismiss = { updateViewModel.dismissDialog() }
        )
    }
}

@Composable
private fun AboutUpdateStatusBadge(
    isChecking: Boolean,
    checkOutcome: UpdateCheckOutcome?,
    isZh: Boolean
) {
    when {
        isChecking -> {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
            ) {
                Text(
                    text = if (isZh) "检查中" else "Checking",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }

        checkOutcome is UpdateCheckOutcome.UpdateAvailable -> {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.primaryContainer
            ) {
                Text(
                    text = if (isZh) "有新版本" else "New",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }

        checkOutcome is UpdateCheckOutcome.UpToDate -> {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.3f)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(13.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = if (isZh) "已是最新" else "Latest",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        checkOutcome is UpdateCheckOutcome.Failed -> {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.75f)
            ) {
                Text(
                    text = if (isZh) "检查失败" else "Failed",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }
        }
    }
}

/**
 * GitHub Release 更新确认、下载进度与 SHA-256 校验弹窗。
 */
@Composable
fun AppUpdateDialog(
    release: AppUpdateRelease,
    currentVersionName: String,
    downloadState: UpdateDownloadState,
    installStatusMessage: String?,
    isIgnored: Boolean = false,
    onStartUpdate: () -> Unit,
    onInstallReady: (apkFilePath: String, expectedSha256: String) -> Unit,
    onIgnoreVersion: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val isZh = AppLocaleManager.isChinese(context)
    val currentNormalized = AppUpdateSupport.normalizeVersionString(currentVersionName).ifEmpty { currentVersionName }
    val isBusy = downloadState is UpdateDownloadState.Downloading || downloadState is UpdateDownloadState.VerifyingSha256
    val canInAppInstall = release.hasDownloadableApk && release.hasValidSha256

    val openGitHubPage = {
        runCatching {
            val url = release.htmlUrl.ifBlank { AppUpdateSupport.RELEASES_PAGE_URL }
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    val openBrowserDownload = {
        runCatching {
            val url = release.apkDownloadUrl.ifBlank {
                release.htmlUrl.ifBlank { AppUpdateSupport.RELEASES_PAGE_URL }
            }
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }
    }

    AlertDialog(
        onDismissRequest = {
            if (!isBusy) onDismiss()
        },
        icon = {
            Icon(
                imageVector = Icons.Default.SystemUpdate,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = if (isZh) "发现新版本" else "Update Available",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f)
                ) {
                    Text(
                        text = "v$currentNormalized  →  ${release.tagName}",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (release.apkName.isNotBlank()) {
                    val sizeLabel = formatBytesLabel(release.apkSizeBytes)
                    Text(
                        text = if (sizeLabel != null) "${release.apkName} ($sizeLabel)" else release.apkName,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                // Release Notes 滚动区域
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = release.releaseNotes.ifBlank {
                            if (isZh) "暂无更新说明" else "No release notes provided."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .heightIn(max = 170.dp)
                            .verticalScroll(rememberScrollState())
                            .padding(12.dp)
                    )
                }

                // SHA-256 校验状态提示卡片
                Sha256StatusBanner(release = release, isZh = isZh)

                // 下载与校验进度区域
                when (downloadState) {
                    UpdateDownloadState.Idle -> Unit
                    is UpdateDownloadState.Downloading -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            if (downloadState.isConnecting || downloadState.progress == null) {
                                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            } else {
                                LinearProgressIndicator(
                                    progress = { downloadState.progress },
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            val progressText = if (downloadState.isConnecting) {
                                if (isZh) "正在连接 GitHub 下载服务器..." else "Connecting to GitHub download server..."
                            } else {
                                buildString {
                                    append(if (isZh) "正在下载：" else "Downloading: ")
                                    append(formatBytesLabel(downloadState.bytesRead) ?: "${downloadState.bytesRead} B")
                                    formatBytesLabel(downloadState.totalBytes)?.let { total ->
                                        append(" / ")
                                        append(total)
                                    }
                                    formatSpeedLabel(downloadState.bytesPerSecond)?.let { speed ->
                                        append(" · ")
                                        append(speed)
                                    }
                                }
                            }
                            Text(
                                text = progressText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    UpdateDownloadState.VerifyingSha256 -> {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(
                                text = if (isZh) {
                                    "正在计算并校验 APK SHA-256 摘要..."
                                } else {
                                    "Computing and verifying APK SHA-256 digest..."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                    }

                    is UpdateDownloadState.ReadyToInstall -> {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.65f),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.VerifiedUser,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = installStatusMessage ?: if (isZh) {
                                        "SHA-256 校验通过，安装包已准备就绪"
                                    } else {
                                        "SHA-256 verified. Installer is ready."
                                    },
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                            }
                        }
                    }

                    is UpdateDownloadState.Error -> {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = downloadState.message,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer
                                )
                                TextButton(
                                    onClick = { openBrowserDownload() }
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.OpenInBrowser,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(if (isZh) "使用浏览器下载 APK" else "Download via Browser")
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            when {
                downloadState is UpdateDownloadState.ReadyToInstall -> {
                    Button(
                        onClick = { onInstallReady(downloadState.apkFilePath, downloadState.sha256Hex) }
                    ) {
                        Text(if (isZh) "立即安装" else "Install Now")
                    }
                }

                isBusy -> {
                    Button(onClick = {}, enabled = false) {
                        Text(if (isZh) "处理中..." else "Working...")
                    }
                }

                canInAppInstall -> {
                    Button(onClick = onStartUpdate) {
                        Text(
                            if (downloadState is UpdateDownloadState.Error) {
                                if (isZh) "重试下载" else "Retry"
                            } else {
                                if (isZh) "立即更新" else "Update Now"
                            }
                        )
                    }
                }

                else -> {
                    Button(onClick = { openGitHubPage() }) {
                        Icon(
                            imageVector = Icons.Default.OpenInBrowser,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(if (isZh) "前往 GitHub" else "Open GitHub")
                    }
                }
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!isBusy && !isIgnored) {
                    TextButton(onClick = onIgnoreVersion) {
                        Text(if (isZh) "忽略此版本" else "Ignore")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text(
                        when {
                            isBusy -> if (isZh) "取消" else "Cancel"
                            else -> if (isZh) "稍后" else "Later"
                        }
                    )
                }
            }
        }
    )
}

@Composable
private fun Sha256StatusBanner(
    release: AppUpdateRelease,
    isZh: Boolean
) {
    val sha256 = release.expectedSha256
    if (release.hasValidSha256 && !sha256.isNullOrBlank()) {
        val sourceLabel = when (release.sha256Source) {
            Sha256Source.GITHUB_ASSET_DIGEST -> "GitHub Digest"
            Sha256Source.SHA256_ASSET -> ".sha256 Asset"
            Sha256Source.RELEASE_BODY -> if (isZh) "Release 说明" else "Release Notes"
            Sha256Source.NONE -> ""
        }
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Security,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (isZh) {
                            "安装前强制校验 SHA-256（来源：$sourceLabel）"
                        } else {
                            "SHA-256 enforced before install ($sourceLabel)"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = "${sha256.take(16)}…${sha256.takeLast(8)}",
                        style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    } else {
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (isZh) {
                        if (!release.hasDownloadableApk) {
                            "该 Release 暂无可直接安装的 APK 附件，请前往 GitHub 页面查看。"
                        } else {
                            "该 Release 未提供 SHA-256 校验值，已禁用自动安装，请前往 GitHub 页面确认。"
                        }
                    } else {
                        if (!release.hasDownloadableApk) {
                            "No APK attachment found in this release. Please inspect it on GitHub."
                        } else {
                            "No SHA-256 checksum provided. In-app install is disabled for safety; check it on GitHub."
                        }
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
            }
        }
    }
}

private fun formatBytesLabel(bytes: Long): String? {
    if (bytes <= 0L) return null
    return when {
        bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
        bytes >= 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}

private fun formatSpeedLabel(bytesPerSecond: Long): String? {
    if (bytesPerSecond <= 0L) return null
    return when {
        bytesPerSecond >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB/s", bytesPerSecond / (1024.0 * 1024.0))
        bytesPerSecond >= 1024L -> String.format(Locale.US, "%.0f KB/s", bytesPerSecond / 1024.0)
        else -> "$bytesPerSecond B/s"
    }
}
