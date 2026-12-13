package com.litetask.app.data.ai

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.litetask.app.data.model.AMapRouteData
import com.litetask.app.data.model.AMapRouteSupport
import com.litetask.app.data.model.AccessPassData
import com.litetask.app.data.model.Category
import com.litetask.app.data.model.LinkAndPassSupport
import com.litetask.app.data.model.LinkBookmarkData
import com.litetask.app.data.model.RecurrenceEngine
import com.litetask.app.data.model.RecurrenceRuleData
import com.litetask.app.data.model.ReminderBaseTime
import com.litetask.app.data.model.ReminderConfig
import com.litetask.app.data.model.ReminderTimeUnit
import com.litetask.app.data.model.ReminderType
import com.litetask.app.data.model.Task
import com.litetask.app.data.model.TaskType
import com.litetask.app.util.AppLocaleManager
import java.text.SimpleDateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.util.Date
import java.util.Locale

/**
 * 统一解析 AI 输出 JSON 中的任务主字段、结构化目的地、子任务、提醒及附加组件草稿，并汇总共享 Prompt Schema。
 * 使用 Gson 解析，确保纯 JVM 单元测试与 Android 运行时行为完全一致。
 */
object AiTaskComponentParser {

    const val PROMPT_COMPONENT_RULES = """
- **网址与深链接 (`links`)**: 若文本中出现明确网页 URL（如文档、PR、会议链接）或 App 深链接，放入可选数组 `links`: `[{"url":"https://...","title":"简短标题","category":"WEB|CODE|DOC|VIDEO|SHOP|DEEPLINK"}]`。
- **凭证/号牌卡 (`passes`)**: 若包含会议号/入会密码、快递取件码、高铁车次座位/检票口、核销码/预约码/座位号，放入可选数组 `passes`: `[{"passType":"MEETING|PICKUP|TICKET|VERIFY|SEAT|OTHER","title":"如腾讯会议/菜鸟驿站","primaryCode":"核心号码","secondarySecret":"密码或检票口(可选)","providerName":"平台名(可选)","actionUrl":"可选直达链接"}]`。
- **周期重复规则 (`recurrence`)**: 若表达了规律循环（如"每天"、"每3天"、"工作日"、"每周三五"、"每月15号"、"每年"、"共5次"、"到月底截止"），放入可选对象 `recurrence`: `{"freq":"DAILY|WEEKLY|MONTHLY|YEARLY|INTERVAL_DAYS","interval":1,"daysOfWeek":[3,5],"dayOfMonth":15,"endType":"NEVER|AFTER_COUNT|UNTIL_DATE","remainingCount":5,"untilDate":"2026-12-31"}` (`daysOfWeek` 为 ISO 周一=1..周日=7)。"""

    const val PROMPT_JSON_FIELDS =
        """"links":[{"url":"https://...","title":"..."}],"passes":[{"passType":"MEETING","title":"...","primaryCode":"...","secondarySecret":"..."}],"recurrence":{"freq":"WEEKLY","interval":1,"daysOfWeek":[3,5],"endType":"NEVER"}"""

    private const val PROMPT_COMPONENT_RULES_EN = """
- **Links & Deep Links (`links`)**: If the input contains explicit web URLs (docs, PRs, meeting URLs) or app deep links, include optional array `links`: `[{"url":"https://...","title":"Short title","category":"WEB|CODE|DOC|VIDEO|SHOP|DEEPLINK"}]`.
- **Access Passes & Codes (`passes`)**: If the input mentions a meeting ID/passcode, parcel pickup code, train seat/gate, or booking/verification code, include optional array `passes`: `[{"passType":"MEETING|PICKUP|TICKET|VERIFY|SEAT|OTHER","title":"e.g. Zoom / Parcel Locker","primaryCode":"Main code","secondarySecret":"Passcode or gate (optional)","providerName":"Platform (optional)","actionUrl":"Optional direct URL"}]`.
- **Recurrence Rules (`recurrence`)**: If recurring (e.g., "daily", "every 3 days", "weekdays", "Wed & Fri", "15th of each month", "yearly", "5 times", "until Dec 31"), include optional object `recurrence`: `{"freq":"DAILY|WEEKLY|MONTHLY|YEARLY|INTERVAL_DAYS","interval":1,"daysOfWeek":[3,5],"dayOfMonth":15,"endType":"NEVER|AFTER_COUNT|UNTIL_DATE","remainingCount":5,"untilDate":"2026-12-31"}` (`daysOfWeek` uses ISO Mon=1..Sun=7)."""

