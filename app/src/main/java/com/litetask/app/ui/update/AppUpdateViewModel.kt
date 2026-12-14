package com.litetask.app.ui.update

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.litetask.app.data.model.AppUpdateRelease
import com.litetask.app.data.model.InstallLaunchResult
import com.litetask.app.data.model.UpdateCheckOutcome
import com.litetask.app.data.model.UpdateDownloadState
import com.litetask.app.data.repository.AppUpdateManager
import com.litetask.app.util.AppLocaleManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 应用内 GitHub Release 更新检查与安装状态管理 ViewModel。
 */
@HiltViewModel
class AppUpdateViewModel @Inject constructor(
    private val appUpdateManager: AppUpdateManager
) : ViewModel() {

    private val _isChecking = MutableStateFlow(false)
    val isChecking: StateFlow<Boolean> = _isChecking.asStateFlow()

    private val _checkOutcome = MutableStateFlow<UpdateCheckOutcome?>(null)
    val checkOutcome: StateFlow<UpdateCheckOutcome?> = _checkOutcome.asStateFlow()

    private val _dialogRelease = MutableStateFlow<AppUpdateRelease?>(null)
    val dialogRelease: StateFlow<AppUpdateRelease?> = _dialogRelease.asStateFlow()

    private val _downloadState = MutableStateFlow<UpdateDownloadState>(UpdateDownloadState.Idle)
    val downloadState: StateFlow<UpdateDownloadState> = _downloadState.asStateFlow()

    private val _installStatusMessage = MutableStateFlow<String?>(null)
    val installStatusMessage: StateFlow<String?> = _installStatusMessage.asStateFlow()

    private var hasStartedAutoCheck = false
    private var downloadJob: Job? = null

    fun getCurrentVersionName(): String = appUpdateManager.getCurrentVersionName()

    /**
     * 冷启动静默检查更新：仅当设置允许、超出检查间隔且发现未被忽略的新版本时弹出提示。
     */
    fun runStartupCheckIfNeeded() {
        if (hasStartedAutoCheck) return
        hasStartedAutoCheck = true
        viewModelScope.launch {
            val outcome = appUpdateManager.checkForUpdate(manual = false)
            _checkOutcome.value = outcome
            if (outcome is UpdateCheckOutcome.UpdateAvailable && !outcome.isIgnored) {
                _installStatusMessage.value = null
                _downloadState.value = UpdateDownloadState.Idle
                _dialogRelease.value = outcome.release
            }
        }
    }

    /**
     * 手动或在关于界面自动检查更新：绕过节流与忽略标记，反馈明确结果。
     */
    fun checkForUpdateManual(openDialogWhenAvailable: Boolean = false) {
        if (_isChecking.value) return
        viewModelScope.launch {
            _isChecking.value = true
            try {
                val outcome = appUpdateManager.checkForUpdate(manual = true)
                _checkOutcome.value = outcome
                if (openDialogWhenAvailable && outcome is UpdateCheckOutcome.UpdateAvailable) {
                    openUpdateDialog(outcome.release)
                }
            } finally {
                _isChecking.value = false
            }
        }
    }

    fun openUpdateDialog(release: AppUpdateRelease) {
        if (_dialogRelease.value?.tagName != release.tagName) {
            downloadJob?.cancel()
            _downloadState.value = UpdateDownloadState.Idle
        }
        _installStatusMessage.value = null
        _dialogRelease.value = release
    }

    fun dismissDialog() {
        downloadJob?.cancel()
        downloadJob = null
        _downloadState.value = UpdateDownloadState.Idle
        _installStatusMessage.value = null
        _dialogRelease.value = null
    }

    fun ignoreCurrentRelease() {
        val release = _dialogRelease.value ?: return
        appUpdateManager.ignoreVersion(release.versionName)
        val current = _checkOutcome.value
        if (current is UpdateCheckOutcome.UpdateAvailable && current.release.versionName == release.versionName) {
            _checkOutcome.value = current.copy(isIgnored = true)
        }
        dismissDialog()
    }

    fun startDownloadAndInstall(launcherContext: Context) {
        val release = _dialogRelease.value ?: return
        if (downloadJob?.isActive == true) return
        val previousJob = downloadJob
        _installStatusMessage.value = null
        // 同步立即进入连接态，锁住按钮防止快速连点触发并发清理竞态
        _downloadState.value = UpdateDownloadState.Downloading(
            bytesRead = 0L,
            totalBytes = release.apkSizeBytes,
            progress = null,
            isConnecting = true
        )
        downloadJob = viewModelScope.launch {
            previousJob?.cancelAndJoin()
            try {
                val result = appUpdateManager.downloadAndVerifyApk(release) { state ->
                    _downloadState.value = state
                }
                if (result is UpdateDownloadState.ReadyToInstall) {
                    installDownloadedApk(launcherContext, result.apkFilePath, result.sha256Hex)
                }
            } catch (_: CancellationException) {
                // 取消下载时由管理器清理临时分片并恢复 Idle 状态
            }
        }
    }

    fun installDownloadedApk(
        launcherContext: Context,
        apkFilePath: String,
        expectedSha256: String
    ) {
        val isZh = AppLocaleManager.isChinese(launcherContext)
        when (appUpdateManager.launchInstallerOrRequestPermission(launcherContext, apkFilePath, expectedSha256)) {
            InstallLaunchResult.INSTALLER_LAUNCHED -> {
                _installStatusMessage.value = if (isZh) {
                    "已校验 SHA-256 并打开系统安装界面"
                } else {
                    "SHA-256 verified. System installer opened."
                }
            }

            InstallLaunchResult.NEEDS_UNKNOWN_SOURCES_PERMISSION -> {
                _installStatusMessage.value = if (isZh) {
                    "请在系统设置中允许安装未知应用，授权后返回点击“立即安装”即可。"
                } else {
                    "Please allow installing unknown apps in system settings, then return and tap Install Now."
                }
            }

            InstallLaunchResult.APK_VERIFICATION_FAILED -> {
                _installStatusMessage.value = null
                _downloadState.value = UpdateDownloadState.Error(
                    if (isZh) {
                        "安装包二次 SHA-256 校验未通过，已自动移除，请重新下载。"
                    } else {
                        "APK re-verification failed and the file was removed. Please download again."
                    }
                )
            }

            InstallLaunchResult.LAUNCH_FAILED -> {
                _installStatusMessage.value = if (isZh) {
                    "无法拉起系统安装器，请点击“前往 GitHub 查看”手动下载安装。"
                } else {
                    "Unable to launch the system installer. Please open GitHub Releases manually."
                }
            }
        }
    }
}
