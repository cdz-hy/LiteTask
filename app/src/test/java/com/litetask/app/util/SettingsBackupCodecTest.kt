package com.litetask.app.util

import com.litetask.app.data.model.SettingsBackupInspectResult
import com.litetask.app.data.model.SettingsBackupPayload
import com.litetask.app.data.model.SettingsCredentialsBackup
import com.litetask.app.data.model.SettingsPreferencesBackup
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SettingsBackupCodecTest {

    @Before
    fun setUpLocale() {
        AppLocaleManager.setTestLanguageOverride(AppLocaleManager.MODE_ZH)
    }

    @After
    fun tearDownLocale() {
        AppLocaleManager.setTestLanguageOverride(null)
    }

    private fun samplePayload(): SettingsBackupPayload = SettingsBackupPayload(
        exportedAt = 1_765_500_000_000L,
        credentials = SettingsCredentialsBackup(
            aiProvider = "xiaomi",
            aiModel = "mimo-v2.6-pro",
            customBaseUrl = "https://proxy.example.com/v1",
            aiApiKeys = mapOf(
                "deepseek" to "sk-deepseek-secret-123",
                "xiaomi" to "sk-xiaomi-secret-456",
                "custom_openai" to "sk-custom-secret-789"
            ),
            aiCustomModels = mapOf(
                "custom_openai" to "gpt-4.1-mini"
            ),
            aiMultimodalFlags = mapOf(
                "xiaomi_mimo-v2.6-pro" to true,
                "deepseek_deepseek-flash" to false
            ),
            speechProvider = "mimo-asr",
            speechCredentials = mapOf(
                "xunfei-rtasr" to mapOf("appId" to "xf-app-01", "apiKey" to "xf-key-99"),
                "mimo-asr" to mapOf("baseUrl" to "https://api.xiaomimimo.com/v1", "apiKey" to "mimo-asr-key")
            ),
            amapKey = "amap-web-secret-key"
        ),
        preferences = SettingsPreferencesBackup(
            defaultFabAction = "text",
            defaultHomeView = "gantt",
            showTimelineSearchBar = false,
            mergeTimelineExpiredTasks = true,
            ganttDefaultMode = "SEVEN_DAY",
            deadlineUrgentHours = 12,
            deadlineSoonHours = 36,
            reminderSoundEnabled = false,
            reminderVibrationEnabled = true,
            enableAiDestination = true,
            locationFootprintEnabled = false,
            enableAiAgent = true,
            enableAiAutoSubTasks = true,
            enableAiAutoReminders = false,
            enableAutoProfileAnalysis = false,
            calendarAutoPush = true,
            calendarPushIncludeDone = true,
            calendarPullDaysAhead = 14,
            calendarSyncReminders = false,
            icsExportIncludeDone = false,
            scheduleAdviceUseCalendar = false,
            autoCheckUpdateEnabled = false,
            dailyAdviceAutoEnabled = true,
            dailyAdviceNotifyEnabled = false,
            dailyAdviceScheduleHour = 7,
            dailyAdviceScheduleMinute = 30
        )
    )

    @Test
    fun plainJsonRoundTripPreservesAllFieldsAndSummary() {
        val original = samplePayload()
        val encoded = SettingsBackupCodec.encode(original, passphrase = null, prettyPrint = true)
        assertTrue(encoded.contains("litetask_settings"))
        assertTrue(encoded.contains("sk-deepseek-secret-123"))

        val inspectResult = SettingsBackupCodec.inspect(encoded)
        assertTrue(inspectResult is SettingsBackupInspectResult.Plain)
        val plain = inspectResult as SettingsBackupInspectResult.Plain

        assertEquals(original.credentials, plain.payload.credentials)
        assertEquals(original.preferences, plain.payload.preferences)
        assertTrue(plain.summary.hasCredentials)
        assertTrue(plain.summary.hasPreferences)
        assertTrue(plain.summary.hasAmapKey)
        assertTrue(plain.summary.hasCustomEndpoint)
        assertEquals(3, plain.summary.configuredAiProviders.size)
        assertEquals(2, plain.summary.configuredSpeechProviders.size)
        assertEquals(26, plain.summary.preferenceItemCount)
    }

    @Test
    fun encryptedBackupHidesSecretsAndDecryptsOnlyWithCorrectPassphrase() {
        val original = samplePayload()
        val encoded = SettingsBackupCodec.encode(original, passphrase = "MyPass#2026")

        assertFalse("Ciphertext must not leak plaintext API key", encoded.contains("sk-deepseek-secret-123"))
        assertFalse("Ciphertext must not leak plaintext AMap key", encoded.contains("amap-web-secret-key"))
        assertTrue(encoded.contains("litetask_settings_encrypted"))

        val inspectResult = SettingsBackupCodec.inspect(encoded)
        assertTrue(inspectResult is SettingsBackupInspectResult.Encrypted)
        val envelope = (inspectResult as SettingsBackupInspectResult.Encrypted).envelope

        val wrongResult = SettingsBackupCodec.decrypt(envelope, "WrongPass")
        assertTrue(wrongResult.isFailure)

        val rightResult = SettingsBackupCodec.decrypt(envelope, "MyPass#2026")
        assertTrue(rightResult.isSuccess)
        val decrypted = rightResult.getOrThrow()
        assertEquals(original.credentials, decrypted.credentials)
        assertEquals(original.preferences, decrypted.preferences)
    }

    @Test
    fun inspectRejectsNonSettingsJsonAndCorruptedInput() {
        assertTrue(SettingsBackupCodec.inspect("   ") is SettingsBackupInspectResult.Invalid)
        assertTrue(SettingsBackupCodec.inspect("{not json") is SettingsBackupInspectResult.Invalid)
        assertTrue(
            SettingsBackupCodec.inspect("""{"version":1,"tasks":[]}""") is SettingsBackupInspectResult.Invalid
        )
        assertTrue(
            SettingsBackupCodec.inspect("""{"format":"litetask_settings","version":999}""")
                is SettingsBackupInspectResult.Invalid
        )
    }

    @Test
    fun prefsMapSnapshotAndRestorePreservesLocalKeysAndSanitizesBounds() {
        val sourcePrefs = mapOf<String, Any?>(
            "ai_provider" to "deepseek",
            "ai_model" to "deepseek-flash",
            "api_key" to "sk-ds-source",
            "api_key_deepseek" to "sk-ds-source",
            "api_key_xiaomi" to "",
            "custom_model_deepseek" to "deepseek-reasoner",
            "multimodal_deepseek_deepseek-flash" to true,
            "speech_provider" to "xunfei-rtasr",
            "speech_cred_xunfei-rtasr_appId" to "app123",
            "speech_cred_xunfei-rtasr_apiKey" to "xfkey456",
            "amap_key" to "",
            "default_fab_action" to "manual",
            "default_home_view" to "deadline",
            "show_timeline_search_bar" to false,
            "merge_timeline_expired_tasks" to true,
            "enable_ai_destination" to true,
            "auto_check_update_enabled" to false,
            "daily_advice_auto_enabled" to true,
            "daily_advice_notify_enabled" to true,
            "daily_advice_schedule_hour" to 21,
            "daily_advice_schedule_minute" to 45,
            "calendar_target_id" to 99L, // device-specific, must not be exported
            "widget_filter_12" to "TODAY" // device-specific, must not be exported
        )

        val exported = SettingsBackupCodec.buildPayloadFromPrefsMap(
            allPrefs = sourcePrefs,
            includeCredentials = true,
            includePreferences = true
        )
        assertNotNull(exported.credentials)
        assertEquals("sk-ds-source", exported.credentials?.aiApiKeys?.get("deepseek"))
        assertNull(exported.credentials?.aiApiKeys?.get("xiaomi"))
        assertEquals("app123", exported.credentials?.speechCredentials?.get("xunfei-rtasr")?.get("appId"))
        assertEquals(true, exported.preferences?.enableAiDestination)
        assertEquals(false, exported.preferences?.autoCheckUpdateEnabled)
        assertEquals(true, exported.preferences?.dailyAdviceAutoEnabled)
        assertEquals(21, exported.preferences?.dailyAdviceScheduleHour)
        assertEquals(45, exported.preferences?.dailyAdviceScheduleMinute)

        val targetExistingPrefs = mapOf<String, Any?>(
            "api_key_xiaomi" to "existing-xiaomi-key",
            "amap_key" to "existing-amap-key",
            "speech_cred_mimo-asr_apiKey" to "existing-mimo-asr-key"
        )

        val malformedPayload = exported.copy(
            preferences = exported.preferences?.copy(
                defaultFabAction = "invalid_action",
                deadlineUrgentHours = 72,
                deadlineSoonHours = 24, // invalid: urgent >= soon
                calendarPullDaysAhead = 999,
                dailyAdviceScheduleHour = 99,
                dailyAdviceScheduleMinute = -5
            )
        )

        val (updates, stats) = SettingsBackupCodec.computeRestorePlan(
            existingPrefs = targetExistingPrefs,
            payload = malformedPayload,
            restoreCredentials = true,
            restorePreferences = true,
            preserveExistingNonEmptyKeys = true
        )

        assertEquals("sk-ds-source", updates["api_key_deepseek"])
        assertEquals("sk-ds-source", updates["api_key"])
        assertFalse("Existing Xiaomi key must not be wiped", updates.containsKey("api_key_xiaomi"))
        assertFalse("Existing AMap key must not be wiped", updates.containsKey("amap_key"))
        assertFalse("Invalid FAB action should be ignored", updates.containsKey("default_fab_action"))
        assertEquals(365, updates["calendar_pull_days_ahead"])
        assertEquals(false, updates["auto_check_update_enabled"])
        assertEquals(true, updates["daily_advice_auto_enabled"])
        assertEquals(23, updates["daily_advice_schedule_hour"])
        assertEquals(0, updates["daily_advice_schedule_minute"])
        assertFalse("Invalid urgent/soon pair should not be written out of order", updates.containsKey("deadline_urgent_hours"))
        assertTrue(stats.restoredCredentialCount >= 3)
        assertTrue(stats.restoredPreferenceCount >= 3)
        assertTrue(stats.preservedLocalKeyCount >= 1)
    }

    @Test
    fun overwriteModeClearsAbsentSecretsAndTaskBackupReturnsHelpfulHint() {
        val taskBackupInspect = SettingsBackupCodec.inspect("""{"version":1,"tasks":[],"categories":[]}""")
        assertTrue(taskBackupInspect is SettingsBackupInspectResult.Invalid)
        assertTrue((taskBackupInspect as SettingsBackupInspectResult.Invalid).reason.contains("数据管理"))

        val prefsOnly = SettingsBackupCodec.buildPayloadFromPrefsMap(
            allPrefs = mapOf(
                "api_key_deepseek" to "sk-secret",
                "default_fab_action" to "voice",
                "reminder_sound_enabled" to false
            ),
            includeCredentials = false,
            includePreferences = true
        )
        assertNull(prefsOnly.credentials)
        assertNotNull(prefsOnly.preferences)
        val summary = SettingsBackupCodec.summarize(prefsOnly)
        assertFalse(summary.hasCredentials)
        assertTrue(summary.hasPreferences)

        val overwritePayload = SettingsBackupPayload(
            credentials = SettingsCredentialsBackup(
                aiProvider = "deepseek",
                aiApiKeys = mapOf("deepseek" to "sk-new"),
                amapKey = ""
            )
        )
        val (updates, _) = SettingsBackupCodec.computeRestorePlan(
            existingPrefs = mapOf(
                "api_key_deepseek" to "sk-old",
                "api_key_xiaomi" to "sk-xiaomi-old",
                "amap_key" to "amap-old"
            ),
            payload = overwritePayload,
            restoreCredentials = true,
            restorePreferences = false,
            preserveExistingNonEmptyKeys = false
        )
        assertEquals("sk-new", updates["api_key_deepseek"])
        assertEquals("", updates["api_key_xiaomi"])
        assertEquals("", updates["amap_key"])
    }
}