    private const val PROMPT_JSON_FIELDS_EN =
        """"links":[{"url":"https://...","title":"..."}],"passes":[{"passType":"MEETING","title":"...","primaryCode":"...","secondarySecret":"..."}],"recurrence":{"freq":"WEEKLY","interval":1,"daysOfWeek":[3,5],"endType":"NEVER"}"""

    private const val ONE_HOUR_MILLIS = 3_600_000L

    fun buildComponentRulesPrompt(options: AiTaskParseOptions): String = buildString {
        val isZh = AppLocaleManager.isChinese()
        appendLine((if (isZh) PROMPT_COMPONENT_RULES else PROMPT_COMPONENT_RULES_EN).trimIndent())
        if (options.hasTravelTools) {
            appendLine(
                if (isZh) {
                    "- **目的地与出行方式 (`destination`)**: 若文本涉及外出的地点/店铺/车站/医院等，优先调用地图工具确认真实地点后，将结果直接写成对象 `\"destination\":{\"name\":\"地点名\",\"address\":\"详细地址\",\"lng\":116.39,\"lat\":39.90,\"adcode\":\"110101\",\"travelMode\":\"driving|transit|walking|bicycling\"}`；若工具未查到确切坐标，也可只填字符串地名。用户的默认出行偏好为 `${options.preferredTravelModeCode}`，若文本提到\"打车/开车\"用 `driving`、\"坐地铁/公交\"用 `transit`、\"步行/走路\"用 `walking`、\"骑车\"用 `bicycling`。"
                } else {
                    "- **Destination & Travel Mode (`destination`)**: If the task involves going to a place/store/station/hospital, prefer verifying it with map tools first and write `\"destination\":{\"name\":\"Place\",\"address\":\"Full address\",\"lng\":116.39,\"lat\":39.90,\"adcode\":\"110101\",\"travelMode\":\"driving|transit|walking|bicycling\"}`, or a plain string if coordinates are unavailable. User default travel mode is `${options.preferredTravelModeCode}`; infer `driving`, `transit`, `walking`, or `bicycling` when mentioned."
                }
            )
        } else {
            appendLine(
                if (isZh) {
                    "- **目的地与出行方式 (`destination`)**: 若涉及具体地点，填写清晰的地点字符串 `\"destination\":\"地点名\"`；若同时提及出行方式（开车/公交地铁/步行/骑车），可用对象 `{\"name\":\"地点名\",\"travelMode\":\"driving|transit|walking|bicycling\"}`。"
                } else {
                    "- **Destination & Travel Mode (`destination`)**: If a location is involved, provide `\"destination\":\"Place\"` or `{\"name\":\"Place\",\"travelMode\":\"driving|transit|walking|bicycling\"}` when a travel mode is mentioned."
                }
            )
        }
        if (options.anchorLocationsSummary.isNotBlank()) {
            appendLine(
                if (isZh) {
                    "- **用户常用空间锚点（如“回家/去公司/回学校”可直接参考）**: ${options.anchorLocationsSummary}"
                } else {
                    "- **Saved Anchor Locations (e.g. home/work/school)**: ${options.anchorLocationsSummary}"
                }
            )
        }
        if (options.autoSubTasks) {
            appendLine(
                if (isZh) {
                    "- **自动拆解子任务 (`subTasks`)**: 当任务包含多阶段准备或明确执行步骤时（如准备答辩、办签证、旅行清单、项目上线），主动拆解 2~6 个简洁可执行的步骤放入字符串数组 `\"subTasks\":[\"步骤1\",\"步骤2\"]`；极其简单的单步杂事可省略。"
                } else {
                    "- **Auto Subtasks (`subTasks`)**: For multi-step or preparation-heavy tasks, proactively break down 2-6 actionable steps into `\"subTasks\":[\"Step 1\",\"Step 2\"]`; omit for trivial one-step errands."
                }
            )
        }
        if (options.autoReminders) {
            appendLine(
                if (isZh) {
                    "- **自动配置提醒 (`reminders`)**: 根据用户语气中提到的提前量（如“提前半小时叫我”、“开始时提醒”、“截止前1小时”、“提前一天准备”）或重要日程需要，填入可选字符串数组 `\"reminders\"`，合法格式：`\"at_start\"`、`\"before_start_1h\"`、`\"before_start_1d\"`、`\"before_end_1h\"`、`\"before_end_1d\"`、`\"before_start:30m\"`、`\"before_end:30m\"`、`\"before_start:2h\"`。"
                } else {
                    "- **Auto Reminders (`reminders`)**: Based on lead times mentioned or importance, add optional `\"reminders\"` array using tokens: `\"at_start\"`, `\"before_start_1h\"`, `\"before_start_1d\"`, `\"before_end_1h\"`, `\"before_end_1d\"`, `\"before_start:30m\"`, `\"before_end:30m\"`, `\"before_start:2h\"`."
                }
            )
        }
    }.trim()

