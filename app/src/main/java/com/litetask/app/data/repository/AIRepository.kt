package com.litetask.app.data.repository

import android.content.Context
import com.litetask.app.data.ai.BaseOpenAICompatibleProvider
import com.litetask.app.data.ai.ScheduleAdvicePromptSupport
import com.litetask.app.data.ai.SubTaskGenerationContext
import com.litetask.app.data.ai.SubTaskGenerationMode
import com.litetask.app.data.local.UserProfileDao
import com.litetask.app.data.model.Category
import com.litetask.app.data.model.Task
import com.litetask.app.data.model.TaskComponent
import com.litetask.app.data.model.displayName
import com.litetask.app.data.model.sortedByOrder
import com.litetask.app.util.AppLocaleManager
import com.litetask.app.util.AttachmentContentReader
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

interface AIRepository {
    suspend fun parseTasksFromText(
        apiKey: String, 
        text: String,
        imageBases64: List<String>? = null,
        onProgress: (String) -> Unit = {}
    ): Result<List<Task>>

    suspend fun generateSubTasks(
        task: Task,
        additionalContext: String = "",
        imageBases64: List<String>? = null,
        mode: SubTaskGenerationMode = SubTaskGenerationMode.APPEND_NEXT,
        previousGeneratedSteps: List<String> = emptyList(),
        refinementFeedback: String = "",
        onProgress: (String) -> Unit = {}
    ): Result<List<String>>
}

