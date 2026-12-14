package com.litetask.app.data.repository

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.litetask.app.BuildConfig
import com.litetask.app.data.local.PreferenceManager
import com.litetask.app.data.model.AppUpdateRelease
import com.litetask.app.data.model.InstallLaunchResult
import com.litetask.app.data.model.Sha256Source
import com.litetask.app.data.model.UpdateCheckOutcome
import com.litetask.app.data.model.UpdateDownloadState
import com.litetask.app.util.AppLocaleManager
import com.litetask.app.util.AppUpdateSupport
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * GitHub Release 更新检查、APK 下载与 SHA-256 完整性校验管理器（内置直连）。
 *
 * 优先走 GitHub Web 公开接口（`releases/latest` + `expanded_assets` + `releases.atom`），
 * 避免 `api.github.com` 未登录状态下每 IP 每小时 60 次的限流（共享代理/移动网络 NAT 下极易触发 403）；
 * 若 Web 页面结构解析异常，再自动回落至 GitHub REST API。
 */
@Singleton
class AppUpdateManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferenceManager: PreferenceManager
) {
    /**
     * 使用独立的流式 OkHttpClient（不挂载 Body 日志拦截器，避免大体积 APK 下载时内存溢出）。
     */
    private val updateHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .build()
    }

    private val downloadMutex = Mutex()

    fun getCurrentVersionName(): String = BuildConfig.VERSION_NAME

    fun isAutoCheckEnabled(): Boolean = preferenceManager.isAutoCheckUpdateEnabled()

    fun getIgnoredVersion(): String = preferenceManager.getIgnoredUpdateVersion()

    fun ignoreVersion(versionName: String) {
        preferenceManager.setIgnoredUpdateVersion(AppUpdateSupport.normalizeVersionString(versionName))
    }

    fun clearIgnoredVersion() {
        preferenceManager.setIgnoredUpdateVersion("")
    }

    suspend fun checkForUpdate(manual: Boolean): UpdateCheckOutcome = withContext(Dispatchers.IO) {
        val isZh = AppLocaleManager.isChinese(context)
        val nowMs = System.currentTimeMillis()
        if (!manual) {
            val skipReason = AppUpdateSupport.shouldRunAutoCheck(
                enabled = preferenceManager.isAutoCheckUpdateEnabled(),
                lastCheckedAtMs = preferenceManager.getLastAutoUpdateCheckAt(),
                nowMs = nowMs
            )
            if (skipReason != null) {
                return@withContext UpdateCheckOutcome.Skipped(skipReason)
            }
        }

        // 1. 优先使用 GitHub Web 端点（无 api.github.com 的 60次/小时 共享 IP 限流）
        when (val webResult = checkViaGitHubWeb(manual = manual, nowMs = nowMs, isZh = isZh)) {
            is WebCheckResult.Resolved -> return@withContext webResult.outcome
            is WebCheckResult.NetworkFailed -> return@withContext webResult.outcome
            WebCheckResult.FallbackToRestApi -> Unit
        }

        // 2. Web 结构解析不可用时，回落到 GitHub REST API
        checkViaGitHubRestApi(manual = manual, nowMs = nowMs, isZh = isZh)
    }

    private sealed class WebCheckResult {
        data class Resolved(val outcome: UpdateCheckOutcome) : WebCheckResult()
        data class NetworkFailed(val outcome: UpdateCheckOutcome) : WebCheckResult()
        data object FallbackToRestApi : WebCheckResult()
    }

    private fun checkViaGitHubWeb(
        manual: Boolean,
        nowMs: Long,
        isZh: Boolean
    ): WebCheckResult {
        val latestRequest = Request.Builder()
            .url(AppUpdateSupport.LATEST_RELEASE_WEB_URL)
            .header("Accept", "application/json")
            .header("User-Agent", "LiteTask-Android/${BuildConfig.VERSION_NAME}")
            .build()

        return try {
            updateHttpClient.newCall(latestRequest).execute().use { response ->
                val code = response.code
                val finalUrl = response.request.url.toString()
                val bodyString = response.body?.string().orEmpty()

                if (code == 404) {
                    if (!manual) preferenceManager.setLastAutoUpdateCheckAt(nowMs)
                    return WebCheckResult.Resolved(
                        UpdateCheckOutcome.Failed(
                            message = if (isZh) {
                                "GitHub 仓库暂未发布正式 Release"
                            } else {
                                "No published GitHub Release found yet"
                            },
                            htmlUrl = AppUpdateSupport.RELEASES_PAGE_URL
                        )
                    )
                }

                if (!response.isSuccessful) {
                    return WebCheckResult.FallbackToRestApi
                }

                val tagName = AppUpdateSupport.extractLatestTagFromWebResponse(bodyString, finalUrl)
                if (tagName.isNullOrBlank()) {
                    // 若重定向到了 /releases 列表页说明仓库尚无正式 Release；否则交由 REST API 兜底
                    return if (finalUrl.trimEnd('/').endsWith("/releases")) {
                        if (!manual) preferenceManager.setLastAutoUpdateCheckAt(nowMs)
                        WebCheckResult.Resolved(
                            UpdateCheckOutcome.Failed(
                                message = if (isZh) {
                                    "GitHub 仓库暂未发布正式 Release"
                                } else {
                                    "No published GitHub Release found yet"
                                },
                                htmlUrl = AppUpdateSupport.RELEASES_PAGE_URL
                            )
                        )
                    } else {
                        WebCheckResult.FallbackToRestApi
                    }
                }

                val normalizedLatest = AppUpdateSupport.normalizeVersionString(tagName)
                if (normalizedLatest.isEmpty()) {
                    return WebCheckResult.FallbackToRestApi
                }

                if (!manual) preferenceManager.setLastAutoUpdateCheckAt(nowMs)

                val currentVersion = BuildConfig.VERSION_NAME
                if (!AppUpdateSupport.isNewerVersion(normalizedLatest, currentVersion)) {
                    cleanupStaleUpdates()
                    return WebCheckResult.Resolved(
                        UpdateCheckOutcome.UpToDate(
                            currentVersion = AppUpdateSupport.normalizeVersionString(currentVersion),
                            latestVersion = normalizedLatest
                        )
                    )
                }

                // 仅在发现新版本时，继续拉取 expanded_assets（APK 链接与官方 SHA-256）和 releases.atom（更新说明）
                val expandedHtml = fetchTextBestEffort(
                    url = AppUpdateSupport.buildExpandedAssetsUrl(tagName),
                    accept = "text/html"
                )
                val parsedAssets = AppUpdateSupport.parseExpandedAssetsHtml(expandedHtml)

                val atomXml = fetchTextBestEffort(
                    url = AppUpdateSupport.RELEASES_ATOM_URL,
                    accept = "application/atom+xml, application/xml, text/xml"
                )
                val atomEntry = AppUpdateSupport.parseReleasesAtomEntry(atomXml, tagName)

                val selectedApk = parsedAssets.selectedApk
                val apkName = selectedApk?.name.orEmpty()
                val apkDownloadUrl = selectedApk?.downloadUrl.orEmpty()
                val apkSizeBytes = selectedApk?.sizeBytes ?: 0L
                val releaseNotes = atomEntry?.releaseNotes.orEmpty()

                var expectedSha = selectedApk?.sha256Digest
                var shaSource = if (expectedSha != null) {
                    Sha256Source.GITHUB_ASSET_DIGEST
                } else {
                    Sha256Source.NONE
                }

                if (shaSource != Sha256Source.GITHUB_ASSET_DIGEST && !parsedAssets.sha256SidecarUrl.isNullOrBlank()) {
                    val sidecarDigest = fetchSha256FromSidecar(
                        url = parsedAssets.sha256SidecarUrl,
                        apkName = apkName
                    )
                    if (sidecarDigest != null) {
                        expectedSha = sidecarDigest
                        shaSource = Sha256Source.SHA256_ASSET
                    }
                }

                if (shaSource == Sha256Source.NONE) {
                    val bodyDigest = AppUpdateSupport.extractSha256FromReleaseBody(
                        body = releaseNotes,
                        apkName = apkName.ifBlank { null }
                    )
                    if (bodyDigest != null) {
                        expectedSha = bodyDigest
                        shaSource = Sha256Source.RELEASE_BODY
                    }
                }

                val release = AppUpdateRelease(
                    tagName = tagName,
                    versionName = normalizedLatest,
                    title = atomEntry?.title?.ifBlank { tagName } ?: tagName,
                    releaseNotes = releaseNotes,
                    htmlUrl = AppUpdateSupport.buildReleaseTagPageUrl(tagName),
                    publishedAt = atomEntry?.publishedAt.orEmpty(),
                    apkName = apkName,
                    apkDownloadUrl = apkDownloadUrl,
                    apkSizeBytes = apkSizeBytes,
                    expectedSha256 = expectedSha,
                    sha256Source = shaSource
                )

                val isIgnored = AppUpdateSupport.isVersionIgnored(
                    candidateVersion = release.versionName,
                    ignoredVersion = preferenceManager.getIgnoredUpdateVersion()
                )
                WebCheckResult.Resolved(
                    UpdateCheckOutcome.UpdateAvailable(release = release, isIgnored = isIgnored)
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            WebCheckResult.NetworkFailed(
                UpdateCheckOutcome.Failed(
                    message = if (isZh) {
                        "无法连接到 GitHub，请检查网络或代理设置后重试"
                    } else {
                        "Could not reach GitHub. Check your connection and try again."
                    },
                    htmlUrl = AppUpdateSupport.RELEASES_PAGE_URL
                )
            )
        } catch (_: Exception) {
            WebCheckResult.FallbackToRestApi
        }
    }

    private fun checkViaGitHubRestApi(
        manual: Boolean,
        nowMs: Long,
        isZh: Boolean
    ): UpdateCheckOutcome {
        val request = Request.Builder()
            .url(AppUpdateSupport.LATEST_RELEASE_API_URL)
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .header("User-Agent", "LiteTask-Android/${BuildConfig.VERSION_NAME}")
            .build()

        return try {
            updateHttpClient.newCall(request).execute().use { response ->
                val code = response.code
                val bodyString = response.body?.string().orEmpty()

                if (!manual && (response.isSuccessful || code == 404)) {
                    preferenceManager.setLastAutoUpdateCheckAt(nowMs)
                }

                if (code == 404) {
                    return UpdateCheckOutcome.Failed(
                        message = if (isZh) {
                            "GitHub 仓库暂未发布正式 Release"
                        } else {
                            "No published GitHub Release found yet"
                        },
                        htmlUrl = AppUpdateSupport.RELEASES_PAGE_URL
                    )
                }

                if (code == 403 || code == 429) {
                    return UpdateCheckOutcome.Failed(
                        message = if (isZh) {
                            "GitHub 访问频率受限，请稍后再试或前往 Release 页面查看"
                        } else {
                            "GitHub rate limit reached. Try again later or open Releases."
                        },
                        htmlUrl = AppUpdateSupport.RELEASES_PAGE_URL
                    )
                }

                if (!response.isSuccessful || bodyString.isBlank()) {
                    return UpdateCheckOutcome.Failed(
                        message = if (isZh) {
                            "检查更新失败（HTTP $code）"
                        } else {
                            "Update check failed (HTTP $code)"
                        },
                        htmlUrl = AppUpdateSupport.RELEASES_PAGE_URL
                    )
                }

                val parsed = AppUpdateSupport.parseGitHubReleaseJson(bodyString)
                    ?: return UpdateCheckOutcome.Failed(
                        message = if (isZh) {
                            "无法解析 GitHub Release 版本信息"
                        } else {
                            "Unable to parse GitHub Release metadata"
                        },
                        htmlUrl = AppUpdateSupport.RELEASES_PAGE_URL
                    )

                var release = parsed.release
                val currentVersion = BuildConfig.VERSION_NAME
                if (!AppUpdateSupport.isNewerVersion(release.versionName, currentVersion)) {
                    cleanupStaleUpdates()
                    return UpdateCheckOutcome.UpToDate(
                        currentVersion = AppUpdateSupport.normalizeVersionString(currentVersion),
                        latestVersion = release.versionName
                    )
                }

                if (release.sha256Source != Sha256Source.GITHUB_ASSET_DIGEST && !parsed.sha256SidecarUrl.isNullOrBlank()) {
                    val sidecarDigest = fetchSha256FromSidecar(
                        url = parsed.sha256SidecarUrl,
                        apkName = release.apkName
                    )
                    if (sidecarDigest != null) {
                        release = release.copy(
                            expectedSha256 = sidecarDigest,
                            sha256Source = Sha256Source.SHA256_ASSET
                        )
                    }
                }

                val isIgnored = AppUpdateSupport.isVersionIgnored(
                    candidateVersion = release.versionName,
                    ignoredVersion = preferenceManager.getIgnoredUpdateVersion()
                )
                UpdateCheckOutcome.UpdateAvailable(release = release, isIgnored = isIgnored)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: IOException) {
            UpdateCheckOutcome.Failed(
                message = if (isZh) {
                    "无法连接到 GitHub，请检查网络或代理设置后重试"
                } else {
                    "Could not reach GitHub. Check your connection and try again."
                },
                htmlUrl = AppUpdateSupport.RELEASES_PAGE_URL
            )
        } catch (e: Exception) {
            UpdateCheckOutcome.Failed(
                message = if (isZh) {
                    "检查更新异常：${e.localizedMessage ?: "未知错误"}"
                } else {
                    "Update check error: ${e.localizedMessage ?: "Unknown error"}"
                },
                htmlUrl = AppUpdateSupport.RELEASES_PAGE_URL
            )
        }
    }

    private fun fetchTextBestEffort(url: String, accept: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("Accept", accept)
            .header("User-Agent", "LiteTask-Android/${BuildConfig.VERSION_NAME}")
            .build()
        return runCatching {
            updateHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                response.body?.string()
            }
        }.getOrNull()
    }

    private fun fetchSha256FromSidecar(url: String, apkName: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "LiteTask-Android/${BuildConfig.VERSION_NAME}")
            .build()
        return runCatching {
            updateHttpClient.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body ?: return@use null
                val contentLength = body.contentLength()
                if (contentLength > AppUpdateSupport.MAX_SHA256_ASSET_BYTES) return@use null
                val text = body.string()
                if (text.length > AppUpdateSupport.MAX_SHA256_ASSET_BYTES) return@use null
                AppUpdateSupport.parseSha256ChecksumText(text, apkName.ifBlank { null })
            }
        }.getOrNull()
    }

    /**
     * 在应用内下载 Release APK 并强制执行 SHA-256 摘要校验；若无有效期望摘要则拒绝自动安装。
     */
    suspend fun downloadAndVerifyApk(
        release: AppUpdateRelease,
        onProgress: (UpdateDownloadState) -> Unit
    ): UpdateDownloadState = withContext(Dispatchers.IO) {
        val isZh = AppLocaleManager.isChinese(context)
        val expectedSha = release.expectedSha256?.takeIf { AppUpdateSupport.isValidSha256Hex(it) }
        if (expectedSha == null) {
            val state = UpdateDownloadState.Error(
                if (isZh) {
                    "该版本未提供 SHA-256 校验值，出于安全考虑已禁止应用内自动安装，请前往 GitHub Release 页面确认。"
                } else {
                    "No SHA-256 checksum provided for this release. In-app install is disabled for safety; please inspect it on GitHub."
                }
            )
            onProgress(state)
            return@withContext state
        }

        if (release.apkDownloadUrl.isBlank()) {
            val state = UpdateDownloadState.Error(
                if (isZh) "当前 Release 未包含可安装的 APK 附件" else "No downloadable APK asset in this release"
            )
            onProgress(state)
            return@withContext state
        }

        val updatesDir = ensureUpdatesDir()
        val fileName = AppUpdateSupport.sanitizeFileName(
            raw = release.apkName,
            fallback = "LiteTask_${release.versionName}.apk"
        )
        val targetFile = File(updatesDir, fileName)

        return@withContext downloadMutex.withLock {
            // 若本地已缓存完整且 SHA-256 匹配的 APK（例如授权“未知应用来源”后返回），直接复用校验通过文件
            if (targetFile.exists()) {
                onProgress(UpdateDownloadState.VerifyingSha256)
                val existingSha = runCatching { AppUpdateSupport.computeFileSha256Hex(targetFile) }.getOrNull()
                if (existingSha != null && existingSha.equals(expectedSha, ignoreCase = true)) {
                    val ready = UpdateDownloadState.ReadyToInstall(targetFile.absolutePath, existingSha)
                    onProgress(ready)
                    return@withLock ready
                }
                targetFile.delete()
            }

            cleanupStaleUpdatesLocked()
            ensureUpdatesDir()
            val partFile = File(updatesDir, "$fileName.part")
            if (partFile.exists()) partFile.delete()

            val request = Request.Builder()
                .url(release.apkDownloadUrl)
                .header("User-Agent", "LiteTask-Android/${BuildConfig.VERSION_NAME}")
                .build()

            onProgress(
                UpdateDownloadState.Downloading(
                    bytesRead = 0L,
                    totalBytes = release.apkSizeBytes,
                    progress = null,
                    isConnecting = true
                )
            )

            try {
                var totalRead = 0L
                val actualSha = updateHttpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        val state = UpdateDownloadState.Error(
                            if (isZh) "APK 下载失败（HTTP ${response.code}）" else "APK download failed (HTTP ${response.code})"
                        )
                        onProgress(state)
                        return@withLock state
                    }
                    val body = response.body ?: run {
                        val state = UpdateDownloadState.Error(
                            if (isZh) "下载响应为空" else "Empty download response"
                        )
                        onProgress(state)
                        return@withLock state
                    }

                    // 建流前再次确认目录存在，避免等待握手期间被外部清理
                    ensureUpdatesDir()
                    val totalBytes = body.contentLength().takeIf { it > 0L } ?: release.apkSizeBytes
                    val buffer = ByteArray(32 * 1024)
                    val digest = MessageDigest.getInstance("SHA-256")
                    var lastEmitAt = System.currentTimeMillis()
                    var lastWindowBytes = 0L

                    onProgress(
                        UpdateDownloadState.Downloading(
                            bytesRead = 0L,
                            totalBytes = totalBytes,
                            progress = if (totalBytes > 0L) 0f else null,
                            isConnecting = false,
                            bytesPerSecond = 0L
                        )
                    )

                    body.byteStream().use { input ->
                        partFile.outputStream().buffered(64 * 1024).use { output ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = input.read(buffer)
                                if (read == -1) break
                                if (read > 0) {
                                    output.write(buffer, 0, read)
                                    digest.update(buffer, 0, read)
                                    totalRead += read
                                    lastWindowBytes += read
                                    val now = System.currentTimeMillis()
                                    val elapsedMs = now - lastEmitAt
                                    if (elapsedMs >= 200L || (totalBytes > 0L && totalRead >= totalBytes)) {
                                        val speed = if (elapsedMs > 0L) (lastWindowBytes * 1000L) / elapsedMs else 0L
                                        lastEmitAt = now
                                        lastWindowBytes = 0L
                                        val progress = if (totalBytes > 0L) {
                                            (totalRead.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                        } else {
                                            null
                                        }
                                        onProgress(
                                            UpdateDownloadState.Downloading(
                                                bytesRead = totalRead,
                                                totalBytes = totalBytes,
                                                progress = progress,
                                                isConnecting = false,
                                                bytesPerSecond = speed
                                            )
                                        )
                                    }
                                }
                            }
                            output.flush()
                        }
                    }
                    digest.digest().joinToString(separator = "") { "%02x".format(it) }
                }

                onProgress(UpdateDownloadState.VerifyingSha256)
                if (!partFile.exists() || totalRead <= 0L) {
                    partFile.delete()
                    val state = UpdateDownloadState.Error(
                        if (isZh) "下载未接收到有效安装包，请重试或使用浏览器下载" else "No valid APK data received; retry or download in browser."
                    )
                    onProgress(state)
                    return@withLock state
                }

                // 二次校验落盘文件的 SHA-256，确保与流式摘要及目标期望完全一致
                val diskSha = AppUpdateSupport.computeFileSha256Hex(partFile)
                if (!actualSha.equals(expectedSha, ignoreCase = true) ||
                    !diskSha.equals(expectedSha, ignoreCase = true)
                ) {
                    partFile.delete()
                    val state = UpdateDownloadState.Error(
                        if (isZh) {
                            "SHA-256 校验失败，已删除临时安装包！\n预期：${expectedSha.take(16)}...\n实际：${diskSha.take(16)}..."
                        } else {
                            "SHA-256 verification failed and temporary APK was removed.\nExpected: ${expectedSha.take(16)}...\nActual: ${diskSha.take(16)}..."
                        }
                    )
                    onProgress(state)
                    return@withLock state
                }

                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }

                val ready = UpdateDownloadState.ReadyToInstall(targetFile.absolutePath, diskSha)
                onProgress(ready)
                ready
            } catch (e: CancellationException) {
                partFile.delete()
                onProgress(UpdateDownloadState.Idle)
                throw e
            } catch (e: IOException) {
                partFile.delete()
                val detail = e.localizedMessage?.takeIf { it.isNotBlank() } ?: "IO error"
                val state = UpdateDownloadState.Error(
                    if (isZh) {
                        "下载连接中断或读取超时（国内直连 GitHub CDN 较慢时可重试或使用浏览器下载）：$detail"
                    } else {
                        "Download interrupted or timed out ($detail). Try again or download in browser."
                    }
                )
                onProgress(state)
                state
            } catch (e: Exception) {
                partFile.delete()
                val state = UpdateDownloadState.Error(
                    if (isZh) {
                        "下载或校验出错：${e.localizedMessage ?: "未知错误"}"
                    } else {
                        "Download or verification error: ${e.localizedMessage ?: "Unknown error"}"
                    }
                )
                onProgress(state)
                state
            }
        }
    }

    /**
     * 安装前二次复核磁盘 APK 摘要，检查安装未知应用权限后拉起系统安装界面。
     */
    fun launchInstallerOrRequestPermission(
        launcherContext: Context,
        apkFilePath: String,
        expectedSha256: String
    ): InstallLaunchResult {
        val updatesDir = File(context.filesDir, UPDATES_DIR_NAME)
        val apkFile = File(apkFilePath)
        val insideUpdatesDir = runCatching {
            apkFile.canonicalPath.startsWith(updatesDir.canonicalPath + File.separator)
        }.getOrDefault(false)

        if (!insideUpdatesDir || !apkFile.exists()) {
            return InstallLaunchResult.APK_VERIFICATION_FAILED
        }

        val actualSha = runCatching { AppUpdateSupport.computeFileSha256Hex(apkFile) }.getOrNull()
        if (actualSha == null || !actualSha.equals(expectedSha256, ignoreCase = true)) {
            apkFile.delete()
            return InstallLaunchResult.APK_VERIFICATION_FAILED
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            return runCatching {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${context.packageName}")
                ).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                launcherContext.startActivity(settingsIntent)
                InstallLaunchResult.NEEDS_UNKNOWN_SOURCES_PERMISSION
            }.getOrElse { InstallLaunchResult.LAUNCH_FAILED }
        }

        return runCatching {
            val contentUri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            launcherContext.startActivity(installIntent)
            InstallLaunchResult.INSTALLER_LAUNCHED
        }.getOrElse { InstallLaunchResult.LAUNCH_FAILED }
    }

    private fun ensureUpdatesDir(): File {
        val dir = File(context.filesDir, UPDATES_DIR_NAME)
        if (dir.isFile) dir.delete()
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun cleanupStaleUpdates() {
        if (downloadMutex.isLocked) return
        cleanupStaleUpdatesLocked()
    }

    private fun cleanupStaleUpdatesLocked() {
        val dirs = listOf(
            File(context.filesDir, UPDATES_DIR_NAME),
            File(context.cacheDir, UPDATES_DIR_NAME)
        )
        dirs.forEach { dir ->
            if (!dir.exists()) return@forEach
            dir.listFiles()?.forEach { file ->
                runCatching { file.delete() }
            }
        }
    }

    companion object {
        private const val UPDATES_DIR_NAME = "updates"
    }
}
