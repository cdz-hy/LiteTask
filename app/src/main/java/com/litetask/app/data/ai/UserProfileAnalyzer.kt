package com.litetask.app.data.ai

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.litetask.app.data.local.AIHistoryDao
import com.litetask.app.data.local.CategoryDao
import com.litetask.app.data.local.FocusSessionDao
import com.litetask.app.data.local.PreferenceManager
import com.litetask.app.data.local.TaskComponentDao
import com.litetask.app.data.local.TaskDao
import com.litetask.app.data.local.UserLocationDao
import com.litetask.app.data.local.UserProfileDao
import com.litetask.app.data.model.AMapRouteSupport
import com.litetask.app.data.model.AMapRouteSupport.resolvedTravelMode
import com.litetask.app.data.model.Category
import com.litetask.app.data.model.ComponentType
import com.litetask.app.data.model.FocusSessionEntity
import com.litetask.app.data.model.LinkAndPassSupport
import com.litetask.app.data.model.RecurrenceEngine
import com.litetask.app.data.model.Task
import com.litetask.app.data.model.TaskComponent
import com.litetask.app.data.model.TaskComponentEntity
import com.litetask.app.data.model.TaskDetailComposite
import com.litetask.app.data.model.UserLocationEntity
import com.litetask.app.data.model.UserProfileHistoryEntity
import com.litetask.app.data.model.displayName
import com.litetask.app.util.AppLocaleManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.ZoneId
import java.util.Calendar
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 分析步骤状态
 */
sealed class AnalysisStep {
    data class Thinking(val message: String) : AnalysisStep()
    data class CallingTool(val toolName: String, val description: String) : AnalysisStep()
    data class ToolResult(val toolName: String, val summary: String) : AnalysisStep()
    data class Reasoning(val content: String) : AnalysisStep()
    data class Complete(val result: UserProfileHistoryEntity) : AnalysisStep()
    data class Error(val message: String) : AnalysisStep()
}

/**
 * 个人画像单飞任务共享实时状态，供首页静默后台刷新与我的数据页面共用，避免重复发起并发分析。
 */
data class ProfileAnalysisLiveState(
    val isAnalyzing: Boolean = false,
    val isBackgroundAuto: Boolean = false,
    val agentStatus: String = "",
    val agentLogs: List<String> = emptyList(),
    val previousProfile: UserProfileHistoryEntity? = null,
    val completedResult: UserProfileHistoryEntity? = null,
    val analysisError: String? = null
)

