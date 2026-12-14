package com.litetask.app.ui.settings

import android.app.Application
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.litetask.app.R
import com.litetask.app.data.ai.AIProviderFactory
import com.litetask.app.data.local.PreferenceManager
import com.litetask.app.data.speech.SpeechProviderFactory
import com.litetask.app.util.AppLocaleManager
import com.litetask.app.util.CalendarSyncPreferencesStore
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject
import com.litetask.app.data.model.Category
import com.litetask.app.data.model.SettingsBackupPayload
import com.litetask.app.data.model.SettingsBackupSummary
import com.litetask.app.data.model.SettingsImportStats
import com.litetask.app.data.repository.CategoryRepository
import com.litetask.app.reminder.DailyAdviceScheduler
import com.litetask.app.util.SettingsBackupCodec

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val application: Application,
    private val preferenceManager: PreferenceManager,
    private val aiProviderFactory: AIProviderFactory,
    private val speechProviderFactory: SpeechProviderFactory,
    private val categoryRepository: CategoryRepository,
    private val dailyAdviceScheduler: DailyAdviceScheduler,
    val calendarSyncStore: CalendarSyncPreferencesStore
) : ViewModel() {

    // ========== 通用状态 ==========
    
    sealed class ConnectionState {
        object Idle : ConnectionState()
        object Testing : ConnectionState()
        object Success : ConnectionState()
        data class Error(val message: String) : ConnectionState()
    }

    private val _appLanguage = MutableStateFlow(preferenceManager.getAppLanguage())
    val appLanguage: StateFlow<String> = _appLanguage.asStateFlow()

    fun getAppLanguage(): String = preferenceManager.getAppLanguage()

    fun setAppLanguage(mode: String, activity: android.app.Activity?) {
        val normalized = AppLocaleManager.normalizePreference(mode)
        preferenceManager.setAppLanguage(normalized)
        _appLanguage.value = normalized
        val needsRecreate = AppLocaleManager.applyAppLanguage(application, normalized)
        if (needsRecreate && activity != null) {
            activity.recreate()
        }
    }

    // ========== AI 配置 ==========
    
    private val _aiConnectionState = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val aiConnectionState: StateFlow<ConnectionState> = _aiConnectionState.asStateFlow()
    
    // 兼容旧代码
    val connectionState: StateFlow<ConnectionState> = _aiConnectionState

    fun getApiKey(): String? = preferenceManager.getApiKey()
    fun getApiKey(providerId: String): String? = preferenceManager.getApiKey(providerId)
    fun saveApiKey(key: String) = preferenceManager.saveApiKey(key)
    fun saveApiKey(providerId: String, key: String) = preferenceManager.saveApiKey(providerId, key)
    fun getAiProvider(): String = preferenceManager.getAiProvider()
    fun saveAiProvider(provider: String) = preferenceManager.saveAiProvider(provider)
    fun getAiModel(): String = preferenceManager.getAiModel()
    fun saveAiModel(model: String) = preferenceManager.saveAiModel(model)
    fun getCustomBaseUrl(): String = preferenceManager.getCustomBaseUrl()
    fun saveCustomBaseUrl(baseUrl: String) = preferenceManager.saveCustomBaseUrl(baseUrl)
    fun isMultimodalEnabled(providerId: String, modelId: String): Boolean =
        preferenceManager.isMultimodalEnabled(providerId, modelId)
    fun setMultimodalEnabled(providerId: String, modelId: String, enabled: Boolean) =
        preferenceManager.setMultimodalEnabled(providerId, modelId, enabled)
    
    fun isAiDestinationEnabled(): Boolean = preferenceManager.isAiDestinationEnabled()
    fun setAiDestinationEnabled(enabled: Boolean) = preferenceManager.setAiDestinationEnabled(enabled)
    
    fun isAiAgentEnabled(): Boolean = preferenceManager.isAiAgentEnabled()
    fun setAiAgentEnabled(enabled: Boolean) = preferenceManager.setAiAgentEnabled(enabled)

    fun isAiAutoSubTasksEnabled(): Boolean = preferenceManager.isAiAutoSubTasksEnabled()
    fun setAiAutoSubTasksEnabled(enabled: Boolean) = preferenceManager.setAiAutoSubTasksEnabled(enabled)

    fun isAiAutoRemindersEnabled(): Boolean = preferenceManager.isAiAutoRemindersEnabled()
    fun setAiAutoRemindersEnabled(enabled: Boolean) = preferenceManager.setAiAutoRemindersEnabled(enabled)

    fun isAutoProfileAnalysisEnabled(): Boolean = preferenceManager.isAutoProfileAnalysisEnabled()
    fun setAutoProfileAnalysisEnabled(enabled: Boolean) = preferenceManager.setAutoProfileAnalysisEnabled(enabled)
    
    fun getSupportedAiProviders(): List<Pair<String, String>> {
        return aiProviderFactory.getSupportedProviders()
    }
    
    fun getSupportedAiModels(providerId: String): List<Pair<String, String>> {
        return aiProviderFactory.getSupportedModels(providerId)
    }

    fun resetConnectionState() {
        _aiConnectionState.value = ConnectionState.Idle
    }

    fun testConnection(
        apiKey: String,
        providerId: String,
        modelId: String,
        customBaseUrl: String? = null
    ) {
        if (apiKey.isBlank() && providerId != "custom_openai") {
            _aiConnectionState.value = ConnectionState.Error(application.getString(R.string.please_enter_api_key))
            return
        }
        if (providerId == "custom_openai") {
            val baseUrl = customBaseUrl?.trim().orEmpty()
            if (baseUrl.isBlank()) {
                _aiConnectionState.value = ConnectionState.Error(
                    if (AppLocaleManager.isChinese()) "请先填写 Base URL" else "Please enter Base URL"
                )
                return
            }
            preferenceManager.saveCustomBaseUrl(baseUrl)
        }

        viewModelScope.launch {
            _aiConnectionState.value = ConnectionState.Testing
            val provider = aiProviderFactory.getProvider(providerId)
            val result = provider.testConnection(apiKey, modelId)
            
            result.onSuccess { models ->
                _aiConnectionState.value = ConnectionState.Success
                if (models.isNotEmpty()) {
                    preferenceManager.saveFetchedModels(providerId, models)
                }
            }.onFailure {
                _aiConnectionState.value = ConnectionState.Error(it.message ?: application.getString(R.string.error_connection_failed))
            }
        }
    }
    
    fun saveCustomModel(providerId: String, modelId: String) {
        preferenceManager.saveCustomModel(providerId, modelId)
    }
    
    fun deleteCustomModel(providerId: String) {
        preferenceManager.saveCustomModel(providerId, null)
    }
    
    fun clearFetchedModels(providerId: String) {
        preferenceManager.clearFetchedModels(providerId)
    }
    
    // ========== 提醒方式配置 ==========
    // (Existing reminder logic below...)
    
    // ========== 语音识别配置 ==========
    
    private val _speechConnectionState = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val speechConnectionState: StateFlow<ConnectionState> = _speechConnectionState.asStateFlow()
    
    /**
     * 获取当前语音识别服务提供商
     */
    fun getSpeechProvider(): String = preferenceManager.getSpeechProvider()
    
    /**
     * 保存语音识别服务提供商
     */
    fun saveSpeechProvider(provider: String) = preferenceManager.saveSpeechProvider(provider)
    
    /**
     * 获取语音识别服务的凭证
     */
    fun getSpeechCredential(providerId: String, credentialId: String): String? {
        return preferenceManager.getSpeechCredential(providerId, credentialId)
    }
    
    /**
     * 获取语音识别服务的所有凭证
     */
    fun getSpeechCredentials(providerId: String): Map<String, String> {
        val provider = speechProviderFactory.getProvider(providerId)
        val credentialIds = provider.getRequiredCredentials().map { it.id }
        return preferenceManager.getSpeechCredentials(providerId, credentialIds)
    }
    
    /**
     * 保存语音识别服务的凭证
     */
    fun saveSpeechCredentials(providerId: String, credentials: Map<String, String>) {
        preferenceManager.saveSpeechCredentials(providerId, credentials)
    }
    
    /**
     * 获取支持的语音识别服务列表
     */
    fun getSupportedSpeechProviders(): List<Pair<String, String>> {
        return speechProviderFactory.getSupportedProviders()
    }
    
    /**
     * 获取语音识别服务需要的凭证字段
     */
    fun getSpeechCredentialFields(providerId: String): List<com.litetask.app.data.speech.CredentialField> {
        return speechProviderFactory.getProvider(providerId).getRequiredCredentials()
    }
    
    /**
     * 重置语音识别测试状态
     */
    fun resetSpeechConnectionState() {
        _speechConnectionState.value = ConnectionState.Idle
    }
    
    /**
     * 测试语音识别服务连接
     */
    fun testSpeechConnection(providerId: String, credentials: Map<String, String>) {
        viewModelScope.launch {
            _speechConnectionState.value = ConnectionState.Testing
            val provider = speechProviderFactory.getProvider(providerId)
            val result = provider.validateCredentials(credentials)
            
            result.onSuccess {
                _speechConnectionState.value = ConnectionState.Success
            }.onFailure {
                _speechConnectionState.value = ConnectionState.Error(it.message ?: application.getString(R.string.error_connection_failed))
            }
        }
    }

    // ========== 高德地图配置 ==========
    
    private val _amapConnectionState = MutableStateFlow<ConnectionState>(ConnectionState.Idle)
    val amapConnectionState: StateFlow<ConnectionState> = _amapConnectionState.asStateFlow()

    fun getAMapKey(): String? = preferenceManager.getAMapKey()
    fun saveAMapKey(key: String) = preferenceManager.saveAMapKey(key)
    fun isLocationFootprintEnabled(): Boolean = preferenceManager.isLocationFootprintEnabled()
    fun setLocationFootprintEnabled(enabled: Boolean) = preferenceManager.setLocationFootprintEnabled(enabled)

    fun resetAMapConnectionState() {
        _amapConnectionState.value = ConnectionState.Idle
    }

    fun testAMapConnection(key: String) {
        if (key.isBlank()) {
            _amapConnectionState.value = ConnectionState.Error(
                if (AppLocaleManager.isChinese()) "请输入高德地图 Key" else "Please enter AMap Key"
            )
            return
        }

        viewModelScope.launch {
            _amapConnectionState.value = ConnectionState.Testing
            try {
                val encodedAddress = java.net.URLEncoder.encode("北京", "UTF-8")
                val urlString = "https://restapi.amap.com/v3/geocode/geo?address=$encodedAddress&output=JSON&key=$key"
                
                withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val url = java.net.URL(urlString)
                    val connection = url.openConnection() as java.net.HttpURLConnection
                    connection.requestMethod = "GET"
                    connection.connectTimeout = 5000
                    connection.readTimeout = 5000

                    if (connection.responseCode == 200) {
                        val response = connection.inputStream.bufferedReader().use { it.readText() }
                        val json = org.json.JSONObject(response)
                        if (json.optString("status") == "1") {
                            _amapConnectionState.value = ConnectionState.Success
                        } else {
                            val info = json.optString("info")
                            _amapConnectionState.value = ConnectionState.Error(
                                info.ifBlank { if (AppLocaleManager.isChinese()) "验证失败" else "Verification failed" }
                            )
                        }
                    } else {
                        _amapConnectionState.value = ConnectionState.Error("HTTP Error: ${connection.responseCode}")
                    }
                }
            } catch (e: Exception) {
                _amapConnectionState.value = ConnectionState.Error(
                    e.message ?: if (AppLocaleManager.isChinese()) "连接异常" else "Connection error"
                )
            }
        }
    }
    
    // ========== 提醒配置 ==========
    
    /**
     * 获取提醒铃声是否启用
     */
    fun isReminderSoundEnabled(): Boolean = preferenceManager.isReminderSoundEnabled()
    
    /**
     * 设置提醒铃声是否启用
     */
    fun setReminderSoundEnabled(enabled: Boolean) = preferenceManager.setReminderSoundEnabled(enabled)
    
    /**
     * 获取提醒震动是否启用
     */
    fun isReminderVibrationEnabled(): Boolean = preferenceManager.isReminderVibrationEnabled()
    
    /**
     * 设置提醒震动是否启用
     */
    fun setReminderVibrationEnabled(enabled: Boolean) = preferenceManager.setReminderVibrationEnabled(enabled)
    
    // ========== 用户偏好配置 ==========
    
    /**
     * 获取默认 FAB 操作
     */
    fun getDefaultFabAction(): String = preferenceManager.getDefaultFabAction()
    
    /**
     * 设置默认 FAB 操作
     */
    fun setDefaultFabAction(action: String) = preferenceManager.setDefaultFabAction(action)
    
    /**
     * 获取默认首页视图
     */
    fun getDefaultHomeView(): String = preferenceManager.getDefaultHomeView()
    
    /**
     * 设置默认首页视图
     */
    fun setDefaultHomeView(view: String) = preferenceManager.setDefaultHomeView(view)

    /**
     * 获取首页列表顶部搜索框是否显示
     */
    fun isTimelineSearchBarVisible(): Boolean = preferenceManager.isTimelineSearchBarVisible()

    /**
     * 设置首页列表顶部搜索框是否显示
     */
    fun setTimelineSearchBarVisible(visible: Boolean) = preferenceManager.setTimelineSearchBarVisible(visible)

    /**
     * 获取列表视图是否合并排列已过期与未过期的未完成任务
     */
    fun isTimelineExpiredMerged(): Boolean = preferenceManager.isTimelineExpiredMerged()

    /**
     * 设置列表视图是否合并排列已过期与未过期的未完成任务
     */
    fun setTimelineExpiredMerged(merged: Boolean) = preferenceManager.setTimelineExpiredMerged(merged)

    /**
     * 获取是否开启启动时自动检查 GitHub 更新
     */
    fun isAutoCheckUpdateEnabled(): Boolean = preferenceManager.isAutoCheckUpdateEnabled()

    /**
     * 设置是否开启启动时自动检查 GitHub 更新
     */
    fun setAutoCheckUpdateEnabled(enabled: Boolean) = preferenceManager.setAutoCheckUpdateEnabled(enabled)

    /**
     * 获取当前已忽略的更新版本号
     */
    fun getIgnoredUpdateVersion(): String = preferenceManager.getIgnoredUpdateVersion()

    /**
     * 清除已忽略的更新版本号
     */
    fun clearIgnoredUpdateVersion() = preferenceManager.setIgnoredUpdateVersion("")

    // ========== 每日后台定时日程规划 ==========

    fun isDailyAdviceAutoEnabled(): Boolean = preferenceManager.isDailyAdviceAutoEnabled()

    fun setDailyAdviceAutoEnabled(enabled: Boolean): Long? {
        preferenceManager.setDailyAdviceAutoEnabled(enabled)
        if (enabled) {
            preferenceManager.markDailyAdviceRescheduled()
        }
        return dailyAdviceScheduler.syncSchedule(forceTomorrow = false, checkCatchUp = false)
    }

    fun isDailyAdviceNotifyEnabled(): Boolean = preferenceManager.isDailyAdviceNotifyEnabled()

    fun setDailyAdviceNotifyEnabled(enabled: Boolean) = preferenceManager.setDailyAdviceNotifyEnabled(enabled)

    fun getDailyAdviceScheduleHour(): Int = preferenceManager.getDailyAdviceScheduleHour()

    fun getDailyAdviceScheduleMinute(): Int = preferenceManager.getDailyAdviceScheduleMinute()

    fun setDailyAdviceScheduleTime(hour: Int, minute: Int): Long? {
        preferenceManager.setDailyAdviceScheduleHour(hour)
        preferenceManager.setDailyAdviceScheduleMinute(minute)
        preferenceManager.markDailyAdviceRescheduled()
        return dailyAdviceScheduler.syncSchedule(forceTomorrow = false, checkCatchUp = false)
    }

    fun getNextDailyAdviceTriggerMillis(): Long? = dailyAdviceScheduler.getNextScheduledTriggerMillis()

    fun canScheduleExactDailyAdviceAlarms(): Boolean = dailyAdviceScheduler.canScheduleExactAlarms()

    fun getDailyAdviceLastRunAt(): Long = preferenceManager.getDailyAdviceLastRunAt()

    fun getDailyAdviceLastRunStatus(): String = preferenceManager.getDailyAdviceLastRunStatus()

    fun getDailyAdviceLastRunError(): String = preferenceManager.getDailyAdviceLastRunError()
    
    /**
     * 获取紧急任务时间范围（小时）
     */
    fun getDeadlineUrgentHours(): Int = preferenceManager.getDeadlineUrgentHours()
    
    /**
     * 设置紧急任务时间范围（小时）
     */
    fun setDeadlineUrgentHours(hours: Int) = preferenceManager.setDeadlineUrgentHours(hours)
    
    /**
     * 获取即将截止任务时间范围（小时）
     */
    fun getDeadlineSoonHours(): Int = preferenceManager.getDeadlineSoonHours()
    
    /**
     * 设置即将截止任务时间范围（小时）
     */
    fun setDeadlineSoonHours(hours: Int) = preferenceManager.setDeadlineSoonHours(hours)
    
    /**
     * 获取甘特视图默认时间粒度
     */
    fun getGanttDefaultMode(): String = preferenceManager.getGanttDefaultMode()
    
    /**
     * 设置甘特视图默认时间粒度
     */
    fun setGanttDefaultMode(mode: String) = preferenceManager.setGanttDefaultMode(mode)
    
    // ========== 分类管理 ==========
    
    val categories: Flow<List<Category>> = categoryRepository.getAllCategories()
    
    fun addCategory(category: Category) {
        viewModelScope.launch {
            categoryRepository.insertCategory(category)
        }
    }
    
    fun updateCategory(category: Category) {
        viewModelScope.launch {
            categoryRepository.updateCategory(category)
        }
    }
    
    fun deleteCategory(category: Category) {
        viewModelScope.launch {
            categoryRepository.deleteCategory(category)
        }
    }

    // ========== 配置与密钥快捷导出 / 导入恢复 ==========

    private val _settingsReloadVersion = MutableStateFlow(0)
    val settingsReloadVersion: StateFlow<Int> = _settingsReloadVersion.asStateFlow()

    fun getCurrentSettingsSummary(): SettingsBackupSummary {
        val snapshot = preferenceManager.exportSettingsSnapshot(
            includeCredentials = true,
            includePreferences = true
        )
        return SettingsBackupCodec.summarize(snapshot)
    }

    fun exportSettingsJson(
        includeCredentials: Boolean,
        includePreferences: Boolean,
        passphrase: String?
    ): String {
        val snapshot = preferenceManager.exportSettingsSnapshot(
            includeCredentials = includeCredentials,
            includePreferences = includePreferences
        )
        return SettingsBackupCodec.encode(
            payload = snapshot,
            passphrase = passphrase,
            prettyPrint = true
        )
    }

    fun importSettingsPayload(
        payload: SettingsBackupPayload,
        restoreCredentials: Boolean,
        restorePreferences: Boolean,
        preserveExistingNonEmptyKeys: Boolean
    ): SettingsImportStats {
        val stats = preferenceManager.importSettingsSnapshot(
            payload = payload,
            restoreCredentials = restoreCredentials,
            restorePreferences = restorePreferences,
            preserveExistingNonEmptyKeys = preserveExistingNonEmptyKeys
        )
        val restoredLanguage = preferenceManager.getAppLanguage()
        _appLanguage.value = restoredLanguage
        AppLocaleManager.applyAppLanguage(application, restoredLanguage)
        calendarSyncStore.refresh()
        dailyAdviceScheduler.syncSchedule(forceTomorrow = false, checkCatchUp = false)
        resetConnectionState()
        resetSpeechConnectionState()
        resetAMapConnectionState()
        _settingsReloadVersion.value = _settingsReloadVersion.value + 1
        return stats
    }
}