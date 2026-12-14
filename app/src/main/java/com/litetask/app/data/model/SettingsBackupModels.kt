package com.litetask.app.data.model

import androidx.annotation.Keep
import com.google.gson.annotations.SerializedName

/**
 * 快捷导出/导入配置（API Key、服务凭证与常规偏好）的数据模型。
 *
 * 与完整数据库备份（BackupData）分离，便于轻量跨设备迁移、剪贴板快速粘贴或加密保存。
 */
@Keep
data class SettingsBackupPayload(
    @SerializedName("format")
    val format: String = FORMAT_PLAIN,
    @SerializedName("version")
    val version: Int = CURRENT_VERSION,
    @SerializedName("exported_at")
    val exportedAt: Long = System.currentTimeMillis(),
    @SerializedName("credentials")
    val credentials: SettingsCredentialsBackup? = null,
    @SerializedName("preferences")
    val preferences: SettingsPreferencesBackup? = null
) {
    companion object {
        const val FORMAT_PLAIN = "litetask_settings"
        const val CURRENT_VERSION = 1
    }
}

@Keep
data class SettingsCredentialsBackup(
    @SerializedName("ai_provider")
    val aiProvider: String? = null,
    @SerializedName("ai_model")
    val aiModel: String? = null,
    @SerializedName("custom_base_url")
    val customBaseUrl: String? = null,
    @SerializedName("ai_api_keys")
    val aiApiKeys: Map<String, String> = emptyMap(),
    @SerializedName("ai_custom_models")
    val aiCustomModels: Map<String, String> = emptyMap(),
    @SerializedName("ai_multimodal_flags")
    val aiMultimodalFlags: Map<String, Boolean> = emptyMap(),
    @SerializedName("speech_provider")
    val speechProvider: String? = null,
    @SerializedName("speech_credentials")
    val speechCredentials: Map<String, Map<String, String>> = emptyMap(),
    @SerializedName("amap_key")
    val amapKey: String? = null
)

@Keep
data class SettingsPreferencesBackup(
    @SerializedName("default_fab_action")
    val defaultFabAction: String? = null,
    @SerializedName("default_home_view")
    val defaultHomeView: String? = null,
    @SerializedName("show_timeline_search_bar")
    val showTimelineSearchBar: Boolean? = null,
    @SerializedName("merge_timeline_expired_tasks")
    val mergeTimelineExpiredTasks: Boolean? = null,
    @SerializedName("gantt_default_mode")
    val ganttDefaultMode: String? = null,
    @SerializedName("deadline_urgent_hours")
    val deadlineUrgentHours: Int? = null,
    @SerializedName("deadline_soon_hours")
    val deadlineSoonHours: Int? = null,
    @SerializedName("reminder_sound_enabled")
    val reminderSoundEnabled: Boolean? = null,
    @SerializedName("reminder_vibration_enabled")
    val reminderVibrationEnabled: Boolean? = null,
    @SerializedName("enable_ai_destination")
    val enableAiDestination: Boolean? = null,
    @SerializedName("location_footprint_enabled")
    val locationFootprintEnabled: Boolean? = null,
    @SerializedName("enable_ai_agent")
    val enableAiAgent: Boolean? = null,
    @SerializedName("enable_ai_auto_subtasks")
    val enableAiAutoSubTasks: Boolean? = null,
    @SerializedName("enable_ai_auto_reminders")
    val enableAiAutoReminders: Boolean? = null,
    @SerializedName("enable_auto_profile_analysis")
    val enableAutoProfileAnalysis: Boolean? = null,
    @SerializedName("calendar_auto_push")
    val calendarAutoPush: Boolean? = null,
    @SerializedName("calendar_push_include_done")
    val calendarPushIncludeDone: Boolean? = null,
    @SerializedName("calendar_pull_days_ahead")
    val calendarPullDaysAhead: Int? = null,
    @SerializedName("calendar_sync_reminders")
    val calendarSyncReminders: Boolean? = null,
    @SerializedName("ics_export_include_done")
    val icsExportIncludeDone: Boolean? = null,
    @SerializedName("schedule_advice_use_calendar")
    val scheduleAdviceUseCalendar: Boolean? = null,
    @SerializedName("app_language")
    val appLanguage: String? = null,
    @SerializedName("auto_check_update_enabled")
    val autoCheckUpdateEnabled: Boolean? = null,
    @SerializedName("daily_advice_auto_enabled")
    val dailyAdviceAutoEnabled: Boolean? = null,
    @SerializedName("daily_advice_notify_enabled")
    val dailyAdviceNotifyEnabled: Boolean? = null,
    @SerializedName("daily_advice_schedule_hour")
    val dailyAdviceScheduleHour: Int? = null,
    @SerializedName("daily_advice_schedule_minute")
    val dailyAdviceScheduleMinute: Int? = null
)

@Keep
data class EncryptedSettingsEnvelope(
    @SerializedName("format")
    val format: String = FORMAT_ENCRYPTED,
    @SerializedName("version")
    val version: Int = SettingsBackupPayload.CURRENT_VERSION,
    @SerializedName("exported_at")
    val exportedAt: Long = System.currentTimeMillis(),
    @SerializedName("kdf")
    val kdf: String = KDF_PBKDF2_SHA256,
    @SerializedName("iterations")
    val iterations: Int = DEFAULT_ITERATIONS,
    @SerializedName("salt")
    val salt: String = "",
    @SerializedName("iv")
    val iv: String = "",
    @SerializedName("ciphertext")
    val ciphertext: String = ""
) {
    companion object {
        const val FORMAT_ENCRYPTED = "litetask_settings_encrypted"
        const val KDF_PBKDF2_SHA256 = "PBKDF2WithHmacSHA256"
        const val DEFAULT_ITERATIONS = 100_000
    }
}

data class SettingsBackupSummary(
    val exportedAt: Long,
    val hasCredentials: Boolean,
    val hasPreferences: Boolean,
    val configuredAiProviders: List<String>,
    val configuredSpeechProviders: List<String>,
    val hasAmapKey: Boolean,
    val hasCustomEndpoint: Boolean,
    val preferenceItemCount: Int
)

data class SettingsImportStats(
    val restoredCredentialCount: Int,
    val restoredPreferenceCount: Int,
    val preservedLocalKeyCount: Int
)

sealed class SettingsBackupInspectResult {
    data class Plain(
        val payload: SettingsBackupPayload,
        val summary: SettingsBackupSummary
    ) : SettingsBackupInspectResult()

    data class Encrypted(
        val envelope: EncryptedSettingsEnvelope
    ) : SettingsBackupInspectResult()

    data class Invalid(
        val reason: String
    ) : SettingsBackupInspectResult()
}