@Singleton
class UserProfileAnalyzer @Inject constructor(
    private val aiProviderFactory: AIProviderFactory,
    private val preferenceManager: PreferenceManager,
    private val taskDao: TaskDao,
    private val focusSessionDao: FocusSessionDao,
    private val userLocationDao: UserLocationDao,
    private val aiHistoryDao: AIHistoryDao,
    private val categoryDao: CategoryDao,
    private val taskComponentDao: TaskComponentDao,
    private val userProfileDao: UserProfileDao
) {
    private val analyzerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val coordinatorMutex = Mutex()
    private var activeAnalysisJob: Job? = null

    private val _liveState = MutableStateFlow(ProfileAnalysisLiveState())
    val liveState: StateFlow<ProfileAnalysisLiveState> = _liveState.asStateFlow()

    /**
     * 检查并按周（>= 7 天或首次已有基础数据时）后台静默触发个人画像更新。
     */
    suspend fun triggerWeeklyAutoAnalysisIfNeeded(): Boolean = coordinatorMutex.withLock {
        val now = System.currentTimeMillis()
        val featureEnabled = preferenceManager.isAutoProfileAnalysisEnabled()
        val hasValidConfig = preferenceManager.getAiConfigError() == null
        val latestProfile = runCatching { userProfileDao.getLatestUserProfile() }.getOrNull()
        val lastAttemptAt = preferenceManager.getLastAutoProfileAttemptAt()
        val totalTaskCount = runCatching { taskDao.getAllTasks().first().size }.getOrDefault(0)
        val alreadyRunning = activeAnalysisJob?.isActive == true || _liveState.value.isAnalyzing

        val shouldRun = shouldTriggerWeeklyAutoAnalysis(
            featureEnabled = featureEnabled,
            hasValidAiConfig = hasValidConfig,
            latestProfileCreatedAt = latestProfile?.createdAt,
            lastAutoAttemptAt = lastAttemptAt,
            totalTaskCount = totalTaskCount,
            isAlreadyAnalyzing = alreadyRunning,
            nowMillis = now
        )
        if (!shouldRun) return@withLock false

        preferenceManager.setLastAutoProfileAttemptAt(now)
        launchTrackedAnalysisLocked(isBackgroundAuto = true, previousSnapshot = latestProfile)
        true
    }

    /**
     * 手动发起个人画像分析；若后台已有进行中的分析则直接复用，避免重复请求。
     * @return 若配置缺失返回错误文案，否则返回 null。
     */
    suspend fun requestManualAnalysis(previousSnapshot: UserProfileHistoryEntity?): String? =
        coordinatorMutex.withLock {
            if (activeAnalysisJob?.isActive == true || _liveState.value.isAnalyzing) {
                return@withLock null
            }
            preferenceManager.getAiConfigError()?.let { return@withLock it }
            val resolvedPrev = previousSnapshot ?: runCatching { userProfileDao.getLatestUserProfile() }.getOrNull()
            launchTrackedAnalysisLocked(isBackgroundAuto = false, previousSnapshot = resolvedPrev)
            null
        }

    fun cancelActiveAnalysis() {
        activeAnalysisJob?.cancel()
        activeAnalysisJob = null
        _liveState.value = ProfileAnalysisLiveState()
    }

    fun clearTransientOutcome() {
        if (_liveState.value.isAnalyzing) return
        _liveState.update {
            it.copy(
                isBackgroundAuto = false,
                agentStatus = "",
                agentLogs = emptyList(),
                completedResult = null,
                analysisError = null
            )
        }
    }

    private fun appendLiveLog(line: String) {
        val cleanLine = line.trim()
        if (cleanLine.isEmpty()) return
        _liveState.update { state ->
            if (state.agentLogs.lastOrNull() == cleanLine) state
            else state.copy(agentLogs = state.agentLogs + cleanLine)
        }
    }

    private fun launchTrackedAnalysisLocked(
        isBackgroundAuto: Boolean,
        previousSnapshot: UserProfileHistoryEntity?
    ) {
        val isZh = AppLocaleManager.isChinese()
        _liveState.value = ProfileAnalysisLiveState(
            isAnalyzing = true,
            isBackgroundAuto = isBackgroundAuto,
            agentStatus = if (isBackgroundAuto) {
                if (isZh) "正在后台自动更新个人画像..." else "Updating user profile in background..."
            } else {
                if (isZh) "正在准备画像分析数据..." else "Preparing user profile analysis..."
            },
            agentLogs = emptyList(),
            previousProfile = previousSnapshot,
            completedResult = null,
            analysisError = null
        )

        activeAnalysisJob = analyzerScope.launch {
            try {
                val result = analyzeUserProfile { step ->
                    val zhNow = AppLocaleManager.isChinese()
                    when (step) {
                        is AnalysisStep.Thinking -> {
                            _liveState.update { it.copy(agentStatus = step.message) }
                            appendLiveLog(step.message)
                        }
                        is AnalysisStep.CallingTool -> {
                            _liveState.update { it.copy(agentStatus = step.description) }
                            appendLiveLog(step.description)
                        }
                        is AnalysisStep.ToolResult -> {
                            appendLiveLog("✓ ${step.summary}")
                        }
                        is AnalysisStep.Reasoning -> {
                            _liveState.update {
                                it.copy(agentStatus = if (zhNow) "正在综合推理个人画像..." else "Synthesizing user profile...")
                            }
                            appendLiveLog(step.content)
                        }
                        is AnalysisStep.Complete -> {
                            _liveState.update {
                                it.copy(agentStatus = if (zhNow) "画像分析完成" else "Profile analysis complete")
                            }
                            appendLiveLog(
                                if (zhNow) "✓ 画像分析完成，已同步最新结果" else "✓ Profile analysis complete and saved"
                            )
                        }
                        is AnalysisStep.Error -> {
                            _liveState.update {
                                it.copy(agentStatus = if (zhNow) "分析中断" else "Analysis interrupted")
                            }
                            appendLiveLog("× ${step.message}")
                        }
                    }
                }

                val zhDone = AppLocaleManager.isChinese()
                result.fold(
                    onSuccess = { profile ->
                        userProfileDao.insert(profile)
                        _liveState.update {
                            it.copy(
                                isAnalyzing = false,
                                agentStatus = if (zhDone) "画像分析完成" else "Profile analysis complete",
                                completedResult = profile,
                                analysisError = null
                            )
                        }
                    },
                    onFailure = { err ->
                        val errMsg = err.message ?: if (zhDone) "AI分析失败" else "AI analysis failed"
                        _liveState.update {
                            it.copy(
                                isAnalyzing = false,
                                agentStatus = if (zhDone) "分析失败" else "Analysis failed",
                                analysisError = errMsg
                            )
                        }
                    }
                )
            } catch (e: CancellationException) {
                _liveState.update {
                    it.copy(
                        isAnalyzing = false,
                        isBackgroundAuto = false,
                        agentStatus = "",
                        agentLogs = emptyList(),
                        completedResult = null,
                        analysisError = null
                    )
                }
                throw e
            } catch (e: Exception) {
                val zhErr = AppLocaleManager.isChinese()
                _liveState.update {
                    it.copy(
                        isAnalyzing = false,
                        agentStatus = if (zhErr) "分析失败" else "Analysis failed",
                        analysisError = e.message ?: if (zhErr) "AI分析失败" else "AI analysis failed"
                    )
                }
            }
        }
    }
    
    data class ObjectiveStats(
        val completionRate: Double,
        val delayedRate: Double,
        val categoryFocus: String,
        val inputPreference: String,
        val recentTaskCount: Int = 0
    )

    companion object {
        private const val WINDOW_30D_MS = 30L * 24 * 60 * 60 * 1000L
        const val WEEKLY_REFRESH_INTERVAL_MS = 7L * 24 * 60 * 60 * 1000L
        const val AUTO_ATTEMPT_COOLDOWN_MS = 12L * 3600 * 1000L
        const val MIN_TASKS_FOR_AUTO_PROFILE = 3

        internal fun shouldTriggerWeeklyAutoAnalysis(
            featureEnabled: Boolean,
            hasValidAiConfig: Boolean,
            latestProfileCreatedAt: Long?,
            lastAutoAttemptAt: Long,
            totalTaskCount: Int,
            isAlreadyAnalyzing: Boolean,
            nowMillis: Long = System.currentTimeMillis()
        ): Boolean {
            if (!featureEnabled || !hasValidAiConfig || isAlreadyAnalyzing) return false
            if (totalTaskCount < MIN_TASKS_FOR_AUTO_PROFILE) return false
            if (lastAutoAttemptAt > 0L && nowMillis - lastAutoAttemptAt < AUTO_ATTEMPT_COOLDOWN_MS) {
                return false
            }
            if (latestProfileCreatedAt == null) return true
            return nowMillis - latestProfileCreatedAt >= WEEKLY_REFRESH_INTERVAL_MS
        }
        private val TRAVEL_KEYWORDS = listOf(
            "去", "出差", "出行", "导航", "路线", "打车", "地铁", "公交", "高铁", "火车", "航班", "机场", "骑行", "自驾", "步行",
            "travel", "trip", "flight", "train", "airport", "station", "commute", "subway", "metro", "transit", "taxi", "uber", "drive", "walk", "cycle", "bike", "navigate", "route"
        )

        /**
         * 将 AI 历史记录整理为注入画像分析器的摘要文本。
         * 优先选取成功记录；仅当全部失败时才回退展示失败记录，并清晰标注来源类型与附加信息。
         */
        internal fun formatAiHistoryForPrompt(
            histories: List<com.litetask.app.data.model.AIHistory>,
            limit: Int
        ): String {
            val isZh = AppLocaleManager.isChinese()
            if (histories.isEmpty() || limit <= 0) {
                return if (isZh) "无AI交互记录。" else "No AI interaction logs."
            }
            val sorted = histories.sortedByDescending { it.timestamp }
            val candidates = sorted.filter { it.isSuccess }.ifEmpty { sorted }.take(limit)
            val samples = candidates.joinToString("\n") { item ->
                val sourceLabel = when (item.sourceType) {
                    com.litetask.app.data.model.AIHistorySource.VOICE -> if (isZh) "语音" else "Voice"
                    com.litetask.app.data.model.AIHistorySource.TEXT -> if (isZh) "文字" else "Text"
                    com.litetask.app.data.model.AIHistorySource.SUBTASK -> if (isZh) "子任务拆解" else "Subtasks"
                }
                val targetPrefix = item.targetTitle?.trim()?.takeIf { it.isNotEmpty() }
                    ?.let { if (isZh) "目标「${it.take(24)}」 " else "Target '${it.take(24)}' " } ?: ""
                val cleanedContent = item.content.trim().take(50)
                val body = when {
                    cleanedContent.isNotEmpty() && item.imageCount > 0 ->
                        if (isZh) "$cleanedContent (含${item.imageCount}张图)" else "$cleanedContent (${item.imageCount} imgs)"
                    cleanedContent.isNotEmpty() -> cleanedContent
                    item.imageCount > 0 ->
                        if (isZh) "[纯图片识别(${item.imageCount}张)]" else "[Images only (${item.imageCount})]"
                    item.targetTitle?.isNotBlank() == true -> if (isZh) "[一键自动拆解]" else "[Auto subtask breakdown]"
                    else -> if (isZh) "[空内容]" else "[Empty]"
                }
                val statusSuffix = if (!item.isSuccess) {
                    if (isZh) " [未成功]" else " [Failed]"
                } else ""
                "- [$sourceLabel] $targetPrefix$body$statusSuffix"
            }
            return if (isZh) "用户最近的AI交互记录:\n$samples" else "Recent AI interaction logs:\n$samples"
        }

        internal fun computeObjectiveStats(
            allTasks: List<com.litetask.app.data.model.Task>,
            categories: List<com.litetask.app.data.model.Category>,
            allAiHistories: List<com.litetask.app.data.model.AIHistory>,
            now: Long = System.currentTimeMillis()
        ): ObjectiveStats {
            val isZh = AppLocaleManager.isChinese()
            val cutoff30d = now - 30L * 24 * 60 * 60 * 1000
            val completed = allTasks.count { it.isDone }
            val recentPool = allTasks.filter {
                it.createdAt >= cutoff30d || it.deadline >= cutoff30d || (it.completedAt ?: 0L) >= cutoff30d
            }.ifEmpty { allTasks }
            val delayed = recentPool.count {
                it.isExpired ||
                    (!it.isDone && it.deadline in 1 until now) ||
                    (it.isDone && it.completedAt != null && it.deadline > 0 && it.completedAt > it.deadline)
            }
            val completionRate = if (allTasks.isNotEmpty()) completed.toDouble() / allTasks.size else 0.0
            val delayedRate = if (recentPool.isNotEmpty()) delayed.toDouble() / recentPool.size else 0.0

            val focusPool = allTasks.filter { it.createdAt >= cutoff30d }.ifEmpty { allTasks }
            val categoryCounts = focusPool.groupBy { it.categoryId }.mapValues { it.value.size }
            val topCategoryId = categoryCounts.maxByOrNull { it.value }?.key
            val categoryFocus = categories.find { it.id == topCategoryId }?.displayName(isZh)
                ?: if (isZh) "无明显重心" else "Balanced / None"

            val voiceCount = allAiHistories.count { it.sourceType == com.litetask.app.data.model.AIHistorySource.VOICE }
            val textCount = allAiHistories.count { it.sourceType == com.litetask.app.data.model.AIHistorySource.TEXT }
            val inputPreference = when {
                voiceCount == 0 && textCount == 0 -> if (isZh) "无 AI 记录（手动为主）" else "Manual (No AI logs)"
                voiceCount > textCount -> if (isZh) "语音" else "Voice"
                textCount > voiceCount -> if (isZh) "文字" else "Text"
                else -> if (isZh) "语音与文字均衡" else "Balanced (Voice & Text)"
            }
            return ObjectiveStats(
                completionRate = completionRate,
                delayedRate = delayedRate,
                categoryFocus = categoryFocus,
                inputPreference = inputPreference,
                recentTaskCount = recentPool.size
            )
        }

        internal fun summarizeRoutePreferences(routeEntities: List<TaskComponentEntity>): String {
            val isZh = AppLocaleManager.isChinese()
            val routes = routeEntities
                .filter { it.type == ComponentType.AMAP_ROUTE }
                .mapNotNull { it.toTaskComponent() as? TaskComponent.AMapComponent }
            if (routes.isEmpty()) {
                return if (isZh) "用户暂未使用路线规划功能。" else "User has not used route planning yet."
            }

            val modeCounts = routes.groupingBy { it.data.resolvedTravelMode() }.eachCount()
            val strategyCounts = routes.groupingBy { it.data.strategy }.eachCount()
            val sep = if (isZh) "、" else ", "
            val topDestinations = routes
                .mapNotNull { it.data.endName.trim().takeIf { name -> name.isNotEmpty() } }
                .groupingBy { it }
                .eachCount()
                .entries.sortedByDescending { it.value }
                .take(3)
                .joinToString(sep) {
                    if (isZh) "${it.key}(${it.value}次)" else "${it.key} (${it.value}x)"
                }
            val etaMins = routes.mapNotNull { it.data.estimatedDurationSec?.takeIf { sec -> sec > 0 }?.div(60) }

            return buildString {
                if (isZh) {
                    appendLine("高德路线与出行统计 (共${routes.size}条):")
                    appendLine(
                        "- 出行方式偏好: " + modeCounts.entries.sortedByDescending { it.value }
                            .joinToString(", ") { "${it.key.label} ${it.value}次" }
                    )
                    append(
                        "- 驾车路径策略: " + strategyCounts.entries.sortedByDescending { it.value }
                            .joinToString(", ") { (strategy, count) ->
                                "${AMapRouteSupport.DrivingStrategy.fromCode(strategy).label} ${count}次"
                            }
                    )
                    if (topDestinations.isNotEmpty()) {
                        appendLine()
                        append("- 常去目的地: $topDestinations")
                    }
                    if (etaMins.isNotEmpty()) {
                        appendLine()
                        append("- 预估平均单程耗时: ${etaMins.average().toInt()}分钟")
                    }
                } else {
                    appendLine("Route & Travel Stats (${routes.size} routes):")
                    appendLine(
                        "- Travel Mode Preference: " + modeCounts.entries.sortedByDescending { it.value }
                            .joinToString(", ") { "${it.key.label} (${it.value}x)" }
                    )
                    append(
                        "- Driving Strategy: " + strategyCounts.entries.sortedByDescending { it.value }
                            .joinToString(", ") { (strategy, count) ->
                                "${AMapRouteSupport.DrivingStrategy.fromCode(strategy).label} (${count}x)"
                            }
                    )
                    if (topDestinations.isNotEmpty()) {
                        appendLine()
                        append("- Frequent Destinations: $topDestinations")
                    }
                    if (etaMins.isNotEmpty()) {
                        appendLine()
                        append("- Avg Estimated One-way ETA: ${etaMins.average().toInt()}m")
                    }
                }
            }.trim()
        }

        internal fun summarizeComponentHabits(
            composites: List<TaskDetailComposite>
        ): String {
            val isZh = AppLocaleManager.isChinese()
            val allComps = composites.flatMap { comp -> comp.components.map { it.toTaskComponent() } }
            if (allComps.isEmpty()) {
                return if (isZh) "用户暂未使用链接、凭证、附件、周期或语音等扩展组件。"
                else "User has not used links, passes, attachments, recurrences, or voice notes yet."
            }

            val routes = allComps.filterIsInstance<TaskComponent.AMapComponent>()
            val files = allComps.filterIsInstance<TaskComponent.FileComponent>()
            val links = allComps.filterIsInstance<TaskComponent.LinkComponent>()
            val passes = allComps.filterIsInstance<TaskComponent.AccessPassComponent>()
            val recurrences = allComps.filterIsInstance<TaskComponent.RecurrenceComponent>()
            val voices = allComps.filterIsInstance<TaskComponent.VoiceNoteComponent>()

            val sep = if (isZh) "、" else ", "
            val unitSuffix = if (isZh) "个" else ""
            return buildString {
                appendLine(
                    if (isZh) "任务扩展组件分布 (来自${composites.size}个任务):"
                    else "Task Component Usage (from ${composites.size} tasks):"
                )
                if (recurrences.isNotEmpty()) {
                    val freqSummary = recurrences
                        .groupingBy { RecurrenceEngine.RecurrenceFreq.fromCode(it.data.freq).label }
                        .eachCount()
                        .entries.sortedByDescending { it.value }
                        .joinToString(", ") { "${it.key} ${it.value}$unitSuffix" }
                    appendLine(
                        if (isZh) "- 周期重复规律: ${recurrences.size}个 ($freqSummary)"
                        else "- Recurrence Rules: ${recurrences.size} ($freqSummary)"
                    )
                }
                if (links.isNotEmpty()) {
                    val catSummary = links
                        .groupingBy { LinkAndPassSupport.LinkCategory.fromCode(it.data.linkCategory).label }
                        .eachCount()
                        .entries.sortedByDescending { it.value }
                        .joinToString(", ") { "${it.key} ${it.value}$unitSuffix" }
                    val topBrands = links
                        .map { LinkAndPassSupport.resolveBrandMeta(it.data.url, it.data.linkCategory).brandName }
                        .filter { it.isNotBlank() && it != "网页" && !it.equals("Web", ignoreCase = true) }
                        .groupingBy { it }
                        .eachCount()
                        .entries.sortedByDescending { it.value }
                        .take(4)
                        .joinToString(sep) { it.key }
                    val brandNote = if (topBrands.isNotEmpty()) {
                        if (isZh) "，高频来源:$topBrands" else ", top domains: $topBrands"
                    } else ""
                    appendLine(
                        if (isZh) "- 书签/链接: ${links.size}个 ($catSummary$brandNote)"
                        else "- Bookmarks/Links: ${links.size} ($catSummary$brandNote)"
                    )
                }
                if (passes.isNotEmpty()) {
                    val passSummary = passes
                        .groupingBy { LinkAndPassSupport.AccessPassType.fromCode(it.data.passType).label }
                        .eachCount()
                        .entries.sortedByDescending { it.value }
                        .joinToString(", ") { "${it.key} ${it.value}$unitSuffix" }
                    appendLine(
                        if (isZh) "- 凭证/号牌: ${passes.size}个 ($passSummary)"
                        else "- Passes/Codes: ${passes.size} ($passSummary)"
                    )
                }
                if (files.isNotEmpty()) {
                    val pdfCount = files.count { it.data.mimeType.contains("pdf", true) || it.data.fileName.endsWith(".pdf", true) }
                    val imgCount = files.count { it.data.mimeType.startsWith("image/", true) }
                    val extra = listOfNotNull(
                        pdfCount.takeIf { it > 0 }?.let { if (isZh) "PDF ${it}份" else "$it PDFs" },
                        imgCount.takeIf { it > 0 }?.let { if (isZh) "图片 ${it}份" else "$it Images" }
                    ).joinToString(if (isZh) "，" else ", ")
                    val extraNote = if (extra.isNotEmpty()) " ($extra)" else ""
                    appendLine(
                        if (isZh) "- 文件附件: ${files.size}份$extraNote"
                        else "- File Attachments: ${files.size}$extraNote"
                    )
                }
                if (voices.isNotEmpty()) {
                    val totalMins = voices.sumOf { it.data.durationMs } / 60_000L
                    val transcribedCount = voices.count { !it.data.transcript.isNullOrBlank() }
                    appendLine(
                        if (isZh) "- 语音备忘录: ${voices.size}条 (累计约${totalMins}分钟，已转文字${transcribedCount}条)"
                        else "- Voice Notes: ${voices.size} (~${totalMins}m total, $transcribedCount transcribed)"
                    )
                }
                if (routes.isNotEmpty()) {
                    val countUnit = if (isZh) "次" else "x"
                    val modeText = routes.groupingBy { it.data.resolvedTravelMode().label }
                        .eachCount()
                        .entries.sortedByDescending { it.value }
                        .joinToString(", ") { "${it.key} ${it.value}$countUnit" }
                    appendLine(
                        if (isZh) "- 路线目的地: ${routes.size}条 ($modeText)"
                        else "- Travel Routes: ${routes.size} ($modeText)"
                    )
                }
            }.trim()
        }

        internal fun summarizeTimeAndFocusPattern(
            allTasks: List<Task>,
            focusSessions: List<FocusSessionEntity>,
            now: Long = System.currentTimeMillis(),
            zoneId: ZoneId = ZoneId.systemDefault()
        ): String {
            val isZh = AppLocaleManager.isChinese()
            val cutoff30d = now - WINDOW_30D_MS
            val recentTasks = allTasks.filter {
                it.createdAt >= cutoff30d || (it.completedAt ?: 0L) >= cutoff30d
            }
            val recentOrFallback = recentTasks.ifEmpty { allTasks }

            fun peakHoursText(times: List<Long>): String {
                if (times.isEmpty()) return if (isZh) "暂无数据" else "No data"
                val counts = times.groupingBy {
                    java.time.Instant.ofEpochMilli(it).atZone(zoneId).hour
                }.eachCount()
                return counts.entries.sortedByDescending { it.value }.take(3)
                    .joinToString(", ") {
                        if (isZh) "${it.key}时(${it.value}次)" else "${it.key}:00 (${it.value}x)"
                    }
            }

            val completedRecent = recentOrFallback.filter { it.isDone && it.completedAt != null }
            val weekendCompleted = completedRecent.count {
                val dow = java.time.Instant.ofEpochMilli(it.completedAt!!).atZone(zoneId).dayOfWeek
                dow == java.time.DayOfWeek.SATURDAY || dow == java.time.DayOfWeek.SUNDAY
            }
            val validSessions = focusSessions.filter { it.actualSeconds >= 60L }
            val completedComposites = completedRecent.map {
                TaskDetailComposite(it, emptyList(), emptyList(), null)
            }
            val energyPattern = ScheduleContextBuilder.analyzeFocusEnergyPattern(
                sessions = validSessions,
                completedTasks = completedComposites,
                zoneId = zoneId
            )

            return buildString {
                if (isZh) {
                    appendLine("近30天作息与精力分布（近30天活跃/新建 ${recentTasks.size} 条任务）:")
                    appendLine("- 创建任务高峰: ${peakHoursText(recentOrFallback.map { it.createdAt })}")
                    appendLine("- 完成任务高峰: ${peakHoursText(completedRecent.mapNotNull { it.completedAt })}")
                    if (completedRecent.isNotEmpty()) {
                        val weekendPct = (weekendCompleted * 100) / completedRecent.size
                        appendLine("- 工作日/周末完成占比: 工作日 ${100 - weekendPct}% vs 周末 ${weekendPct}%")
                    }
                    appendLine("- 有效专注(>=1分钟) ${validSessions.size} 次")
                } else {
                    appendLine("30-Day Activity & Energy Pattern (${recentTasks.size} active/created tasks in 30d):")
                    appendLine("- Peak Creation Hours: ${peakHoursText(recentOrFallback.map { it.createdAt })}")
                    appendLine("- Peak Completion Hours: ${peakHoursText(completedRecent.mapNotNull { it.completedAt })}")
                    if (completedRecent.isNotEmpty()) {
                        val weekendPct = (weekendCompleted * 100) / completedRecent.size
                        appendLine("- Weekday vs Weekend Completions: Weekdays ${100 - weekendPct}% vs Weekend ${weekendPct}%")
                    }
                    appendLine("- Valid Focus Sessions (>=1m): ${validSessions.size}")
                }
                append("- ${energyPattern.toPromptSummary().replace("\n", " | ")}")
            }.trim()
        }

        internal fun parseProfileJsonToEntity(
            analysisResult: String,
            completionRate: Double,
            delayedRate: Double,
            inputPreference: String,
            categoryFocus: String,
            createdAt: Long = System.currentTimeMillis()
        ): Result<UserProfileHistoryEntity> {
            val isZh = AppLocaleManager.isChinese()
            return try {
                val cleaned = stripMarkdownFences(analysisResult)
                val jsonStart = cleaned.indexOf("{")
                val jsonEnd = cleaned.lastIndexOf("}") + 1
                if (jsonStart == -1 || jsonEnd <= jsonStart) {
                    throw IllegalArgumentException(
                        if (isZh) "AI返回结果格式错误，未找到有效JSON" else "Invalid AI output format: no JSON object found"
                    )
                }
                val jsonStr = cleaned.substring(jsonStart, jsonEnd)
                val root = JsonParser.parseString(jsonStr)
                if (!root.isJsonObject) {
                    throw IllegalArgumentException(if (isZh) "JSON根节点必须是对象" else "JSON root must be an object")
                }
                val json = root.asJsonObject

                val profile = UserProfileHistoryEntity(
                    id = 0,
                    createdAt = createdAt,
                    completionRate = completionRate,
                    delayedRate = delayedRate,
                    inputPreference = inputPreference,
                    categoryFocus = categoryFocus,
                    identity = json.optCleanString(listOf("identity"), if (isZh) "待进一步观察" else "Pending Observation"),
                    industry = json.optCleanString(listOf("industry"), if (isZh) "未知领域" else "Unknown"),
                    travelPreference = json.optCleanString(listOf("travelPreference", "travel_preference"), if (isZh) "暂无明显偏好" else "No strong preference"),
                    delayIndex = json.optIntInRange(listOf("delayIndex", "delay_index"), 3, 1, 5),
                    planAbility = json.optIntInRange(listOf("planAbility", "plan_ability"), 3, 1, 5),
                    stressLevel = json.optIntInRange(listOf("stressLevel", "stress_level"), 3, 1, 5),
                    executionRhythm = json.optCleanString(listOf("executionRhythm", "execution_rhythm"), if (isZh) "稳步推进" else "Steady pace"),
                    aiTone = json.optCleanString(listOf("aiTone", "ai_tone"), if (isZh) "温和鼓励" else "Warm & encouraging"),
                    personality = json.optCleanString(listOf("personality"), if (isZh) "持续积累数据中的实干探索者" else "Pragmatic explorer building habits"),
                    source = UserProfileHistoryEntity.SOURCE_AI
                )
                Result.success(profile)
            } catch (e: Exception) {
                val prefix = if (isZh) "解析失败" else "Parse failed"
                Result.failure(Exception("$prefix: ${e.message}"))
            }
        }

        private fun stripMarkdownFences(raw: String): String {
            val trimmed = raw.trim()
            val match = Regex("^```(?:json)?\\s*([\\s\\S]*?)\\s*```$", RegexOption.IGNORE_CASE).find(trimmed)
            return match?.groupValues?.getOrNull(1)?.trim() ?: trimmed
        }

        private fun JsonObject.optCleanString(keys: List<String>, fallback: String): String {
            for (key in keys) {
                val el = get(key) ?: continue
                if (el.isJsonNull || !el.isJsonPrimitive) continue
                val raw = runCatching { el.asString }.getOrNull()?.trim().orEmpty()
                if (raw.isNotEmpty() && !raw.equals("null", ignoreCase = true)) return raw
            }
            return fallback
        }

        private fun JsonObject.optIntInRange(keys: List<String>, defaultVal: Int, minVal: Int, maxVal: Int): Int {
            for (key in keys) {
                val el = get(key) ?: continue
                if (el.isJsonNull || !el.isJsonPrimitive) continue
                val value = runCatching { el.asInt }.getOrNull()
                if (value != null) return value.coerceIn(minVal, maxVal)
            }
            return defaultVal
        }
    }

    /**
     * 分析用户画像 (优化版 Function Calling)
     */
    suspend fun analyzeUserProfile(
        onStep: (AnalysisStep) -> Unit = {}
    ): Result<UserProfileHistoryEntity> {
        val providerId = preferenceManager.getAiProvider()
        val apiKey = preferenceManager.getApiKey(providerId).orEmpty()
        preferenceManager.getAiConfigError(apiKey)?.let { errorMsg ->
            return Result.failure(Exception(errorMsg))
        }

        val modelId = preferenceManager.getAiModel()
        val provider = aiProviderFactory.getProvider(providerId)

        val isZh = AppLocaleManager.isChinese()
        return try {
            onStep(AnalysisStep.Thinking(if (isZh) "正在汇集任务与行为概览..." else "Gathering task and behavior summary..."))

            val now = System.currentTimeMillis()
            val allComposites = taskDao.getAllTaskDetailsSync()
            val allTasks = if (allComposites.isNotEmpty()) {
                allComposites.map { it.task }
            } else {
                taskDao.getAllTasks().first()
            }
            val categories = categoryDao.getAllCategories().first()
            val allAiHistories = aiHistoryDao.getAllHistory()
            val stats = computeObjectiveStats(allTasks, categories, allAiHistories, now)
            val completionRate = stats.completionRate
            val delayedRate = stats.delayedRate
            val categoryFocus = stats.categoryFocus
            val inputPreference = stats.inputPreference

            val recentFocusSessions = focusSessionDao.getSessionsSinceSync(now - WINDOW_30D_MS)
            val validFocusSessions = recentFocusSessions.filter { it.actualSeconds >= 60L }
            val focusSummaryText = if (validFocusSessions.isNotEmpty()) {
                val totalMin = validFocusSessions.sumOf { it.actualSeconds } / 60L
                val pomodoroCount = validFocusSessions.count { it.mode == "POMODORO" }
                if (isZh) "${validFocusSessions.size}次（共${totalMin}分钟，其中番茄钟${pomodoroCount}次）"
                else "${validFocusSessions.size} sessions (${totalMin}m total, $pomodoroCount Pomodoros)"
            } else {
                if (isZh) "暂无有效专注计时记录" else "No focus timer sessions yet"
            }

            // 判断是否存在位置/出行/扩展组件语境，以按需开放工具
            val savedLocations = userLocationDao.getAllLocationsSync()
            val savedRoutes = taskComponentDao.getComponentsByTypeSync(ComponentType.AMAP_ROUTE)
            val recentTaskTexts = allTasks.sortedByDescending { it.createdAt }.take(20)
                .joinToString(" ") { "${it.title} ${it.description.orEmpty()}" }
            val hasTravelContext = savedLocations.isNotEmpty() ||
                savedRoutes.isNotEmpty() ||
                TRAVEL_KEYWORDS.any { recentTaskTexts.contains(it, ignoreCase = true) }
            val hasComponentData = allComposites.any { it.components.isNotEmpty() }

            val sampleGuardNote = if (allTasks.size < 5 || stats.recentTaskCount < 3) {
                if (isZh) {
                    "【低样本提示】当前总任务数 ${allTasks.size} 条、近30天样本 ${stats.recentTaskCount} 条，行为依据较少：各项 1-5 分指标应保守取中性分（2-3 分），避免极端推断，并在性格描述中如实注明“初期数据有限”。"
                } else {
                    "[Low Sample Warning] Total tasks: ${allTasks.size}, 30d samples: ${stats.recentTaskCount}. Keep 1-5 scores conservative (2-3) and note 'limited early data' in personality."
                }
            } else {
                if (isZh) "总任务数 ${allTasks.size} 条，近30天有效样本 ${stats.recentTaskCount} 条。"
                else "${allTasks.size} total tasks, ${stats.recentTaskCount} active samples in last 30d."
            }

            // 获取上一次画像作为基准
            val previousProfile = userProfileDao.getLatestUserProfile()
            val previousContext = if (previousProfile != null) {
                if (isZh) {
                    """
                    上一期画像快照（作为演进基准）：
                    - 身份: ${previousProfile.identity}
                    - 行业: ${previousProfile.industry}
                    - 性格: ${previousProfile.personality}
                    - 拖延指数: ${previousProfile.delayIndex}/5（1最自律，5最拖延）
                    - 规划能力: ${previousProfile.planAbility}/5（1较弱，5极强）
                    - 当前压力指数: ${previousProfile.stressLevel}/5（1轻松，5压力极大）
                    """.trimIndent()
                } else {
                    """
                    Previous Profile Snapshot (baseline):
                    - Role: ${previousProfile.identity}
                    - Industry: ${previousProfile.industry}
                    - Traits: ${previousProfile.personality}
                    - Delay Index: ${previousProfile.delayIndex}/5 (1 disciplined ~ 5 heavy procrastinator)
                    - Planning Ability: ${previousProfile.planAbility}/5 (1 weak ~ 5 strong)
                    - Stress Level: ${previousProfile.stressLevel}/5 (1 relaxed ~ 5 extreme)
                    """.trimIndent()
                }
            } else {
                if (isZh) "这是首次分析，无历史画像基准。" else "Initial profile analysis (no baseline snapshot)."
            }

            val systemPrompt = if (isZh) {
                """
你是一个专业的用户画像推演 Agent 系统。你可以并发调用内置工具实时探索用户的任务文本、扩展组件（链接/凭证/周期/路线/附件/语音）、专注节律、时间分布与交互记录。
请结合工具获取到的客观数据，对用户进行深度心理与行为模式推理。

# 当前已知的客观数据
- 数据样本量: $sampleGuardNote
- 任务总体完成率: ${(completionRate * 100).toInt()}%
- 近30天拖延/延期率: ${(delayedRate * 100).toInt()}%
- 近期核心关注领域: $categoryFocus
- 输入偏好: $inputPreference
- 近30天有效专注记录: $focusSummaryText

$previousContext

# 分析维度与推理思路 (Chain of Thought)
1. **信息收集**: 优先并发调用 `get_recent_tasks`、`get_task_timing_stats`、`get_time_activity_pattern`${if (hasComponentData) "、`get_component_usage`" else ""}，必要时按需补充其他维度工具。
2. **身份 & 行业推理**: 深入分析任务标题、备注专有名词、链接所属领域（如代码库/在线文档/学术资源）及凭证类型（如会议/车票/考场），推断具体身份与行业；依据不足时不强行编造。
3. **行为模式分析**:
   - **出行偏好**: 结合高德路线中的真实出行方式（驾车/公交地铁/骑行/步行）、策略及地点足迹归纳；无出行线索则返回"暂无明显偏好"。
   - **执行节奏**: 综合完成时间与截止时间差值、周期任务规律与专注黄金时段，判断节奏（如"提前规划"、"稳步推进"、"晚间冲刺"、"极限踩点"）。
4. **心理与能力评估**:
   - **规划能力 (1-5)**: 综合复杂任务子步骤拆解率、周期规划与组件化管理习惯评估，1较弱，5极强。
   - **当前压力指数 (1-5)**: 结合近期任务密度、紧急/逾期积压占比及专注负荷评估，1轻松从容，5压力极大。
   - **拖延指数 (1-5)**: 综合近30天延期率和踩点习惯给出评分，1极度自律，5严重拖延。
5. **AI 互动定制**:
   - **AI语气偏好**: 结合压力与拖延定制最合适陪伴语气（如高压期"温和鼓励"，严重拖延"温和督促/严厉监督"，高效期"极简干练"）。
   - **综合性格**: 用简练生动的一句话总结用户的核心行为与思维特质。

# 工具调用核心原则
- **拒绝主观臆断**: 所有推断必须有客观数据支撑；样本少时宁可保守说明，不可硬猜。
- **高效并发调用**: 可同一轮并发请求所需工具，避免多余重复查询。

# 最终输出格式约束
当你完成了所有必要的推理，必须返回一个纯粹的 JSON 对象，不要包含任何额外的解释文本或 Markdown 标记（如 ```json）。所有字段不得为空字符串或 `"null"`：
{
  "identity": "具体的用户身份（如：考研学生、前端工程师、产品经理）",
  "industry": "具体的行业领域（如：高等教育、互联网、科研）",
  "travelPreference": "高频出行方式（如：地铁通勤、骑行优先，无明显线索则填暂无明显偏好）",
  "delayIndex": 3,
  "planAbility": 4,
  "stressLevel": 3,
  "executionRhythm": "核心执行习惯（如：稳步推进、晚间高效、极限踩点）",
  "aiTone": "最适合当前状态的AI语气设定（如：温柔鼓励、幽默陪伴、极简干练）",
  "personality": "综合性格特征描述（一句话，精准生动）"
}
                """.trimIndent()
            } else {
                """
You are a User Profile Analysis Agent. You can call built-in tools in parallel to inspect the user's tasks, extended components (links, passes, recurrence, routes, files, voice notes), focus sessions, timing distribution, and AI history.
Ground every inference in objective tool data.

# Known Objective Metrics
- Sample Size: $sampleGuardNote
- Overall Completion Rate: ${(completionRate * 100).toInt()}%
- 30d Delay/Overdue Rate: ${(delayedRate * 100).toInt()}%
- Primary Focus Category: $categoryFocus
- Input Preference: $inputPreference
- 30d Focus Sessions: $focusSummaryText

$previousContext

# Analysis Dimensions
1. **Gather Data**: Start by calling `get_recent_tasks`, `get_task_timing_stats`, `get_time_activity_pattern`${if (hasComponentData) ", `get_component_usage`" else ""} concurrently; query other tools as needed.
2. **Role & Industry**: Infer role and industry from task phrasing, domains in links, and pass types. Stay conservative if evidence is thin.
3. **Travel & Execution**: Infer `travelPreference` from route modes/locations ("No strong preference" if none), and `executionRhythm` (e.g. "Early Planner", "Steady Pace", "Night Owl Sprint", "Last-Minute").
4. **Ratings (1-5)**:
   - `planAbility`: subtask breakdown, recurrence & component usage (1 weak, 5 strong).
   - `stressLevel`: task density, overdue/urgent share, focus load (1 relaxed, 5 high stress).
   - `delayIndex`: overdue rate and deadline habits (1 disciplined, 5 heavy procrastinator).
5. **AI Coaching Style**: Choose `aiTone` suited to current state (e.g. "Warm & Encouraging", "Direct & Concise", "Gentle Nudge") and summarize `personality` in one vivid sentence. Write ALL string values in natural English.

# Final Output Format
Return ONLY a pure JSON object with NO explanatory text or Markdown fences (```). No empty strings or `"null"`:
{
  "identity": "e.g. Software Engineer / Grad Student",
  "industry": "e.g. Tech / Higher Education",
  "travelPreference": "e.g. Transit commuter / No strong preference",
  "delayIndex": 3,
  "planAbility": 4,
  "stressLevel": 3,
  "executionRhythm": "e.g. Steady Pace / Evening Deep Work",
  "aiTone": "e.g. Warm & Encouraging / Direct & Concise",
  "personality": "One concise sentence summarizing work habits and mindset"
}
                """.trimIndent()
            }

            val messages = JSONArray().apply {
                put(JSONObject().apply { put("role", "system"); put("content", systemPrompt) })
                put(JSONObject().apply {
                    put("role", "user")
                    put(
                        "content",
                        if (isZh) "请分析我的行为数据与习惯，调用所需工具并输出最终画像 JSON。"
                        else "Analyze my behavioral data and habits using the tools, then output the final profile JSON."
                    )
                })
            }

            val tools = buildToolDefinitions(hasTravelContext, hasComponentData)

            var retryCount = 0
            val maxRetries = 12
            var finalJson: String? = null
            var wasTruncatedByLength = false

            while (retryCount < maxRetries) {
                val isForcedFinalRound = retryCount == maxRetries - 1
                if (isForcedFinalRound) {
                    onStep(
                        AnalysisStep.Thinking(
                            if (isZh) "信息收集完毕，正在收敛最终画像结论..."
                            else "Data collected. Finalizing profile conclusions..."
                        )
                    )
                    messages.put(JSONObject().apply {
                        put("role", "user")
                        put(
                            "content",
                            if (isZh) "数据采集已达上限，请立刻结合已有客观数据与工具结果，严格按要求直接输出最终纯 JSON 画像结果。"
                            else "Tool call limit reached. Output the final pure JSON profile object immediately."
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

                val toolCalls = if (!isForcedFinalRound && message.has("tool_calls") && !message.isNull("tool_calls")) {
                    message.optJSONArray("tool_calls")
                } else null

                if (toolCalls != null && toolCalls.length() > 0) {
                    messages.put(message)

                    val reasoning = message.optString("reasoning_content", "")
                        .takeIf { it.isNotBlank() && it != "null" }
                        ?: message.optString("content", "")
                            .takeIf { it.isNotBlank() && it != "null" }
                    if (!reasoning.isNullOrBlank()) {
                        onStep(AnalysisStep.Reasoning(reasoning))
                    }

                    coroutineScope {
                        val jobs = (0 until toolCalls.length()).map { i ->
                            val call = toolCalls.getJSONObject(i)
                            val function = call.getJSONObject("function")
                            val toolName = function.getString("name")
                            val argsStr = function.optString("arguments", "{}")
                            val args = try { JSONObject(argsStr) } catch (_: Exception) { JSONObject() }
                            val callId = call.getString("id")

                            onStep(AnalysisStep.CallingTool(toolName, progressLabelForTool(toolName)))

                            async {
                                val resultStr = executeToolFunction(
                                    toolName = toolName,
                                    args = args,
                                    allComposites = allComposites,
                                    allTasks = allTasks,
                                    focusSessions30d = recentFocusSessions,
                                    categories = categories,
                                    allAiHistories = allAiHistories
                                )
                                onStep(AnalysisStep.ToolResult(toolName, summaryLabelForTool(toolName, resultStr)))
                                callId to resultStr
                            }
                        }
                        jobs.awaitAll().forEach { (callId, resultStr) ->
                            messages.put(JSONObject().apply {
                                put("role", "tool")
                                put("tool_call_id", callId)
                                put("content", resultStr)
                            })
                        }
                    }
                    retryCount++
                } else {
                    wasTruncatedByLength = response.getOrNull()
                        ?.let { BaseOpenAICompatibleProvider.isTruncatedByLength(it) } == true
                    finalJson = message.optString("content", "")
                        .takeIf { it.isNotBlank() && !it.equals("null", ignoreCase = true) }
                    break
                }
            }

            if (finalJson != null) {
                onStep(
                    AnalysisStep.Thinking(
                        if (isZh) "正在生成并校验画像结果..." else "Validating generated profile..."
                    )
                )
                val entity = parseAnalysisResult(
                    finalJson,
                    completionRate = completionRate,
                    delayedRate = delayedRate,
                    inputPreference = inputPreference,
                    categoryFocus = categoryFocus
                ).getOrElse { err ->
                    if (wasTruncatedByLength) {
                        throw Exception(
                            if (isZh) "AI 画像输出达到最大长度限制被截断，请重试或切换更高输出上限的模型"
                            else "Profile output truncated at max tokens. Retry or switch to a larger-output model.",
                            err
                        )
                    }
                    throw err
                }
                onStep(AnalysisStep.Complete(entity))
                Result.success(entity)
            } else {
                Result.failure(
                    Exception(
                        if (wasTruncatedByLength) {
                            if (isZh) "AI 画像分析输出达到最大长度限制被截断，请重试或切换更高输出上限的模型"
                            else "Profile output truncated at max tokens. Retry or switch to a larger-output model."
                        } else {
                            if (isZh) "AI画像推演未能返回有效结果，请稍后重试"
                            else "AI failed to return a valid user profile; please retry."
                        }
                    )
                )
            }

        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            onStep(AnalysisStep.Error(e.message ?: if (isZh) "未知错误" else "Unknown error"))
            val prefix = if (isZh) "用户画像分析失败" else "User profile analysis failed"
            Result.failure(Exception("$prefix: ${e.message}", e))
        }
    }

    private fun buildToolDefinitions(
        includeLocationTools: Boolean,
        includeComponentTool: Boolean
    ): JSONArray {
        val isZh = AppLocaleManager.isChinese()
        return JSONArray().apply {
            // 1. get_recent_tasks
            put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", "get_recent_tasks")
                    put(
                        "description",
                        if (isZh) "获取近期核心任务列表（优先展示待办/逾期任务，附带分类、子任务与关联组件标签），用于推断用户身份、行业与当前工作生活重心。"
                        else "Fetch recent core tasks (prioritizing open/overdue items with categories, subtasks, and component tags) to infer user role, industry, and current focus."
                    )
                    put(
                        "parameters",
                        JSONObject(
                            if (isZh) """{"type": "object", "properties": {"limit": {"type": "integer", "description": "获取任务数量，1-35，默认25"}}}"""
                            else """{"type": "object", "properties": {"limit": {"type": "integer", "description": "Number of tasks to fetch (1-35, default 25)"}}}"""
                        )
                    )
                })
            })

            // 2. get_task_timing_stats
            put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", "get_task_timing_stats")
                    put(
                        "description",
                        if (isZh) "获取完成时间与截止时间对比分布、逾期积压数及近30天有效专注统计，用于评估拖延指数与执行节奏。"
                        else "Get completion vs. deadline distribution, overdue backlog count, and 30d focus session stats."
                    )
                    put(
                        "parameters",
                        JSONObject(
                            if (isZh) """{"type": "object", "properties": {"days": {"type": "integer", "description": "分析最近N天，默认30"}}}"""
                            else """{"type": "object", "properties": {"days": {"type": "integer", "description": "Lookback days, default 30"}}}"""
                        )
                    )
                })
            })

            // 3. get_subtask_usage
            put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", "get_subtask_usage")
                    put(
                        "description",
                        if (isZh) "获取子任务拆解率及子任务完成情况（区分近30天长任务规划率与全局统计），用于评估规划能力。"
                        else "Get subtask breakdown rate and completion ratio for planning ability assessment."
                    )
                    put("parameters", JSONObject("""{"type": "object", "properties": {}}"""))
                })
            })

            // 4. get_category_distribution
            put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", "get_category_distribution")
                    put(
                        "description",
                        if (isZh) "获取各分类任务数量及紧急任务占比分布，用于评估近期压力指数与生活重心。"
                        else "Get category breakdown and urgent ratio for stress level and life balance."
                    )
                    put(
                        "parameters",
                        JSONObject(
                            if (isZh) """{"type": "object", "properties": {"days": {"type": "integer", "description": "分析最近N天，默认30"}}}"""
                            else """{"type": "object", "properties": {"days": {"type": "integer", "description": "Lookback days, default 30"}}}"""
                        )
                    )
                })
            })

            if (includeComponentTool) {
                put(JSONObject().apply {
                    put("type", "function")
                    put("function", JSONObject().apply {
                        put("name", "get_component_usage")
                        put(
                            "description",
                            if (isZh) "获取任务附加的扩展组件分布统计（周期重复规律、书签品牌分类、凭证类型、PDF/图片附件与语音备忘使用情况），极具身份与规划线索价值。"
                            else "Get extended component stats (recurrence rules, link brands/categories, passes, PDFs/images, voice notes)."
                        )
                        put("parameters", JSONObject("""{"type": "object", "properties": {}}"""))
                    })
                })
            }

            if (includeLocationTools) {
                put(JSONObject().apply {
                    put("type", "function")
                    put("function", JSONObject().apply {
                        put("name", "get_route_preferences")
                        put(
                            "description",
                            if (isZh) "获取高德路线的真实出行方式偏好（驾车/公交地铁/骑行/步行）、路径策略与平均通勤耗时，用于推断出行偏好。"
                            else "Get travel mode distribution, driving strategy, and average ETA from planned routes."
                        )
                        put("parameters", JSONObject("""{"type": "object", "properties": {}}"""))
                    })
                })
            }

            // 7. get_time_activity_pattern
            put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", "get_time_activity_pattern")
                    put(
                        "description",
                        if (isZh) "获取近30天创建/完成任务高峰时段、工作日与周末占比，以及专注记录沉淀出的精力黄金窗口，用于分析作息节律。"
                        else "Get 30d task creation/completion peak hours, weekday vs weekend ratio, and peak energy windows."
                    )
                    put("parameters", JSONObject("""{"type": "object", "properties": {}}"""))
                })
            })

            if (includeLocationTools) {
                put(JSONObject().apply {
                    put("type", "function")
                    put("function", JSONObject().apply {
                        put("name", "get_location_footprints")
                        put(
                            "description",
                            if (isZh) "获取用户的常驻锚点地点（如家/公司/学校）与常去目的地统计，用于推断生活范围。"
                            else "Get saved anchor locations (home/work/school) and frequent origins/destinations."
                        )
                        put("parameters", JSONObject("""{"type": "object", "properties": {}}"""))
                    })
                })
            }

            // 9. get_ai_interaction_history
            put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", "get_ai_interaction_history")
                    put(
                        "description",
                        if (isZh) "获取用户近期与AI交互的原始表达文本（语音/文字/子任务拆解目标），用于观察语言风格与当前心境。"
                        else "Get recent AI prompt logs (voice/text/subtask requests) to understand tone and context."
                    )
                    put(
                        "parameters",
                        JSONObject(
                            if (isZh) """{"type": "object", "properties": {"limit": {"type": "integer", "description": "获取条数，默认10"}}}"""
                            else """{"type": "object", "properties": {"limit": {"type": "integer", "description": "Number of entries (default 10)"}}}"""
                        )
                    )
                })
            })
        }
    }

    private suspend fun executeToolFunction(
        toolName: String,
        args: JSONObject,
        allComposites: List<TaskDetailComposite>,
        allTasks: List<Task>,
        focusSessions30d: List<FocusSessionEntity>,
        categories: List<Category>,
        allAiHistories: List<com.litetask.app.data.model.AIHistory>
    ): String {
        val isZh = AppLocaleManager.isChinese()
        return when (toolName) {
            "get_recent_tasks" -> {
                val limit = args.optInt("limit", 25).coerceIn(1, 35)
                handleRecentTasks(allComposites, categories, limit)
            }
            "get_task_timing_stats" -> {
                val days = args.optInt("days", 30).coerceIn(1, 90)
                handleTaskTimingStats(allTasks, focusSessions30d, days)
            }
            "get_subtask_usage" -> handleSubtaskUsage(allComposites, allTasks)
            "get_category_distribution" -> {
                val days = args.optInt("days", 30).coerceIn(1, 90)
                handleCategoryDistribution(allTasks, categories, days)
            }
            "get_component_usage" -> summarizeComponentHabits(allComposites)
            "get_route_preferences" -> handleRoutePreferences()
            "get_time_activity_pattern" -> summarizeTimeAndFocusPattern(allTasks, focusSessions30d)
            "get_location_footprints" -> handleLocationFootprints()
            "get_previous_profile" ->
                if (isZh) "上一期画像基准已在系统上下文中提供。"
                else "Previous profile snapshot is already included in the system context."
            "get_ai_interaction_history" -> {
                val limit = args.optInt("limit", 10).coerceIn(1, 20)
                formatAiHistoryForPrompt(allAiHistories, limit)
            }
            else -> if (isZh) "未知工具: $toolName" else "Unknown tool: $toolName"
        }
    }

    private fun progressLabelForTool(toolName: String): String {
        val isZh = AppLocaleManager.isChinese()
        return when (toolName) {
            "get_recent_tasks" -> if (isZh) "正在查阅近期任务与关联线索..." else "Reviewing recent tasks and clues..."
            "get_task_timing_stats" -> if (isZh) "正在分析按时完成率与专注数据..." else "Analyzing completion timing & focus stats..."
            "get_subtask_usage" -> if (isZh) "正在评估子任务规划与拆解习惯..." else "Evaluating subtask breakdown habits..."
            "get_category_distribution" -> if (isZh) "正在统计任务分类分布与紧急度..." else "Analyzing category distribution..."
            "get_component_usage" -> if (isZh) "正在扫描周期重复、链接与附件组件习惯..." else "Scanning recurrence, link & file component habits..."
            "get_route_preferences" -> if (isZh) "正在分析高德出行方式与通勤偏好..." else "Analyzing travel mode & commute preferences..."
            "get_time_activity_pattern" -> if (isZh) "正在分析近30天作息规律与黄金专注时段..." else "Analyzing 30d schedule & peak focus hours..."
            "get_location_footprints" -> if (isZh) "正在整理常驻地与高频活动足迹..." else "Reviewing saved anchors & location footprints..."
            "get_ai_interaction_history" -> if (isZh) "正在了解近期 AI 交互表达风格..." else "Inspecting recent AI interaction style..."
            else -> if (isZh) "正在查询分析维度 ($toolName)..." else "Querying dimension ($toolName)..."
        }
    }

    private fun summaryLabelForTool(toolName: String, result: String): String {
        val isZh = AppLocaleManager.isChinese()
        return when (toolName) {
            "get_recent_tasks" -> {
                val match = Regex("""(?:(\d+)条|Recent\s+(\d+)\s+core tasks)""").find(result)
                val count = match?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }
                if (count != null) {
                    if (isZh) "已读取 ${count} 条核心任务样本" else "Loaded $count core task samples"
                } else {
                    if (isZh) "任务样本获取完成" else "Loaded task samples"
                }
            }
            "get_task_timing_stats" -> if (isZh) "执行节奏与专注统计分析完成" else "Timing & focus stats analyzed"
            "get_subtask_usage" -> if (isZh) "子任务规划习惯分析完成" else "Subtask habits analyzed"
            "get_category_distribution" -> if (isZh) "分类与负荷分布分析完成" else "Category distribution analyzed"
            "get_component_usage" -> {
                val empty = result.contains("暂未使用") || result.contains("has not used")
                if (empty) {
                    if (isZh) "暂无扩展组件使用记录" else "No component usage records"
                } else {
                    if (isZh) "扩展组件使用特征分析完成" else "Component usage analyzed"
                }
            }
            "get_route_preferences" -> {
                val empty = result.contains("暂未使用") || result.contains("has not used")
                if (empty) {
                    if (isZh) "暂无路线出行记录" else "No route planning records"
                } else {
                    if (isZh) "出行方式偏好提取完成" else "Travel preferences extracted"
                }
            }
            "get_time_activity_pattern" -> if (isZh) "作息高峰与精力窗口识别完成" else "Peak activity & energy windows analyzed"
            "get_location_footprints" -> {
                val empty = result.contains("暂无") || result.contains("No location")
                if (empty) {
                    if (isZh) "暂无常用地点记录" else "No location footprint records"
                } else {
                    if (isZh) "高频地点足迹整理完成" else "Location footprints summarized"
                }
            }
            "get_ai_interaction_history" -> {
                val empty = result.contains("无AI交互") || result.contains("No AI interaction")
                if (empty) {
                    if (isZh) "暂无历史 AI 对话样本" else "No AI interaction history"
                } else {
                    if (isZh) "AI 协作表达特征读取完成" else "AI interaction traits loaded"
                }
            }
            else -> if (isZh) "数据维度分析完成" else "Dimension analyzed"
        }
    }

    // ==================== 工具处理函数 ====================

    private fun handleRecentTasks(
        composites: List<TaskDetailComposite>,
        categories: List<Category>,
        limit: Int
    ): String {
        val isZh = AppLocaleManager.isChinese()
        if (composites.isEmpty()) {
            return if (isZh) "近期暂无任务数据。" else "No recent tasks found."
        }
        val now = System.currentTimeMillis()
        val prioritized = (
            composites.filter { !it.task.isDone }.sortedByDescending { it.task.isPinned } +
                composites.filter { it.task.isDone }.sortedByDescending { it.task.completedAt ?: it.task.deadline }
            )
            .distinctBy { it.task.id }
            .sortedWith(compareBy<TaskDetailComposite> { it.task.isDone }.thenByDescending { it.task.createdAt })
            .take(limit)

        val catMap = categories.associateBy { it.id }
        val lines = prioritized.joinToString("\n") { comp ->
            val task = comp.task
            val catName = comp.category?.displayName(isZh)
                ?: catMap[task.categoryId]?.displayName(isZh)
                ?: if (isZh) "未分类" else "Uncategorized"
            val tags = mutableListOf<String>()
            when {
                task.isDone -> tags += if (isZh) "已完成" else "Done"
                task.isExpired || (task.deadline in 1 until now) -> tags += if (isZh) "已逾期" else "Overdue"
                task.isPinned -> tags += if (isZh) "置顶" else "Pinned"
            }
            if (comp.subTasks.isNotEmpty()) {
                val prefix = if (isZh) "子任务" else "Subtasks "
                tags += "$prefix${comp.subTasks.count { it.isCompleted }}/${comp.subTasks.size}"
            }
            val compTypes = comp.components.map { it.type }.distinct()
            if (ComponentType.RECURRENCE_RULE in compTypes) tags += if (isZh) "周期" else "Recurring"
            if (ComponentType.AMAP_ROUTE in compTypes) tags += if (isZh) "含路线" else "Route"
            if (ComponentType.LINK_BOOKMARK in compTypes) tags += if (isZh) "含链接" else "Links"
            if (ComponentType.FILE_ATTACHMENT in compTypes) tags += if (isZh) "含附件" else "Files"
            val tagStr = if (tags.isNotEmpty()) " [${tags.joinToString("·")}]" else ""
            val descStr = task.description?.trim()?.takeIf { it.isNotEmpty() }
                ?.let { " - ${it.take(36)}" } ?: ""
            if (isZh) "【${task.title}】(分类:$catName$tagStr)$descStr"
            else "[${task.title}] (Category:$catName$tagStr)$descStr"
        }
        return if (isZh) "最近${prioritized.size}条核心任务:\n$lines" else "Recent ${prioritized.size} core tasks:\n$lines"
    }

    private suspend fun handleTaskTimingStats(
        tasks: List<Task>,
        focusSessions30d: List<FocusSessionEntity>,
        days: Int
    ): String {
        val isZh = AppLocaleManager.isChinese()
        val now = System.currentTimeMillis()
        val cutoffTime = now - (days * WINDOW_30D_MS / 30L)
        val recentCompleted = tasks.filter {
            it.isDone && it.completedAt != null && it.completedAt >= cutoffTime && it.deadline > 0
        }

        val recentOverdue = tasks.filter {
            !it.isDone && (it.isExpired || (it.deadline in 1 until now))
        }

        val effectiveFocus = if (days == 30) focusSessions30d else focusSessionDao.getSessionsSinceSync(cutoffTime)
        val validFocus = effectiveFocus.filter { it.actualSeconds >= 60L }
        val focusStats = if (validFocus.isNotEmpty()) {
            val totalMin = validFocus.sumOf { it.actualSeconds } / 60L
            val completedPomodoros = validFocus.count { it.mode == "POMODORO" && it.completed }
            val avgMin = String.format(Locale.US, "%.1f", totalMin.toDouble() / validFocus.size)
            if (isZh) {
                "近${days}天有效专注统计: ${validFocus.size}次专注，累计${totalMin}分钟（单次均值${avgMin}分钟），完整完成番茄钟${completedPomodoros}次。"
            } else {
                "Past ${days}d focus stats: ${validFocus.size} sessions, ${totalMin}m total (avg ${avgMin}m), $completedPomodoros Pomodoros completed."
            }
        } else {
            if (isZh) "近${days}天无有效专注计时记录。" else "No focus sessions in last $days days."
        }

        if (recentCompleted.isEmpty() && recentOverdue.isEmpty()) {
            val emptyHeader = if (isZh) "最近${days}天无有效的完成时间统计数据。" else "No completion timing samples in last $days days."
            return "$emptyHeader\n$focusStats"
        }

        val timingData = recentCompleted.map { task ->
            val diff = task.completedAt!! - task.deadline
            val hours = diff / (1000 * 60 * 60)
            when {
                hours < -24 -> if (isZh) "提前1天以上" else "Over 1d early"
                hours < -2 -> if (isZh) "提前数小时" else "Hours early"
                hours < 2 -> if (isZh) "准时踩点完成" else "On time / Just in time"
                hours < 24 -> if (isZh) "延后数小时" else "Hours late"
                else -> if (isZh) "延后1天以上" else "Over 1d late"
            }
        }

        val distribution = timingData.groupingBy { it }.eachCount()
        return if (isZh) {
            """
最近${days}天完成任务时间分布 (共${recentCompleted.size}条):
${if (distribution.isEmpty()) "无完成且有截止时间的任务" else distribution.entries.joinToString("\n") { "- ${it.key}: ${it.value}次" }}

当前未完成的逾期任务数: ${recentOverdue.size}
$focusStats
            """.trimIndent()
        } else {
            """
Completion Timing Distribution (${days}d, ${recentCompleted.size} tasks):
${if (distribution.isEmpty()) "No completed tasks with deadlines" else distribution.entries.joinToString("\n") { "- ${it.key}: ${it.value}x" }}

Current Open Overdue Tasks: ${recentOverdue.size}
$focusStats
            """.trimIndent()
        }
    }

    private fun handleSubtaskUsage(
        allComposites: List<TaskDetailComposite>,
        allTasks: List<Task>
    ): String {
        val isZh = AppLocaleManager.isChinese()
        val withSubtasks = allComposites.filter { it.subTasks.isNotEmpty() }
        if (withSubtasks.isEmpty()) {
            return if (isZh) "用户暂未使用子任务功能。" else "User has not used subtasks yet."
        }
        val allSubTasks = withSubtasks.flatMap { it.subTasks }
        val completedSubtasks = allSubTasks.count { it.isCompleted }
        val completionRate = (completedSubtasks * 100) / allSubTasks.size
        val complexCandidates = allTasks.count {
            (it.deadline - it.startTime) >= 2 * 3600_000L || !it.description.isNullOrBlank()
        }.coerceAtLeast(withSubtasks.size)

        val avgSteps = String.format(Locale.US, "%.1f", allSubTasks.size.toDouble() / withSubtasks.size)
        return if (isZh) {
            """
子任务规划统计:
- 使用子任务的主任务数: ${withSubtasks.size} / ${allTasks.size}（中长跨度/复杂任务中占比约 ${(withSubtasks.size * 100) / complexCandidates}%）
- 子任务总步骤数: ${allSubTasks.size} (平均每任务 $avgSteps 步)
- 已完成子任务: $completedSubtasks (${completionRate}%)
            """.trimIndent()
        } else {
            """
Subtask Planning Stats:
- Parent Tasks with Subtasks: ${withSubtasks.size} / ${allTasks.size} (~${(withSubtasks.size * 100) / complexCandidates}% of complex tasks)
- Total Subtasks: ${allSubTasks.size} (avg $avgSteps per task)
- Completed Subtasks: $completedSubtasks ($completionRate%)
            """.trimIndent()
        }
    }

    private fun handleCategoryDistribution(
        tasks: List<Task>,
        categories: List<Category>,
        days: Int
    ): String {
        val isZh = AppLocaleManager.isChinese()
        val cutoffTime = System.currentTimeMillis() - (days * WINDOW_30D_MS / 30L)
        val recentTasks = tasks.filter { it.createdAt >= cutoffTime }.ifEmpty { tasks }

        if (recentTasks.isEmpty()) {
            return if (isZh) "最近${days}天无任务数据。" else "No task data in last $days days."
        }

        val catMap = categories.associateBy { it.id }
        val distribution = recentTasks.groupBy { it.categoryId }.mapValues { it.value.size }

        val result = StringBuilder(
            if (isZh) "最近${days}天任务分类分布 (共${recentTasks.size}个):\n"
            else "Category Distribution (${days}d, ${recentTasks.size} tasks):\n"
        )
        val unit = if (isZh) "个" else "tasks"
        distribution.entries.sortedByDescending { it.value }.forEach { (catId, count) ->
            val catName = catMap[catId]?.displayName(isZh) ?: if (isZh) "未知" else "Unknown"
            val percentage = (count * 100) / recentTasks.size
            result.append("- $catName: $count $unit ($percentage%)\n")
        }

        return result.toString().trim()
    }

    private suspend fun handleRoutePreferences(): String {
        val routeComponents = taskComponentDao.getComponentsByTypeSync(ComponentType.AMAP_ROUTE)
        return summarizeRoutePreferences(routeComponents)
    }

    private suspend fun handleLocationFootprints(): String {
        val isZh = AppLocaleManager.isChinese()
        val locations = userLocationDao.getAllLocationsSync()
        if (locations.isEmpty()) {
            return if (isZh) "暂无地点活动记录。" else "No location footprint records yet."
        }

        fun formatLocation(loc: UserLocationEntity, count: Int): String {
            val typeTag = if (loc.locationType != UserLocationEntity.TYPE_FREQUENT) {
                "[${UserLocationEntity.localizedTypeLabel(loc.locationType, isZh)}]"
            } else ""
            val addressPart = loc.address.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
            val timesSuffix = if (isZh) "次" else "x"
            return "$typeTag${loc.name}($count$timesSuffix$addressPart)"
        }

        val labeled = locations.filter { it.locationType != UserLocationEntity.TYPE_FREQUENT }
        val topOrigins = locations.filter { it.originCount > 0 }.sortedByDescending { it.originCount }.take(5)
        val topDests = locations.filter { it.destinationCount > 0 }.sortedByDescending { it.destinationCount }.take(5)
        val noneText = if (isZh) "暂无" else "None"
        return buildString {
            appendLine(if (isZh) "地点活动足迹:" else "Location Footprints:")
            if (labeled.isNotEmpty()) {
                val prefix = if (isZh) "- 已标记锚点地点: " else "- Saved Anchors: "
                appendLine(
                    prefix + labeled.joinToString(", ") { loc ->
                        val addr = loc.address.takeIf { it.isNotBlank() }?.let { "($it)" }.orEmpty()
                        "[${UserLocationEntity.localizedTypeLabel(loc.locationType, isZh)}]${loc.name}$addr"
                    }
                )
            }
            val origLabel = if (isZh) "- 常在地(出发): " else "- Frequent Origins: "
            val destLabel = if (isZh) "- 常去地(目的): " else "- Frequent Destinations: "
            appendLine("$origLabel${if (topOrigins.isEmpty()) noneText else topOrigins.joinToString(", ") { formatLocation(it, it.originCount) }}")
            append("$destLabel${if (topDests.isEmpty()) noneText else topDests.joinToString(", ") { formatLocation(it, it.destinationCount) }}")
        }.trim()
    }

    private fun parseAnalysisResult(
        analysisResult: String,
        completionRate: Double,
        delayedRate: Double,
        inputPreference: String,
        categoryFocus: String
    ): Result<UserProfileHistoryEntity> = parseProfileJsonToEntity(
        analysisResult = analysisResult,
        completionRate = completionRate,
        delayedRate = delayedRate,
        inputPreference = inputPreference,
        categoryFocus = categoryFocus
    )
}