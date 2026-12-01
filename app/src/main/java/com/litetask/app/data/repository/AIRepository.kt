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
import com.litetask.app.data.model.sortedByOrder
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

                if (isAgentEnabled) {
                    onProgress("准备启动智能助手深度模式...")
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
                    onProgress("AI 正在分析任务内容...")
                    provider.parseTasksFromText(finalKey, modelId, text, categories, imageBases64, parseOptions)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(Exception("AI 解析失败: ${e.message}", e))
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
        val currentDate = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date())
        // 提取分类列表和默认分类名
        val categoryPrompt = categories.joinToString(" | ") { it.name }
        val defaultCategory = categories.firstOrNull { it.isDefault }?.name ?: "工作"

        val systemPrompt = """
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
        
        onProgress("Agent 正在深度思考中...")

        while (retryCount < maxRetries) {
            val isForcedFinalRound = (retryCount == maxRetries - 1)
            if (isForcedFinalRound) {
                onProgress("正在收敛分析并生成最终任务结果...")
                messages.put(JSONObject().apply {
                    put("role", "user")
                    put("content", "请停止调用工具，直接基于目前掌握的信息输出最终 JSON 数组。")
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
                            "get_recent_tasks" -> "正在查阅您的最近任务列表..."
                            "search_tasks" -> "正在检索相关任务简报..."
                            "get_task_details" -> "正在获取任务的具体详情..."
                            "get_categories" -> "正在同步任务分类配置..."
                            "get_user_location" -> "正在获取您的当前位置与常用锚点..."
                            "search_nearby_location" -> "正在搜索${keywordHint?.let { "附近的 $it" } ?: "周边地点"}..."
                            "geocode_location" -> "正在解析${addressHint?.let { "“$it”的" } ?: "地点"}精确坐标..."
                            "calculate_route" -> "正在测算行程路线预计耗时..."
                            else -> "正在调用工具: $name..."
                        }
                        onProgress(progressMsg)

                        async {
                            val result = parsedArgsResult.fold(
                                onSuccess = { args ->
                                    runCatching { agentAssistant.handleToolCall(name, args) }
                                        .getOrElse { err ->
                                            if (err is kotlinx.coroutines.CancellationException) throw err
                                            "工具执行异常: ${err.message}"
                                        }
                                },
                                onFailure = { err ->
                                    "工具参数 JSON 格式无效(${err.message})，请修正参数后重试。"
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
                        Result.failure(Exception("AI 任务解析输出达到最大长度限制被截断，请精简输入或稍后重试", err))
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
        
        return Result.failure(Exception("Agent 思考次数过多或未能在限定轮次内输出有效结果"))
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
            try {
                onProgress("正在读取任务详情、已有步骤与关联信息...")
                val detail = taskRepository.getTaskByIdSync(task.id)
                val latestTask = detail?.task ?: task
                val categoryName = detail?.category?.name
                    ?: categoryRepository.getAllCategoriesSync().firstOrNull { it.id == latestTask.categoryId }?.name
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
                        add("${existingSubTasks.size}条已有步骤")
                    }
                    if (!routeDestination.isNullOrBlank()) {
                        add("目的地「$routeDestination」")
                    }
                    if (attachmentTextExcerpts.isNotEmpty()) {
                        add("${attachmentTextExcerpts.size}份附件文档")
                    }
                    if (!combinedImages.isNullOrEmpty()) {
                        add("${combinedImages.size}张参考图/PDF页")
                    }
                }
                if (contextSummaryParts.isNotEmpty()) {
                    onProgress("已整理上下文（${contextSummaryParts.joinToString("、")}）")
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
                        "正在由 ${provider.getProviderName()} 按微调意见优化步骤..."
                    } else {
                        "正在由 ${provider.getProviderName()} 拆解可落地的子任务..."
                    }
                )

                val result = provider.generateSubTasks(apiKey, modelId, generationContext, combinedImages)
                result.onSuccess { steps ->
                    onProgress("拆解与去重校验完成（共 ${steps.size} 个步骤）")
                }
                result
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(Exception("子任务生成失败: ${e.message}", e))
            }
        }
    }

    companion object {
        private val LIVE_COORD_REGEX = Regex("实时定位:\\s*(-?\\d+(?:\\.\\d+)?),(-?\\d+(?:\\.\\d+)?)")
    }
}