@Singleton
class AIRepositoryImpl @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferenceManager: com.litetask.app.data.local.PreferenceManager,
    private val aiProviderFactory: com.litetask.app.data.ai.AIProviderFactory,
    private val categoryRepository: CategoryRepository,
    private val taskRepository: TaskRepositoryImpl,
    private val agentAssistant: com.litetask.app.data.ai.AIAgentAssistant,
    private val locationTracker: LocationTracker,
    private val userProfileDao: UserProfileDao,
    private val userLocationDao: com.litetask.app.data.local.UserLocationDao
) : AIRepository {

    override suspend fun parseTasksFromText(
        apiKey: String, 
        text: String,
        imageBases64: List<String>?,
        onProgress: (String) -> Unit
    ): Result<List<Task>> {
        val providerId = preferenceManager.getAiProvider()
        val finalKey = if (apiKey.isNotBlank() && apiKey != "DEMO_KEY") {
            apiKey
        } else {
            preferenceManager.getApiKey(providerId).orEmpty()
        }

        preferenceManager.getAiConfigError(finalKey)?.let { errorMsg ->
            return Result.failure(Exception(errorMsg))
        }

        val modelId = preferenceManager.getAiModel()
        val categories = categoryRepository.getAllCategoriesSync()
        val provider = aiProviderFactory.getProvider(providerId)

        return withContext(Dispatchers.IO) {
            try {
                locationTracker.clearPendingOrigin()
                val isAgentEnabled = preferenceManager.isAiAgentEnabled()
                val hasAMapKey = !preferenceManager.getAMapKey().isNullOrBlank()
                val anchors = runCatching { userLocationDao.getAllLocationsSync() }.getOrDefault(emptyList())
                val latestProfile = runCatching { userProfileDao.getLatestUserProfile() }.getOrNull()
                val parseOptions = com.litetask.app.data.ai.AiTaskParseOptions(
                    autoSubTasks = preferenceManager.isAiAutoSubTasksEnabled(),
                    autoReminders = preferenceManager.isAiAutoRemindersEnabled(),
                    anchorLocationsSummary = com.litetask.app.data.ai.AIAgentAssistant.buildUserAnchorsSummary(anchors),
                    preferredTravelModeCode = com.litetask.app.data.ai.DailyScheduleAdviceAssistant.matchTravelMode(
                        latestProfile?.travelPreference
                    ),
                    hasTravelTools = isAgentEnabled && hasAMapKey
                )

                val isZh = AppLocaleManager.isChinese(context)
                if (isAgentEnabled) {
                    onProgress(if (isZh) "准备启动智能助手深度模式..." else "Starting smart Agent analysis...")
                    runAgentProcess(
                        provider = provider,
                        apiKey = finalKey,
                        modelId = modelId,
                        text = text,
                        categories = categories,
                        imageBases64 = imageBases64,
                        options = parseOptions,
                        onProgress = onProgress
                    )
                } else {
                    onProgress(if (isZh) "AI 正在分析任务内容..." else "AI is analyzing tasks...")
                    provider.parseTasksFromText(finalKey, modelId, text, categories, imageBases64, parseOptions)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val prefix = if (AppLocaleManager.isChinese(context)) "AI 解析失败" else "AI parse failed"
                Result.failure(Exception("$prefix: ${e.message}", e))
            }
        }
    }

    private suspend fun runAgentProcess(
        provider: com.litetask.app.data.ai.AIProvider,
        apiKey: String,
        modelId: String,
        text: String,
        categories: List<Category>,
        imageBases64: List<String>?,
        options: com.litetask.app.data.ai.AiTaskParseOptions,
        onProgress: (String) -> Unit
    ): Result<List<Task>> {
        val isZh = AppLocaleManager.isChinese(context)
        val currentDate = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date())
        // 提取分类列表和默认分类名
        val categoryPrompt = categories.joinToString(" | ") { it.displayName(isZh) }
        val defaultCategory = categories.firstOrNull { it.isDefault }?.displayName(isZh)
            ?: if (isZh) "工作" else "Work"

        val systemPrompt = if (isZh) {
            """
            # Role: LiteTask 核心 Agent (Now: ${currentDate})
            
            # Logic & Rules:
            1. **分类**: 严禁自创，必须选一：[$categoryPrompt] (默认: $defaultCategory)。
            2. **时间**: 必须解析相对时间为 yyyy-MM-dd HH:mm。禁直接复读用户原话。
            3. **查询与修改**: 
               - 若用户想修改或延期已有任务，必须先通过 `search_tasks` 或 `get_recent_tasks` 定位 ID。
               - **Token 优化**: 简报不含描述。若必须对比描述或确认细节，调用 `get_task_details`。未变属性须保留原值。
            4. **地理位置与路线决策**:
               - 仅当任务明确涉及外出地点/店铺/车站/医院等位移语义时，调用 `search_nearby_location`（模糊附近查找，如驿站/超市）或 `geocode_location`（具体地标/地址，如北京南站/某小区），必要时再调用 `calculate_route` 测算行程耗时。
               - 静态任务（如“写周报”、“线上开会”）严禁盲目调用位置工具。
               - 查到候选地点后，优先将确切坐标与 `adcode` 直接填入 `destination` 对象中，避免后续界面重复猜测。
            5. **扩展属性与组件抽取**:
${com.litetask.app.data.ai.AiTaskComponentParser.buildComponentRulesPrompt(options)}
            6. **极简调用**: 严禁无目的调用工具；信息已充分时立即输出最终结果。
            7. **新增任务**: ID=0。回复前可用一句话简述行动，随后紧跟纯 JSON 数组。
            
            # JSON Schema:
            概述行动...
            [{"id": 0, "title": "...", "startTime": "yyyy-MM-dd HH:mm", "endTime": "yyyy-MM-dd HH:mm", "type": "分类名", "description": "...", "destination": "...", ${com.litetask.app.data.ai.AiTaskComponentParser.buildJsonFieldsExample(options)}}]
            """.trimIndent()
        } else {
            """
            # Role: LiteTask Core Agent (Now: ${currentDate})
            
            # Logic & Rules:
            1. **Category**: Pick strictly from [$categoryPrompt] (default: $defaultCategory). Never invent new categories.
            2. **Time**: Resolve relative dates/times to yyyy-MM-dd HH:mm. Never echo raw phrases.
            3. **Lookup & Edit**:
               - When modifying or postponing existing tasks, look up their IDs via `search_tasks` or `get_recent_tasks` first.
               - Call `get_task_details` only if full descriptions are needed. Preserve unchanged fields when editing.
            4. **Location & Routing**:
               - Only when a task explicitly requires traveling to a physical venue/store/station, call `search_nearby_location` or `geocode_location`, then optionally `calculate_route` for travel duration.
               - Do not call location tools for static/desk tasks.
               - Copy verified coordinates and `adcode` into the `destination` object when resolved.
            5. **Extended Properties & Components**:
${com.litetask.app.data.ai.AiTaskComponentParser.buildComponentRulesPrompt(options)}
            6. **Minimal Calls**: Avoid redundant tool calls and return results once enough information is gathered.
            7. **New Tasks**: Set ID=0. Reply with a brief one-line summary followed by a pure JSON array.
            
            # JSON Schema:
            Brief summary...
            [{"id": 0, "title": "...", "startTime": "yyyy-MM-dd HH:mm", "endTime": "yyyy-MM-dd HH:mm", "type": "Category name", "description": "...", "destination": "...", ${com.litetask.app.data.ai.AiTaskComponentParser.buildJsonFieldsExample(options)}}]
            """.trimIndent()
        }

        val messages = JSONArray().apply {
            put(JSONObject().apply { put("role", "system"); put("content", systemPrompt) })
            put(JSONObject().apply {
                put("role", "user")
                if (!imageBases64.isNullOrEmpty()) {
                    put("content", JSONArray().apply {
                        put(JSONObject().apply {
                            put("type", "text")
                            put("text", text)
                        })
                        imageBases64.forEach { base64 ->
                            put(JSONObject().apply {
                                put("type", "image_url")
                                put("image_url", JSONObject().apply {
                                    put("url", "data:image/jpeg;base64,$base64")
                                })
                            })
                        }
                    })
                } else {
                    put("content", text)
                }
            })
        }

        val tools = agentAssistant.getToolsSchema()
        val maxRetries = 12
        var retryCount = 0
        
        // 用于追踪出发地信息
        var currentOriginLng: Double? = null
        var currentOriginLat: Double? = null
        var currentOriginName: String? = null
        var currentOriginAddress = ""
        
        onProgress(if (isZh) "Agent 正在深度思考中..." else "Agent is analyzing...")

        while (retryCount < maxRetries) {
            val isForcedFinalRound = (retryCount == maxRetries - 1)
            if (isForcedFinalRound) {
                onProgress(if (isZh) "正在收敛分析并生成最终任务结果..." else "Finalizing task output...")
                messages.put(JSONObject().apply {
                    put("role", "user")
                    put(
                        "content",
                        if (isZh) "请停止调用工具，直接基于目前掌握的信息输出最终 JSON 数组。"
                        else "Stop calling tools and immediately output the final JSON array based on gathered facts."
                    )
                })
            }

            val response = provider.chatWithTools(
                apiKey = apiKey,
                model = modelId,
                messages = messages,
                tools = if (isForcedFinalRound) null else tools
            )
            if (response.isFailure) return Result.failure(response.exceptionOrNull()!!)
            
            val choice = response.getOrNull()?.optJSONArray("choices")?.optJSONObject(0)
            val message = choice?.optJSONObject("message") ?: break
            
            if (!isForcedFinalRound && message.has("tool_calls") && !message.isNull("tool_calls")) {
                messages.put(message) // 把 AI 的回复存入历史
                
                // 展示 AI 的前置思考：优先尝试 reasoning_content 字段（某些模型如 MiMo, DeepSeek R1 会把思考过程放这里）
                val reasoning = if (message.has("reasoning_content") && !message.isNull("reasoning_content")) {
                    message.optString("reasoning_content")
                } else {
                    message.optString("content")
                }
                
                if (reasoning.isNotBlank()) {
                    onProgress(reasoning)
                }

                val toolCalls = message.getJSONArray("tool_calls")
                val originMutex = Mutex()

                // 并行执行所有工具调用
                coroutineScope {
                    val jobs = (0 until toolCalls.length()).map { i ->
                        val call = toolCalls.getJSONObject(i)
                        val function = call.getJSONObject("function")
                        val name = function.getString("name")
                        val rawArgs = function.optString("arguments", "{}")
                        val callId = call.getString("id")

                        val parsedArgsResult = runCatching {
                            if (rawArgs.isBlank()) JSONObject() else JSONObject(rawArgs)
                        }
                        val keywordHint = parsedArgsResult.getOrNull()?.optString("keyword")?.takeIf { it.isNotBlank() }
                        val addressHint = parsedArgsResult.getOrNull()?.optString("address")?.takeIf { it.isNotBlank() }

                        val progressMsg = when (name) {
                            "get_recent_tasks" -> if (isZh) "正在查阅您的最近任务列表..." else "Checking recent tasks..."
                            "search_tasks" -> if (isZh) "正在检索相关任务简报..." else "Searching task summaries..."
                            "get_task_details" -> if (isZh) "正在获取任务的具体详情..." else "Loading task details..."
                            "get_categories" -> if (isZh) "正在同步任务分类配置..." else "Syncing task categories..."
                            "get_user_location" -> if (isZh) "正在获取您的当前位置与常用锚点..." else "Fetching current location and saved anchors..."
                            "search_nearby_location" -> if (isZh) {
                                "正在搜索${keywordHint?.let { "附近的 $it" } ?: "周边地点"}..."
                            } else {
                                "Searching nearby${keywordHint?.let { " for $it" } ?: ""}..."
                            }
                            "geocode_location" -> if (isZh) {
                                "正在解析${addressHint?.let { "“$it”的" } ?: "地点"}精确坐标..."
                            } else {
                                "Geocoding ${addressHint ?: "location"}..."
                            }
                            "calculate_route" -> if (isZh) "正在测算行程路线预计耗时..." else "Calculating estimated travel route..."
                            else -> if (isZh) "正在调用工具: $name..." else "Calling tool: $name..."
                        }
                        onProgress(progressMsg)

                        async {
                            val result = parsedArgsResult.fold(
                                onSuccess = { args ->
                                    runCatching { agentAssistant.handleToolCall(name, args) }
                                        .getOrElse { err ->
                                            if (err is kotlinx.coroutines.CancellationException) throw err
                                            if (isZh) "工具执行异常: ${err.message}" else "Tool execution error: ${err.message}"
                                        }
                                },
                                onFailure = { err ->
                                    if (isZh) "工具参数 JSON 格式无效(${err.message})，请修正参数后重试。"
                                    else "Invalid tool arguments JSON (${err.message}). Fix and retry."
                                }
                            )

                            // 如果是获取用户位置，提取实时经纬度进行逆地理编码并保存出发地（线程安全）
                            if (name == "get_user_location") {
                                val coordMatch = LIVE_COORD_REGEX.find(result)
                                val lng = coordMatch?.groupValues?.getOrNull(1)?.toDoubleOrNull()
                                val lat = coordMatch?.groupValues?.getOrNull(2)?.toDoubleOrNull()
                                if (lng != null && lat != null && (lng != 0.0 || lat != 0.0)) {
                                    originMutex.withLock {
                                        runCatching {
                                            currentOriginLng = lng
                                            currentOriginLat = lat
                                            val regeo = locationTracker.reverseGeocodeDetailed(lng, lat)
                                            currentOriginName = regeo.name
                                            currentOriginAddress = regeo.address
                                        }
                                    }
                                }
                            }

                            Pair(callId, result)
                        }
                    }
                    // 等待全部完成，收集结果
                    jobs.forEach { deferred ->
                        val (callId, result) = deferred.await()
                        messages.put(JSONObject().apply {
                            put("role", "tool")
                            put("tool_call_id", callId)
                            put("content", result)
                        })
                    }
                }
                retryCount++
            } else {
                // 没有 tool_calls（或强制收敛轮），解析最终任务结果
                val isTruncated = response.getOrNull()
                    ?.let { BaseOpenAICompatibleProvider.isTruncatedByLength(it) } == true
                val finalContent = message.optString("content", "")
                val parsedResult = agentAssistant.parseAgentOutputResult(finalContent, text, categories, options)
                val tasks = parsedResult.getOrElse { err ->
                    return if (isTruncated) {
                        Result.failure(
                            Exception(
                                if (isZh) "AI 任务解析输出达到最大长度限制被截断，请精简输入或稍后重试"
                                else "AI output was truncated at the max token limit. Please shorten input and retry.",
                                err
                            )
                        )
                    } else {
                        Result.failure(err)
                    }
                }

                // 暂存出发地，等待用户在确认弹窗点击保存后正式写入足迹，避免误取消污染地点统计
                val savedLng = currentOriginLng
                val savedLat = currentOriginLat
                val savedName = currentOriginName
                if (savedLng != null && savedLat != null && !savedName.isNullOrBlank()) {
                    locationTracker.stagePendingOrigin(savedName, savedLng, savedLat, currentOriginAddress)
                }

                return Result.success(tasks)
            }
        }
        
        return Result.failure(
            Exception(
                if (isZh) "Agent 思考次数过多或未能在限定轮次内输出有效结果"
                else "Agent exceeded max thinking steps without returning valid tasks."
            )
        )
    }

    override suspend fun generateSubTasks(
        task: Task,
        additionalContext: String,
        imageBases64: List<String>?,
        mode: SubTaskGenerationMode,
        previousGeneratedSteps: List<String>,
        refinementFeedback: String,
        onProgress: (String) -> Unit
    ): Result<List<String>> {
        val providerId = preferenceManager.getAiProvider()
        val apiKey = preferenceManager.getApiKey(providerId).orEmpty()
        preferenceManager.getAiConfigError(apiKey)?.let { errorMsg ->
            return Result.failure(Exception(errorMsg))
        }

        val modelId = preferenceManager.getAiModel()
        val provider = aiProviderFactory.getProvider(providerId)

        return withContext(Dispatchers.IO) {
            val isZh = AppLocaleManager.isChinese(context)
            try {
                onProgress(if (isZh) "正在读取任务详情、已有步骤与关联信息..." else "Reading task details, existing steps, and context...")
                val detail = taskRepository.getTaskByIdSync(task.id)
                val latestTask = detail?.task ?: task
                val categoryName = detail?.category?.displayName(isZh)
                    ?: categoryRepository.getAllCategoriesSync().firstOrNull { it.id == latestTask.categoryId }?.displayName(isZh)
                val existingSubTasks = detail?.subTasks?.sortedByOrder().orEmpty()
                val components = detail?.components?.mapNotNull { runCatching { it.toTaskComponent() }.getOrNull() }.orEmpty()

                val routeDestination = components
                    .filterIsInstance<TaskComponent.AMapComponent>()
                    .firstOrNull()
                    ?.data
                    ?.let { route ->
                        val addr = route.endAddress?.takeIf { it.isNotBlank() }
                        if (addr != null) "${route.endName}（$addr）" else route.endName
                    }

                val fileAttachments = components
                    .filterIsInstance<TaskComponent.FileComponent>()
                    .map { it.data }
                val attachmentNames = fileAttachments
                    .map { it.effectiveDisplayName() }
                    .filter { it.isNotBlank() }

                val remainingImageSlots = (3 - (imageBases64?.size ?: 0)).coerceAtLeast(0)
                val (attachmentTextExcerpts, attachmentVisualImages) = if (fileAttachments.isNotEmpty()) {
                    AttachmentContentReader.extractAiContextFromAttachments(
                        context = context,
                        attachments = fileAttachments,
                        includeVisualMedia = preferenceManager.isMultimodalEnabled(),
                        maxTextFiles = 4,
                        maxImages = remainingImageSlots
                    )
                } else {
                    emptyList<Pair<String, String>>() to emptyList<String>()
                }

                val combinedImages = (imageBases64.orEmpty() + attachmentVisualImages)
                    .distinct()
                    .takeIf { it.isNotEmpty() }

                val userProfile = runCatching { userProfileDao.getLatestUserProfile() }.getOrNull()
                val profileSummary = userProfile?.let {
                    ScheduleAdvicePromptSupport.formatProfileSummaryText(it, emptyList())
                }

                val contextSummaryParts = buildList {
                    if (existingSubTasks.isNotEmpty()) {
                        add(if (isZh) "${existingSubTasks.size}条已有步骤" else "${existingSubTasks.size} existing steps")
                    }
                    if (!routeDestination.isNullOrBlank()) {
                        add(if (isZh) "目的地「$routeDestination」" else "destination '$routeDestination'")
                    }
                    if (attachmentTextExcerpts.isNotEmpty()) {
                        add(if (isZh) "${attachmentTextExcerpts.size}份附件文档" else "${attachmentTextExcerpts.size} document excerpts")
                    }
                    if (!combinedImages.isNullOrEmpty()) {
                        add(if (isZh) "${combinedImages.size}张参考图/PDF页" else "${combinedImages.size} reference images/PDF pages")
                    }
                }
                if (contextSummaryParts.isNotEmpty()) {
                    onProgress(
                        if (isZh) "已整理上下文（${contextSummaryParts.joinToString("、")}）"
                        else "Prepared context (${contextSummaryParts.joinToString(", ")})"
                    )
                }

                val generationContext = SubTaskGenerationContext(
                    task = latestTask,
                    categoryName = categoryName,
                    existingSubTasks = existingSubTasks,
                    routeDestination = routeDestination,
                    attachmentNames = attachmentNames,
                    attachmentTextExcerpts = attachmentTextExcerpts,
                    userProfileSummary = profileSummary,
                    additionalContext = additionalContext,
                    mode = mode,
                    previousGeneratedSteps = previousGeneratedSteps,
                    refinementFeedback = refinementFeedback,
                    hasImages = !combinedImages.isNullOrEmpty()
                )

                onProgress(
                    if (refinementFeedback.isNotBlank()) {
                        if (isZh) "正在由 ${provider.getProviderName()} 按微调意见优化步骤..."
                        else "${provider.getProviderName()} is refining subtasks..."
                    } else {
                        if (isZh) "正在由 ${provider.getProviderName()} 拆解可落地的子任务..."
                        else "${provider.getProviderName()} is breaking down subtasks..."
                    }
                )

                val result = provider.generateSubTasks(apiKey, modelId, generationContext, combinedImages)
                result.onSuccess { steps ->
                    onProgress(
                        if (isZh) "拆解与去重校验完成（共 ${steps.size} 个步骤）"
                        else "Breakdown & deduplication done (${steps.size} steps)"
                    )
                }
                result
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                val prefix = if (isZh) "子任务生成失败" else "Subtask generation failed"
                Result.failure(Exception("$prefix: ${e.message}", e))
            }
        }
    }

    companion object {
        private val LIVE_COORD_REGEX = Regex("(?:实时定位|Live GPS):\\s*(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)")
    }
}