    fun buildJsonFieldsExample(options: AiTaskParseOptions): String = buildString {
        val isZh = AppLocaleManager.isChinese()
        append(if (isZh) PROMPT_JSON_FIELDS else PROMPT_JSON_FIELDS_EN)
        if (options.autoSubTasks) {
            append(if (isZh) ""","subTasks":["步骤1","步骤2"]""" else ""","subTasks":["Step 1","Step 2"]""")
        }
        if (options.autoReminders) {
            append(""","reminders":["at_start","before_start:30m"]""")
        }
    }

    /**
     * 统一解析 AI 返回的任务 JSON 数组。
     * 注意区分两种状态：
     * - AI 明确输出空数组 `[]` -> `Result.success(emptyList())`
     * - AI 返回无法解析的乱码/非 JSON 文本 -> `Result.failure(...)`（不再静默吞掉错误）
     */
    suspend fun parseTaskArrayFromAiOutput(
        rawContent: String,
        originalText: String,
        categories: List<Category>,
        options: AiTaskParseOptions = AiTaskParseOptions(),
        nowMillis: Long = System.currentTimeMillis(),
        existingTaskLookup: suspend (Long) -> Task? = { null }
    ): Result<List<Task>> = runCatching {
        val jsonArray = extractTaskJsonArray(rawContent)
            ?: throw IllegalArgumentException(
                if (AppLocaleManager.isChinese()) "AI 返回内容中不包含合法的任务 JSON 数组"
                else "AI response does not contain a valid task JSON array"
            )

        val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
        val fallbackIsoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.ROOT)
        val fallbackDateOnlyFormat = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)

        val tasks = mutableListOf<Task>()
        for (elem in jsonArray) {
            val obj = elem.asJsonObjectOrNull() ?: continue
            val taskIdFromJson = (obj.optLong("id") ?: 0L).takeIf { it > 0L }
            val existingTask = if (taskIdFromJson != null) existingTaskLookup(taskIdFromJson) else null

            val rawTitle = obj.optStr("title")
            val title = rawTitle ?: existingTask?.title ?: continue
            val description = obj.optStr("description") ?: existingTask?.description ?: ""
            val startStr = obj.optStr("startTime") ?: obj.optStr("start_time")
            val endStr = obj.optStr("endTime") ?: obj.optStr("end_time") ?: obj.optStr("deadline")
            val typeName = obj.optStr("type") ?: obj.optStr("category")

            val startTime = parseDateTimeMillis(startStr, dateFormat, fallbackIsoFormat, fallbackDateOnlyFormat)
                ?: existingTask?.startTime
                ?: nowMillis
            val rawEndTime = parseDateTimeMillis(endStr, dateFormat, fallbackIsoFormat, fallbackDateOnlyFormat)
                ?: existingTask?.deadline
                ?: (startTime + ONE_HOUR_MILLIS)
            val endTime = if (rawEndTime <= startTime) startTime + ONE_HOUR_MILLIS else rawEndTime

            val categoryId = when {
                !typeName.isNullOrBlank() -> {
                    categories.find { it.name.equals(typeName, ignoreCase = true) }?.id
                        ?: existingTask?.categoryId
                        ?: categories.firstOrNull { it.isDefault }?.id
                        ?: categories.firstOrNull()?.id
                        ?: 1L
                }
                existingTask != null -> existingTask.categoryId
                else -> categories.firstOrNull { it.isDefault }?.id ?: categories.firstOrNull()?.id ?: 1L
            }
            val legacyType = if (!typeName.isNullOrBlank()) {
                resolveLegacyTaskType(typeName)
            } else {
                existingTask?.type ?: TaskType.WORK
            }

            val task = if (existingTask != null) {
                val stillExpired = existingTask.isExpired && endTime <= nowMillis
                existingTask.copy(
                    title = title,
                    description = description,
                    startTime = startTime,
                    deadline = endTime,
                    type = legacyType,
                    categoryId = categoryId,
                    originalVoiceText = originalText.ifBlank { existingTask.originalVoiceText },
                    isExpired = stillExpired,
                    expiredAt = if (stillExpired) existingTask.expiredAt else null
                )
            } else {
                Task(
                    title = title,
                    description = description,
                    startTime = startTime,
                    deadline = endTime,
                    type = legacyType,
                    categoryId = categoryId,
                    originalVoiceText = originalText
                )
            }

            parseDestinationField(task, obj.get("destination"), options.preferredTravelModeCode)
            if (options.autoSubTasks) {
                task.parsedSubTasks = parseSubTasksField(obj, task.title)
            }
            if (options.autoReminders) {
                task.parsedReminders = parseRemindersField(obj)
            }
            applyParsedExtras(task, obj)
            tasks.add(task)
        }
        tasks
    }

    fun applyParsedExtras(task: Task, rawJsonObject: String) {
        val obj = runCatching { JsonParser.parseString(rawJsonObject).asJsonObject }.getOrNull() ?: return
        applyParsedExtras(task, obj)
    }

    internal fun applyParsedExtras(task: Task, obj: JsonObject) {
        val parsedLinks = mutableListOf<LinkBookmarkData>()
        val seenUrls = HashSet<String>()

        obj.getAsJsonArrayOrNull("links")?.forEach { elem ->
            val item = elem.asJsonObjectOrNull() ?: return@forEach
            val rawUrl = item.optStr("url") ?: return@forEach
            val normalizedUrl = LinkAndPassSupport.normalizeLaunchUrl(rawUrl)
            if (normalizedUrl.isBlank() || !seenUrls.add(normalizedUrl.lowercase())) return@forEach

            val rawTitle = item.optStr("title")
            val brand = LinkAndPassSupport.resolveBrandMeta(normalizedUrl, item.optStr("category") ?: item.optStr("linkCategory"))
            parsedLinks.add(
                LinkBookmarkData(
                    url = normalizedUrl,
                    title = rawTitle?.takeIf { it.isNotBlank() } ?: brand.brandName,
                    linkCategory = brand.category.code,
                    note = item.optStr("note")
                )
            )
        }
        task.parsedLinks = parsedLinks

        val parsedPasses = mutableListOf<AccessPassData>()
        val seenCodes = HashSet<String>()
        obj.getAsJsonArrayOrNull("passes")?.forEach { elem ->
            val item = elem.asJsonObjectOrNull() ?: return@forEach
            val primaryCode = (item.optStr("primaryCode") ?: item.optStr("primary_code") ?: item.optStr("code"))
                ?.trim()
                ?.takeIf { it.isNotBlank() }
                ?: return@forEach
            if (!seenCodes.add(primaryCode.lowercase())) return@forEach

            val passType = LinkAndPassSupport.AccessPassType.fromCode(
                item.optStr("passType") ?: item.optStr("pass_type") ?: item.optStr("type")
            ).code
            val title = item.optStr("title")
                ?.takeIf { it.isNotBlank() }
                ?: LinkAndPassSupport.AccessPassType.fromCode(passType).label
            val secret = item.optStr("secondarySecret") ?: item.optStr("secondary_secret") ?: item.optStr("secret")
            val provider = item.optStr("providerName") ?: item.optStr("provider_name") ?: item.optStr("provider")
            val actionUrl = (item.optStr("actionUrl") ?: item.optStr("action_url"))
                ?.let { LinkAndPassSupport.normalizeLaunchUrl(it) }
                ?.takeIf { it.isNotBlank() }

            parsedPasses.add(
                AccessPassData(
                    passType = passType,
                    title = title,
                    primaryCode = primaryCode,
                    secondarySecret = secret,
                    providerName = provider,
                    actionUrl = actionUrl
                )
            )
        }
        task.parsedPasses = parsedPasses
        task.parsedRecurrence = parseRecurrenceObject(obj)
    }

    private fun extractTaskJsonArray(rawContent: String): JsonArray? {
        val cleaned = stripMarkdownFences(rawContent)
        runCatching { JsonParser.parseString(cleaned) }.getOrNull()?.let { parsed ->
            unwrapJsonArray(parsed)?.let { return it }
        }

        // 从夹杂说明文字的文本中定位 JSON 数组或对象边界
        val arrayCandidates = buildList {
            val firstIdx = cleaned.indexOf('[')
            val lastIdx = cleaned.lastIndexOf(']')
            if (firstIdx in 0 until lastIdx) {
                add(cleaned.substring(firstIdx, lastIdx + 1))
            }
            val firstObjIdx = cleaned.indexOf('{')
            val lastObjIdx = cleaned.lastIndexOf('}')
            if (firstObjIdx in 0 until lastObjIdx) {
                add(cleaned.substring(firstObjIdx, lastObjIdx + 1))
            }
        }
        for (slice in arrayCandidates) {
            val parsed = runCatching { JsonParser.parseString(slice) }.getOrNull() ?: continue
            unwrapJsonArray(parsed)?.let { return it }
        }
        return null
    }

    private fun unwrapJsonArray(element: JsonElement): JsonArray? = when {
        element.isJsonArray -> element.asJsonArray
        element.isJsonObject -> {
            val obj = element.asJsonObject
            obj.getAsJsonArrayOrNull("tasks")
                ?: obj.getAsJsonArrayOrNull("items")
                ?: obj.getAsJsonArrayOrNull("data")
                ?: if (obj.has("title")) JsonArray().apply { add(obj) } else null
        }
        else -> null
    }

    private fun stripMarkdownFences(raw: String): String {
        var clean = raw.trim()
        if (clean.startsWith("```")) {
            val firstNewline = clean.indexOf('\n')
            clean = if (firstNewline != -1) {
                clean.substring(firstNewline + 1)
            } else {
                clean.removePrefix("```json").removePrefix("```")
            }
        }
        if (clean.endsWith("```")) {
            clean = clean.removeSuffix("```")
        }
        return clean.trim()
    }

    private fun parseDateTimeMillis(
        raw: String?,
        primary: SimpleDateFormat,
        isoFallback: SimpleDateFormat,
        dateOnlyFallback: SimpleDateFormat
    ): Long? {
        val text = raw?.trim()?.takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) } ?: return null
        return runCatching { primary.parse(text)?.time }.getOrNull()
            ?: runCatching { isoFallback.parse(text.take(16))?.time }.getOrNull()
            ?: runCatching { dateOnlyFallback.parse(text.take(10))?.time }.getOrNull()
    }

    private fun resolveLegacyTaskType(typeName: String): TaskType = when {
        typeName.contains("工作") || typeName.equals("WORK", ignoreCase = true) -> TaskType.WORK
        typeName.contains("生活") || typeName.equals("LIFE", ignoreCase = true) ||
            typeName.equals("PERSONAL", ignoreCase = true) -> TaskType.LIFE
        typeName.contains("学习") || typeName.equals("STUDY", ignoreCase = true) ||
            typeName.equals("LEARN", ignoreCase = true) -> TaskType.STUDY
        typeName.contains("紧急") || typeName.equals("URGENT", ignoreCase = true) ||
            typeName.equals("EMERGENCY", ignoreCase = true) -> TaskType.URGENT
        else -> TaskType.WORK
    }

    private fun parseDestinationField(
        task: Task,
        destinationElement: JsonElement?,
        preferredTravelModeCode: String
    ) {
        val fallbackMode = AMapRouteSupport.TravelMode.fromCode(preferredTravelModeCode).code
        task.parsedTravelMode = fallbackMode
        if (destinationElement == null || destinationElement.isJsonNull) return

        when {
            destinationElement.isJsonPrimitive -> {
                val destStr = runCatching { destinationElement.asString }.getOrNull()
                    ?.trim()
                    ?.takeIf {
                        it.isNotEmpty() &&
                            !it.equals("null", ignoreCase = true) &&
                            it != "无" &&
                            !it.equals("none", ignoreCase = true) &&
                            !it.equals("n/a", ignoreCase = true)
                    }
                if (destStr != null) {
                    task.parsedDestination = destStr
                }
            }
            destinationElement.isJsonObject -> {
                val destObj = destinationElement.asJsonObject
                val name = (destObj.optStr("name")
                    ?: destObj.optStr("endName")
                    ?: destObj.optStr("end_name")
                    ?: destObj.optStr("destination"))
                    ?.takeIf {
                        !it.equals("null", ignoreCase = true) &&
                            it != "无" &&
                            !it.equals("none", ignoreCase = true) &&
                            !it.equals("n/a", ignoreCase = true)
                    }
                    ?: return
                val address = destObj.optStr("address") ?: destObj.optStr("endAddress") ?: destObj.optStr("end_address")
                val lng = destObj.optDouble("lng")
                    ?: destObj.optDouble("endLng")
                    ?: destObj.optDouble("end_lng")
                    ?: destObj.optDouble("longitude")
                    ?: 0.0
                val lat = destObj.optDouble("lat")
                    ?: destObj.optDouble("endLat")
                    ?: destObj.optDouble("end_lat")
                    ?: destObj.optDouble("latitude")
                    ?: 0.0
                val adcode = destObj.optStr("adcode")
                val travelModeRaw = destObj.optStr("travelMode") ?: destObj.optStr("travel_mode") ?: fallbackMode
                val travelMode = AMapRouteSupport.TravelMode.fromCode(travelModeRaw).code

                task.parsedDestination = name
                task.parsedTravelMode = travelMode
                if (lng != 0.0 && lat != 0.0) {
                    task.parsedRouteSpec = AMapRouteData(
                        startName = if (AppLocaleManager.isChinese()) "我的位置" else "My Location",
                        endName = name,
                        endAddress = address,
                        endLat = lat,
                        endLng = lng,
                        adcode = adcode,
                        travelMode = travelMode
                    )
                }
            }
        }
    }

    private fun parseSubTasksField(root: JsonObject, taskTitle: String): List<String> {
        val rawArray = root.getAsJsonArrayOrNull("subTasks")
            ?: root.getAsJsonArrayOrNull("sub_tasks")
            ?: root.getAsJsonArrayOrNull("subtasks")
            ?: return emptyList()

        val titleKey = SubTaskGenerationSupport.normalizeForDedup(taskTitle)
        val seen = HashSet<String>()
        val result = mutableListOf<String>()

        for (elem in rawArray) {
            val rawText = when {
                elem.isJsonPrimitive -> runCatching { elem.asString }.getOrNull()
                elem.isJsonObject -> {
                    val o = elem.asJsonObject
                    o.optStr("content") ?: o.optStr("step") ?: o.optStr("title")
                }
                else -> null
            } ?: continue

            val cleaned = SubTaskGenerationSupport.cleanSingleStepText(rawText) ?: continue
            val dedupKey = SubTaskGenerationSupport.normalizeForDedup(cleaned)
            if (dedupKey.isEmpty() || dedupKey == titleKey || !seen.add(dedupKey)) continue
            result.add(cleaned)
            if (result.size >= 8) break
        }
        return result
    }

    private fun parseRemindersField(root: JsonObject): List<ReminderConfig> {
        val arr = root.getAsJsonArrayOrNull("reminders") ?: return emptyList()
        val configs = mutableListOf<ReminderConfig>()
        val seenKeys = HashSet<String>()

        for (elem in arr) {
            val config = when {
                elem.isJsonPrimitive -> runCatching { elem.asString }.getOrNull()?.let(::parseReminderToken)
                elem.isJsonObject -> parseReminderObject(elem.asJsonObject)
                else -> null
            } ?: continue
            val key = "${config.type}_${config.customValue}_${config.customUnit}_${config.customBase}"
            if (seenKeys.add(key)) {
                configs.add(config)
            }
        }
        return configs
    }

    internal fun parseReminderToken(rawToken: String): ReminderConfig? {
        val token = rawToken.trim().lowercase(Locale.ROOT)
        if (token.isEmpty()) return null

        return when (token) {
            "at_start", "start", "on_start" -> ReminderConfig(ReminderType.AT_START)
            "before_start_1h", "before_start:1h", "before_start:60m", "before_start:60" ->
                ReminderConfig(ReminderType.BEFORE_START_1H)
            "before_start_1d", "before_start:1d", "before_start:24h" ->
                ReminderConfig(ReminderType.BEFORE_START_1D)
            "before_end_1h", "before_end:1h", "before_end:60m", "before_end:60" ->
                ReminderConfig(ReminderType.BEFORE_END_1H)
            "before_end_1d", "before_end:1d", "before_end:24h" ->
                ReminderConfig(ReminderType.BEFORE_END_1D)
            else -> {
                val match = REMINDER_TOKEN_REGEX.matchEntire(token) ?: return null
                val base = if (match.groupValues[1] == "before_end") {
                    ReminderBaseTime.BEFORE_END
                } else {
                    ReminderBaseTime.BEFORE_START
                }
                val value = match.groupValues[2].toIntOrNull()?.takeIf { it > 0 } ?: return null
                val unit = when (match.groupValues[3]) {
                    "d", "day", "days" -> ReminderTimeUnit.DAYS
                    "h", "hr", "hrs", "hour", "hours" -> ReminderTimeUnit.HOURS
                    else -> ReminderTimeUnit.MINUTES
                }
                normalizeReminderConfig(value, unit, base)
            }
        }
    }

    private fun parseReminderObject(obj: JsonObject): ReminderConfig? {
        val rawType = obj.optStr("type")?.lowercase(Locale.ROOT)
        if (rawType != null && rawType != "custom") {
            parseReminderToken(rawType)?.let { return it }
        }
        val value = (obj.optInt("value") ?: obj.optInt("customValue"))?.takeIf { it > 0 } ?: return null
        val unit = when (obj.optStr("unit")?.lowercase(Locale.ROOT)) {
            "d", "day", "days" -> ReminderTimeUnit.DAYS
            "h", "hour", "hours" -> ReminderTimeUnit.HOURS
            else -> ReminderTimeUnit.MINUTES
        }
        val base = when (obj.optStr("base")?.lowercase(Locale.ROOT)) {
            "before_end", "end" -> ReminderBaseTime.BEFORE_END
            else -> ReminderBaseTime.BEFORE_START
        }
        return normalizeReminderConfig(value, unit, base)
    }

    private fun normalizeReminderConfig(
        value: Int,
        unit: ReminderTimeUnit,
        base: ReminderBaseTime
    ): ReminderConfig {
        return when {
            base == ReminderBaseTime.BEFORE_START && unit == ReminderTimeUnit.HOURS && value == 1 ->
                ReminderConfig(ReminderType.BEFORE_START_1H)
            base == ReminderBaseTime.BEFORE_START && unit == ReminderTimeUnit.MINUTES && value == 60 ->
                ReminderConfig(ReminderType.BEFORE_START_1H)
            base == ReminderBaseTime.BEFORE_START && unit == ReminderTimeUnit.DAYS && value == 1 ->
                ReminderConfig(ReminderType.BEFORE_START_1D)
            base == ReminderBaseTime.BEFORE_END && unit == ReminderTimeUnit.HOURS && value == 1 ->
                ReminderConfig(ReminderType.BEFORE_END_1H)
            base == ReminderBaseTime.BEFORE_END && unit == ReminderTimeUnit.MINUTES && value == 60 ->
                ReminderConfig(ReminderType.BEFORE_END_1H)
            base == ReminderBaseTime.BEFORE_END && unit == ReminderTimeUnit.DAYS && value == 1 ->
                ReminderConfig(ReminderType.BEFORE_END_1D)
            else -> ReminderConfig(
                type = ReminderType.CUSTOM,
                customValue = value,
                customUnit = unit,
                customBase = base
            )
        }
    }

    private val REMINDER_TOKEN_REGEX =
        Regex("^(before_start|before_end):(\\d{1,4})(m|min|mins|minute|minutes|h|hr|hrs|hour|hours|d|day|days)?$")

    private fun parseRecurrenceObject(root: JsonObject): RecurrenceRuleData? {
        val rec = root.get("recurrence")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
        val freq = RecurrenceEngine.RecurrenceFreq.fromCode(
            rec.optStr("freq") ?: rec.optStr("frequency")
        ).code
        val interval = (rec.optInt("interval") ?: 1).coerceIn(1, 365)
        val daysOfWeek = (rec.getAsJsonArrayOrNull("daysOfWeek") ?: rec.getAsJsonArrayOrNull("days_of_week"))
            ?.mapNotNull { runCatching { it.asInt }.getOrNull() }
            ?.filter { it in 1..7 }
            ?.distinct()
            ?.sorted()
            ?: emptyList()
        val dayOfMonth = (rec.optInt("dayOfMonth") ?: rec.optInt("day_of_month"))?.coerceIn(1, 31)

        val remainingCount = (rec.optInt("remainingCount")
            ?: rec.optInt("remaining_count")
            ?: rec.optInt("count"))?.takeIf { it > 0 }
        val untilEpochMs = rec.optLong("untilEpochMs")
            ?: rec.optLong("until_epoch_ms")
            ?: (rec.optStr("untilDate") ?: rec.optStr("until_date"))?.let(::parseDateEndMillis)

        val rawEndType = rec.optStr("endType") ?: rec.optStr("end_type")
        val endType = when {
            !rawEndType.isNullOrBlank() -> RecurrenceEngine.RecurrenceEndType.fromCode(rawEndType).code
            remainingCount != null -> RecurrenceEngine.RecurrenceEndType.AFTER_COUNT.code
            untilEpochMs != null -> RecurrenceEngine.RecurrenceEndType.UNTIL_DATE.code
            else -> RecurrenceEngine.RecurrenceEndType.NEVER.code
        }
        val inheritSubTasks = rec.optBool("inheritSubTasks")
            ?: rec.optBool("inherit_subtasks")
            ?: true

        return RecurrenceRuleData(
            freq = freq,
            interval = interval,
            daysOfWeek = daysOfWeek,
            dayOfMonth = dayOfMonth,
            endType = endType,
            remainingCount = remainingCount,
            untilEpochMs = untilEpochMs,
            inheritSubTasks = inheritSubTasks
        )
    }

    private fun parseDateEndMillis(rawDate: String): Long? = runCatching {
        LocalDate.parse(rawDate.take(10))
            .atTime(23, 59, 59)
            .atZone(ZoneId.systemDefault())
            .toInstant()
            .toEpochMilli()
    }.getOrNull()

    private fun JsonObject.getAsJsonArrayOrNull(key: String) =
        get(key)?.takeIf { it.isJsonArray }?.asJsonArray

    private fun JsonElement.asJsonObjectOrNull(): JsonObject? =
        takeIf { it.isJsonObject }?.asJsonObject

    private fun JsonObject.optStr(key: String): String? =
        optPrimitive(key) { it.asString.trim().takeIf { s -> s.isNotEmpty() } }

    private fun JsonObject.optInt(key: String): Int? =
        optPrimitive(key) { it.asInt }

    private fun JsonObject.optLong(key: String): Long? =
        optPrimitive(key) { it.asLong }

    private fun JsonObject.optDouble(key: String): Double? =
        optPrimitive(key) { it.asDouble }

    private inline fun <T> JsonObject.optPrimitive(
        key: String,
        crossinline extractor: (com.google.gson.JsonPrimitive) -> T
    ): T? {
        val el = get(key) ?: return null
        if (el.isJsonNull || !el.isJsonPrimitive) return null
        return runCatching { extractor(el.asJsonPrimitive) }.getOrNull()
    }

    private fun JsonObject.optBool(key: String): Boolean? {
        val el = get(key) ?: return null
        if (el.isJsonNull || !el.isJsonPrimitive) return null
        return runCatching { el.asBoolean }.getOrNull()
    }
}
