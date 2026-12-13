package com.litetask.app.util

import com.litetask.app.data.ai.ScheduleAdvicePromptSupport
import com.litetask.app.data.ai.SubTaskGenerationContext
import com.litetask.app.data.ai.SubTaskGenerationSupport
import com.litetask.app.data.ai.UserProfileAnalyzer
import com.litetask.app.data.model.AIHistory
import com.litetask.app.data.model.AIHistorySource
import com.litetask.app.data.model.AMapRouteSupport
import com.litetask.app.data.model.Category
import com.litetask.app.data.model.LinkAndPassSupport
import com.litetask.app.data.model.RecurrenceEngine
import com.litetask.app.data.model.RecurrenceRuleData
import com.litetask.app.data.model.SettingsBackupInspectResult
import com.litetask.app.data.model.SettingsBackupPayload
import com.litetask.app.data.model.SettingsPreferencesBackup
import com.litetask.app.data.model.Task
import com.litetask.app.data.model.TaskType
import com.litetask.app.data.model.UserLocationEntity
import com.litetask.app.data.model.displayName
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class LocalizationSupportTest {

    @After
    fun tearDown() {
        AppLocaleManager.setTestLanguageOverride(null)
    }

    @Test
    fun resolveLanguageCode_followsSystemChineseAndFallsBackToEnglishForAllOthers() {
        assertEquals(
            AppLocaleManager.MODE_ZH,
            AppLocaleManager.resolveLanguageCode(AppLocaleManager.MODE_SYSTEM, Locale.SIMPLIFIED_CHINESE)
        )
        assertEquals(
            AppLocaleManager.MODE_ZH,
            AppLocaleManager.resolveLanguageCode(AppLocaleManager.MODE_SYSTEM, Locale("zh", "TW"))
        )
        assertEquals(
            AppLocaleManager.MODE_EN,
            AppLocaleManager.resolveLanguageCode(AppLocaleManager.MODE_SYSTEM, Locale.ENGLISH)
        )
        assertEquals(
            AppLocaleManager.MODE_EN,
            AppLocaleManager.resolveLanguageCode(AppLocaleManager.MODE_SYSTEM, Locale.JAPANESE)
        )
        assertEquals(
            AppLocaleManager.MODE_EN,
            AppLocaleManager.resolveLanguageCode(AppLocaleManager.MODE_SYSTEM, Locale.FRANCE)
        )

        // Explicit modes always override system locale
        assertEquals(
            AppLocaleManager.MODE_ZH,
            AppLocaleManager.resolveLanguageCode(AppLocaleManager.MODE_ZH, Locale.US)
        )
        assertEquals(
            AppLocaleManager.MODE_EN,
            AppLocaleManager.resolveLanguageCode(AppLocaleManager.MODE_EN, Locale.CHINA)
        )

        assertEquals(
            AppLocaleManager.MODE_ZH,
            AppLocaleManager.normalizePreference("zh-CN")
        )
        assertEquals(
            AppLocaleManager.MODE_EN,
            AppLocaleManager.normalizePreference("en_US")
        )
        assertEquals(
            AppLocaleManager.MODE_SYSTEM,
            AppLocaleManager.normalizePreference("unknown")
        )
        assertEquals(
            Locale.ENGLISH,
            AppLocaleManager.resolveLocale(AppLocaleManager.MODE_SYSTEM, Locale.GERMAN)
        )
        assertEquals(
            Locale.SIMPLIFIED_CHINESE,
            AppLocaleManager.resolveLocale(AppLocaleManager.MODE_SYSTEM, Locale.CHINA)
        )
    }

    @Test
    fun settingsBackup_preservesValidAppLanguageAndIgnoresInvalid() {
        val payload = SettingsBackupPayload(
            preferences = SettingsPreferencesBackup(appLanguage = AppLocaleManager.MODE_EN)
        )
        val encoded = SettingsBackupCodec.encode(payload, passphrase = null, prettyPrint = false)
        val inspected = SettingsBackupCodec.inspect(encoded) as SettingsBackupInspectResult.Plain
        assertEquals(AppLocaleManager.MODE_EN, inspected.payload.preferences?.appLanguage)

        val rebuilt = SettingsBackupCodec.buildPayloadFromPrefsMap(
            allPrefs = mapOf(AppLocaleManager.KEY_APP_LANGUAGE to AppLocaleManager.MODE_ZH),
            includeCredentials = false,
            includePreferences = true
        )
        assertEquals(AppLocaleManager.MODE_ZH, rebuilt.preferences?.appLanguage)

        val (validUpdates, _) = SettingsBackupCodec.computeRestorePlan(
            existingPrefs = emptyMap(),
            payload = payload,
            restoreCredentials = false,
            restorePreferences = true,
            preserveExistingNonEmptyKeys = true
        )
        assertEquals(AppLocaleManager.MODE_EN, validUpdates[AppLocaleManager.KEY_APP_LANGUAGE])

        val invalidPayload = SettingsBackupPayload(
            preferences = SettingsPreferencesBackup(appLanguage = "fr")
        )
        val (invalidUpdates, _) = SettingsBackupCodec.computeRestorePlan(
            existingPrefs = emptyMap(),
            payload = invalidPayload,
            restoreCredentials = false,
            restorePreferences = true,
            preserveExistingNonEmptyKeys = true
        )
        assertFalse(invalidUpdates.containsKey(AppLocaleManager.KEY_APP_LANGUAGE))
    }

    @Test
    fun categoryAndLocationLabels_adaptCleanlyInBothLanguages() {
        val work = Category(id = 1L, name = "工作", colorHex = "#0B57D0", isDefault = true)
        val study = Category(id = 3L, name = "学习", colorHex = "#65558F", isDefault = true)
        val custom = Category(id = 9L, name = "健身", colorHex = "#FF9800", isDefault = false)

        assertEquals("Work", work.displayName(isChinese = false))
        assertEquals("Study", study.displayName(isChinese = false))
        assertEquals("工作", work.displayName(isChinese = true))
        assertEquals("健身", custom.displayName(isChinese = false))

        assertEquals("Home", UserLocationEntity.localizedTypeLabel(UserLocationEntity.TYPE_HOME, isChinese = false))
        assertEquals("Work", UserLocationEntity.localizedTypeLabel(UserLocationEntity.TYPE_WORK, isChinese = false))
        assertEquals("School", UserLocationEntity.localizedTypeLabel(UserLocationEntity.TYPE_SCHOOL, isChinese = false))
        assertEquals("Frequent", UserLocationEntity.localizedTypeLabel(UserLocationEntity.TYPE_FREQUENT, isChinese = false))
        assertEquals("公司", UserLocationEntity.localizedTypeLabel(UserLocationEntity.TYPE_WORK, isChinese = true))
    }

    @Test
    fun englishMode_formatsDomainModelsAndAiPromptsWithoutChineseLeakage() {
        AppLocaleManager.setTestLanguageOverride(AppLocaleManager.MODE_EN)

        val ruleSummary = RecurrenceEngine.formatRuleSummary(
            RecurrenceRuleData(
                freq = "WEEKLY",
                interval = 2,
                daysOfWeek = listOf(1, 5),
                endType = "AFTER_COUNT",
                remainingCount = 3
            ),
            isChinese = false
        )
        assertEquals("Every 2w (Mon, Fri) · 3 left", ruleSummary)
        assertEquals("Wed", RecurrenceEngine.dayOfWeekShortLabel(3, isChinese = false))

        assertEquals("Transit", AMapRouteSupport.TravelMode.TRANSIT.localizedLabel(isChinese = false))
        assertEquals("Avoid Tolls", AMapRouteSupport.DrivingStrategy.AVOID_TOLL.localizedLabel(isChinese = false))
        assertEquals("~30m · 12.5km", AMapRouteSupport.formatEtaSummary(1800, 12500))
        assertTrue(AMapRouteSupport.isDefaultOriginLabel("My Location"))
        assertTrue(AMapRouteSupport.isDefaultOriginLabel("Current Location"))

        assertEquals("Code", LinkAndPassSupport.LinkCategory.CODE.localizedLabel(isChinese = false))
        assertEquals("Pickup Code", LinkAndPassSupport.AccessPassType.PICKUP.localizedLabel(isChinese = false))

        val now = 1_700_000_000_000L
        val horizon = SubTaskGenerationSupport.evaluateTimeHorizon(
            startTime = now,
            deadline = now + 2L * 3600_000L,
            nowMillis = now
        )
        assertEquals("Due in 2h", horizon.remainingDesc)

        val subTaskPrompt = SubTaskGenerationSupport.buildSystemPrompt(
            context = SubTaskGenerationContext(
                task = Task(
                    id = 1L,
                    title = "Prepare Q4 design review",
                    type = TaskType.WORK,
                    startTime = now,
                    deadline = now + 4L * 3600_000L
                ),
                categoryName = "Work"
            ),
            nowMillis = now
        )
        assertTrue(subTaskPrompt.contains("Smart Task Breakdown Assistant"))
        assertTrue(subTaskPrompt.contains("Time Window:"))
        assertFalse(subTaskPrompt.contains("子任务"))

        val advicePrompt = ScheduleAdvicePromptSupport.buildDirectUserPrompt(
            currentDate = "2026-12-13 10:00 Sunday",
            profileText = "User Profile: Completion 80%",
            tasksText = "No pending tasks",
            recentFocusText = "2 sessions (50m)",
            toneHint = "Concise",
            freeSlotsText = "10:00-12:00(120m)"
        )
        assertTrue(advicePrompt.contains("Current Time:"))
        assertTrue(advicePrompt.contains("Upcoming & Overdue Tasks:"))
        assertTrue(advicePrompt.contains("High | Medium | Low"))
        assertTrue(advicePrompt.contains("Concise"))

        val emptyProfileHistory = UserProfileAnalyzer.formatAiHistoryForPrompt(emptyList(), 5)
        assertEquals("No AI interaction logs.", emptyProfileHistory)

        val formattedHistory = UserProfileAnalyzer.formatAiHistoryForPrompt(
            listOf(
                AIHistory(id = 1L, content = "Book flight to Seattle", sourceType = AIHistorySource.VOICE, parsedCount = 1, isSuccess = true),
                AIHistory(id = 2L, content = "", sourceType = AIHistorySource.SUBTASK, parsedCount = 3, isSuccess = true, targetTitle = "Ship v2.0")
            ),
            limit = 5
        )
        assertTrue(formattedHistory.contains("[Voice] Book flight to Seattle"))
        assertTrue(formattedHistory.contains("[Subtasks] Target 'Ship v2.0'"))
    }
}
