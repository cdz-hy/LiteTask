package com.litetask.app.data.ai

import com.litetask.app.data.model.Category
import com.litetask.app.data.model.ReminderBaseTime
import com.litetask.app.data.model.ReminderTimeUnit
import com.litetask.app.data.model.ReminderType
import com.litetask.app.data.model.Task
import com.litetask.app.data.model.TaskType
import com.litetask.app.data.model.UserLocationEntity
import com.litetask.app.util.AppLocaleManager
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class AiTaskComponentParserTest {

    @Before
    fun setUpLocale() {
        AppLocaleManager.setTestLanguageOverride(AppLocaleManager.MODE_ZH)
    }

    @After
    fun tearDownLocale() {
        AppLocaleManager.setTestLanguageOverride(null)
    }

    private val defaultCategories = listOf(
        Category(id = 1L, name = "工作", colorHex = "#0B57D0", isDefault = true),
        Category(id = 2L, name = "生活", colorHex = "#1E8E3E", isDefault = false),
        Category(id = 3L, name = "学习", colorHex = "#7C3AED", isDefault = false)
    )

    @Test
    fun `prompt builders strictly follow autoSubTasks and autoReminders toggles`() {
        val disabledOptions = AiTaskParseOptions(
            autoSubTasks = false,
            autoReminders = false,
            hasTravelTools = false
        )
        val disabledRules = AiTaskComponentParser.buildComponentRulesPrompt(disabledOptions)
        val disabledSchema = AiTaskComponentParser.buildJsonFieldsExample(disabledOptions)
        assertFalse(disabledRules.contains("subTasks"))
        assertFalse(disabledSchema.contains("subTasks"))
        assertFalse(disabledRules.contains("reminders"))
        assertFalse(disabledSchema.contains("reminders"))

        val enabledOptions = AiTaskParseOptions(
            autoSubTasks = true,
            autoReminders = true,
            anchorLocationsSummary = "家:幸福小区(116.3,39.9)",
            preferredTravelModeCode = "transit",
            hasTravelTools = true
        )
        val enabledRules = AiTaskComponentParser.buildComponentRulesPrompt(enabledOptions)
        val enabledSchema = AiTaskComponentParser.buildJsonFieldsExample(enabledOptions)
        assertTrue(enabledRules.contains("subTasks"))
        assertTrue(enabledSchema.contains("subTasks"))
        assertTrue(enabledRules.contains("reminders"))
        assertTrue(enabledSchema.contains("reminders"))
        assertTrue(enabledRules.contains("幸福小区"))
        assertTrue(enabledRules.contains("transit"))
    }

    @Test
    fun `parseTaskArrayFromAiOutput parses structured destination subTasks and reminders when enabled`() = runBlocking {
        val rawOutput = """
            我已为您整理出日程如下：
            ```json
            [
              {
                "id": 0,
                "title": "去北京南站接人",
                "startTime": "2026-11-20 14:00",
                "endTime": "2026-11-20 13:30",
                "type": "生活",
                "description": "G102 次列车预计 14:30 到站",
                "destination": {
                  "name": "北京南站",
                  "address": "北京市丰台区永外大街车站路12号",
                  "lng": 116.378963,
                  "lat": 39.865028,
                  "adcode": "110106",
                  "travelMode": "transit"
                },
                "subTasks": [
                  "1. 确认车次 G102 实时正晚点信息",
                  "确认车次 G102 实时正晚点信息",
                  "- 携带身份证并预留进站安检时间",
                  "去北京南站接人"
                ],
                "reminders": ["at_start", "before_start:30m", "before_end:1h"]
              }
            ]
            ```
        """.trimIndent()

        val result = AiTaskComponentParser.parseTaskArrayFromAiOutput(
            rawContent = rawOutput,
            originalText = "后天下午两点坐地铁去北京南站接人，提前半小时提醒",
            categories = defaultCategories,
            options = AiTaskParseOptions(autoSubTasks = true, autoReminders = true, preferredTravelModeCode = "driving")
        )

        assertTrue(result.isSuccess)
        val tasks = result.getOrThrow()
        assertEquals(1, tasks.size)

        val task = tasks.first()
        assertEquals("去北京南站接人", task.title)
        assertEquals(2L, task.categoryId)
        assertEquals(TaskType.LIFE, task.type)
        // endTime <= startTime 时自动兜底为 startTime + 1h
        assertEquals(task.startTime + 3_600_000L, task.deadline)

        // 结构化目的地与 Coordinates 保留
        assertEquals("北京南站", task.parsedDestination)
        assertEquals("transit", task.parsedTravelMode)
        assertNotNull(task.parsedRouteSpec)
        assertEquals(116.378963, task.parsedRouteSpec!!.endLng, 0.000001)
        assertEquals(39.865028, task.parsedRouteSpec!!.endLat, 0.000001)
        assertEquals("110106", task.parsedRouteSpec!!.adcode)

        // 子任务已清洗、去重且剔除与标题重复项
        assertEquals(
            listOf("确认车次 G102 实时正晚点信息", "携带身份证并预留进站安检时间"),
            task.parsedSubTasks
        )

        // 提醒解析校验
        assertEquals(3, task.parsedReminders.size)
        assertEquals(ReminderType.AT_START, task.parsedReminders[0].type)
        assertEquals(ReminderType.CUSTOM, task.parsedReminders[1].type)
        assertEquals(30, task.parsedReminders[1].customValue)
        assertEquals(ReminderTimeUnit.MINUTES, task.parsedReminders[1].customUnit)
        assertEquals(ReminderBaseTime.BEFORE_START, task.parsedReminders[1].customBase)
        assertEquals(ReminderType.BEFORE_END_1H, task.parsedReminders[2].type)
    }

    @Test
    fun `parseTaskArrayFromAiOutput discards subTasks and reminders when settings are disabled`() = runBlocking {
        val rawOutput = """
            [
              {
                "title": "买牛奶",
                "startTime": "2026-11-20 18:00",
                "endTime": "2026-11-20 19:00",
                "type": "生活",
                "destination": "盒马鲜生",
                "subTasks": ["出门", "买牛奶", "付款"],
                "reminders": ["at_start"]
              }
            ]
        """.trimIndent()

        val result = AiTaskComponentParser.parseTaskArrayFromAiOutput(
            rawContent = rawOutput,
            originalText = "今晚去盒马鲜生买牛奶",
            categories = defaultCategories,
            options = AiTaskParseOptions(
                autoSubTasks = false,
                autoReminders = false,
                preferredTravelModeCode = "bicycling"
            )
        )

        val task = result.getOrThrow().single()
        assertEquals("盒马鲜生", task.parsedDestination)
        assertEquals("bicycling", task.parsedTravelMode)
        assertNull(task.parsedRouteSpec)
        assertTrue(task.parsedSubTasks.isEmpty())
        assertTrue(task.parsedReminders.isEmpty())
    }

    @Test
    fun `parseTaskArrayFromAiOutput separates valid empty array from malformed JSON failure`() = runBlocking {
        val emptyResult = AiTaskComponentParser.parseTaskArrayFromAiOutput(
            rawContent = "这句话里不包含待办。\n[]",
            originalText = "今天天气不错",
            categories = defaultCategories
        )
        assertTrue(emptyResult.isSuccess)
        assertTrue(emptyResult.getOrThrow().isEmpty())

        val brokenResult = AiTaskComponentParser.parseTaskArrayFromAiOutput(
            rawContent = "抱歉，我暂时无法理解您的意思，请重新输入。",
            originalText = "。。。",
            categories = defaultCategories
        )
        assertTrue(brokenResult.isFailure)
    }

    @Test
    fun `parseTaskArrayFromAiOutput clears expired flag when Agent extends existing expired task`() = runBlocking {
        val oldStart = 1_700_000_000_000L
        val existing = Task(
            id = 88L,
            title = "提交实验报告",
            description = "含实验数据",
            startTime = oldStart,
            deadline = oldStart + 3_600_000L,
            type = TaskType.STUDY,
            categoryId = 3L,
            isExpired = true,
            expiredAt = oldStart + 3_600_000L
        )
        val futureStart = "2026-12-01 09:00"
        val futureEnd = "2026-12-01 12:00"
        val result = AiTaskComponentParser.parseTaskArrayFromAiOutput(
            rawContent = """[{"id":88,"title":"提交实验报告","startTime":"$futureStart","endTime":"$futureEnd","type":"学习","description":"延期后提交"}]""",
            originalText = "把提交实验报告延后到12月1日上午",
            categories = defaultCategories,
            nowMillis = oldStart + 7_200_000L,
            existingTaskLookup = { id -> if (id == 88L) existing else null }
        )

        val updated = result.getOrThrow().single()
        assertEquals(88L, updated.id)
        assertFalse(updated.isExpired)
        assertNull(updated.expiredAt)
        assertEquals("延期后提交", updated.description)
    }

    @Test
    fun `agent anchor selection prefers valid home anchor and ignores zero coordinates`() {
        val locations = listOf(
            UserLocationEntity(id = 1L, name = "无效公司", latitude = 0.0, longitude = 0.0, locationType = UserLocationEntity.TYPE_WORK, originCount = 99),
            UserLocationEntity(id = 2L, name = "常去咖啡厅", latitude = 39.91, longitude = 116.41, locationType = UserLocationEntity.TYPE_FREQUENT, originCount = 12),
            UserLocationEntity(id = 3L, name = "望京小区", latitude = 39.99, longitude = 116.47, locationType = UserLocationEntity.TYPE_HOME, originCount = 4)
        )

        val selected = AIAgentAssistant.selectFallbackOriginLocation(locations)
        assertNotNull(selected)
        assertEquals("望京小区", selected!!.name)

        val summary = AIAgentAssistant.buildUserAnchorsSummary(locations)
        assertFalse(summary.contains("无效公司"))
        assertTrue(summary.contains("家:望京小区(116.47,39.99)"))
    }
}
