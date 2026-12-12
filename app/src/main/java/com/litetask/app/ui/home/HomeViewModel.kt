package com.litetask.app.ui.home

import android.app.Application
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.litetask.app.data.model.Task
import com.litetask.app.data.model.SubTask
import com.litetask.app.data.model.TaskDetailComposite
import com.litetask.app.data.model.sortedByOrder
import com.litetask.app.data.ai.SubTaskGenerationMode
import com.litetask.app.data.ai.SubTaskGenerationSupport
import com.litetask.app.data.repository.TaskRepositoryImpl
import com.litetask.app.data.repository.AIRepository
import com.litetask.app.data.model.AccessPassData
import com.litetask.app.data.model.Category
import com.litetask.app.data.model.LinkBookmarkData
import com.litetask.app.data.model.TaskComponent
import com.litetask.app.data.model.TaskComponentRegistry
import com.litetask.app.data.model.TempComponentIdGenerator
import com.litetask.app.data.model.toEntity
import com.litetask.app.data.model.toTaskComponentsSafe
import com.litetask.app.data.repository.CategoryRepository
import com.litetask.app.util.AppLocaleManager
import com.litetask.app.util.AttachmentStorageHelper
import com.litetask.app.util.ShareIntentParser
import com.litetask.app.widget.WidgetUpdateHelper
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import com.litetask.app.R

/**
 * 首页 ViewModel
 * 
 * 数据加载策略：
 * 1. 未完成任务：通过 Room Flow 实时订阅，自动更新
 * 2. 已完成任务：分页加载，每页20条，滑动到底部时加载更多
 * 3. 懒更新：冷启动时自动将截止时间在当前时间之前的任务标记为过期状态
 */
@HiltViewModel
class HomeViewModel @Inject constructor(
    private val application: Application,
    private val taskRepository: TaskRepositoryImpl,
    private val aiRepository: AIRepository,
    private val categoryRepository: CategoryRepository,
    private val aiHistoryRepository: com.litetask.app.data.repository.AIHistoryRepository,
    private val speechHelper: com.litetask.app.util.SpeechRecognizerHelper,
    private val preferenceManager: com.litetask.app.data.local.PreferenceManager,
    private val aMapRepository: com.litetask.app.data.repository.AMapRepository,
    private val locationTracker: com.litetask.app.data.repository.LocationTracker,
    private val locationProvider: com.litetask.app.util.LocationProvider,
    private val userLocationDao: com.litetask.app.data.local.UserLocationDao,
    private val scheduleAdviceDao: com.litetask.app.data.local.DailyScheduleAdviceDao,
    private val scheduleAdviceAssistant: com.litetask.app.data.ai.DailyScheduleAdviceAssistant,
    private val userProfileAnalyzer: com.litetask.app.data.ai.UserProfileAnalyzer,
    private val focusTimerManager: com.litetask.app.util.FocusTimerManager
) : ViewModel() {

    val focusTimerState: StateFlow<com.litetask.app.util.FocusTimerState> = focusTimerManager.timerState

    fun openFocusSheet(task: Task? = null) {
        _uiState.update { it.copy(showFocusSheet = true, focusTargetTask = task) }
    }

    fun dismissFocusSheet() {
        _uiState.update { it.copy(showFocusSheet = false) }
    }

    fun startFocus(task: Task?, mode: com.litetask.app.util.FocusMode, plannedMinutes: Int) {
        focusTimerManager.start(task, mode, plannedMinutes)
    }

    fun restartFocus(mode: com.litetask.app.util.FocusMode, plannedMinutes: Int) {
        focusTimerManager.restartCurrent(mode, plannedMinutes)
    }

    fun pauseFocus() = focusTimerManager.pause()

    fun resumeFocus() = focusTimerManager.resume()

    fun finishFocusAndSave() = focusTimerManager.finishAndSave()

    fun abandonFocus() = focusTimerManager.abandon()

    fun resetFocusToIdle() = focusTimerManager.resetToIdle()

    // ==================== 数据加载配置 ====================
    
    companion object {
        /** 历史任务每页加载数量 */
        private const val PAGE_SIZE = 20
        private const val STALE_ADVICE_CUTOFF_MS = 5 * 60_000L
    }

    private var scheduleAdviceJob: Job? = null
    private var recurrenceBannerJob: Job? = null
    private var recordingFinalizingTimeoutJob: Job? = null

    // ==================== 初始化 ====================
    
    init {
        initializeData()
    }
    
    /**
     * 初始化数据加载
     * 
     * 执行顺序：
     * 1. 懒更新：标记过期任务为过期状态 + 标记过期提醒为已触发（IO线程）
     * 
     * 注：主要任务数据通过 getAllDisplayTasks() Flow 自动订阅，无需手动加载
     */
    private fun initializeData() {
        viewModelScope.launch(Dispatchers.IO) {
            // 懒更新 - 标记过期任务和提醒
            markOverdueTasksAsExpired()

            // 清理因异常中断遗留的生成中状态记录，并加载最近一次成功的日程建议
            scheduleAdviceDao.failStaleGenerating(System.currentTimeMillis() - STALE_ADVICE_CUTOFF_MS)
            val latestAdvice = scheduleAdviceDao.getLatestCompleted()
            _uiState.update {
                it.copy(
                    currentAdvice = latestAdvice,
                    scheduleAdviceError = null
                )
            }

            // 懒更新 - 并行检查每日日程建议与每周个人画像后台刷新（互不阻塞）
            launch { triggerDailyAnalysisIfNeeded() }
            launch { userProfileAnalyzer.triggerWeeklyAutoAnalysisIfNeeded() }
        }
    }

    // ==================== 数据流定义 ====================
    
    /** 所有需要显示的任务流（未完成 + 已过期 + 前20条已完成） */
    private val _allDisplayTasks = taskRepository.getAllDisplayTasks()
    
    /** 未完成任务流（实时订阅，自动更新） - 保留用于日历视图等 */
    private val _activeTasks = taskRepository.getActiveTasks()
    
    /** 额外的已完成任务列表（分页加载，用于"查看更多"功能） */
    private val _additionalHistoryTasks = MutableStateFlow<List<TaskDetailComposite>>(emptyList())
    
    /** 历史任务分页状态 */
    private var _historyPage = 1  // 从第1页开始，因为前20条已经在主流中
    private var _isHistoryExhausted = false
    private val _isLoadingHistory = MutableStateFlow(false)
    val isLoadingHistory: StateFlow<Boolean> = _isLoadingHistory.asStateFlow()
    
    /** 下拉刷新状态 */
    private val _isRefreshing = MutableStateFlow(false)
    val isRefreshing: StateFlow<Boolean> = _isRefreshing.asStateFlow()
    
    /** UI 状态（录音、AI分析等） */
    private val _uiState = MutableStateFlow(HomeUiState())
    val uiState: StateFlow<HomeUiState> = _uiState.asStateFlow()

    /** 所有分类列表 */
    val categories: StateFlow<List<Category>> = categoryRepository.getAllCategories()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val mergeTimelineExpiredTasksFlow: StateFlow<Boolean> = preferenceManager.mergeTimelineExpiredTasksFlow
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            preferenceManager.isTimelineExpiredMerged()
        )

    /**
     * 合并后的 Timeline 列表
     *
     * 默认结构：[未完成未过期] + [已过期分隔线] + [未完成已过期] + [已完成分隔线] + [已完成]
     * 开启列表合并排序后：[全部未完成(置顶与时间统一排序)] + [已完成分隔线] + [已完成]
     */
    val timelineItems: StateFlow<List<TimelineItem>> = combine(
        _allDisplayTasks,
        _additionalHistoryTasks,
        _isLoadingHistory,
        mergeTimelineExpiredTasksFlow
    ) { allTasks, additionalHistory, isLoading, mergeExpiredWithActive ->
        TimelineListSupport.buildTimelineItems(
            allTasks = allTasks,
            additionalHistory = additionalHistory,
            isLoading = isLoading,
            mergeExpiredWithActive = mergeExpiredWithActive
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // ==================== 高德地图与界面偏好配置 ====================
    
    val amapKey: StateFlow<String?> = preferenceManager.amapKeyFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), preferenceManager.getAMapKey())

    val showTimelineSearchBar: StateFlow<Boolean> = preferenceManager.showTimelineSearchBarFlow
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            preferenceManager.isTimelineSearchBarVisible()
        )

    val defaultFabAction: StateFlow<String> = preferenceManager.defaultFabActionFlow
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(5000),
            preferenceManager.getDefaultFabAction()
        )

    val frequentLocations: StateFlow<List<com.litetask.app.data.model.UserLocationEntity>> =
        userLocationDao.getAllLocationsFlow()
            .map { list ->
                list.filter { it.latitude != 0.0 && it.longitude != 0.0 }
                    .sortedByDescending { it.originCount + it.destinationCount }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    fun updateAMapKey(key: String) {
        preferenceManager.saveAMapKey(key)
    }

    /**
     * 简单地理编码实现 (IO线程)
     */
    suspend fun geocodeLocation(address: String): com.litetask.app.data.model.AMapRouteData? {
        return aMapRepository.geocodeLocation(address)
    }

    /**
     * 搜索地点建议 (IO线程)
     */
    suspend fun searchLocations(keyword: String): List<com.litetask.app.data.model.AMapRouteData> {
        return searchLocationsWithBias(keyword, biasLocation = null, city = null)
    }

    /**
     * 带位置偏向/城市限定的地点建议搜索（若未指定 biasLocation，则自动尝试本地缓存定位或最高频常驻地）
     */
    suspend fun searchLocationsWithBias(
        keyword: String,
        biasLocation: String? = null,
        city: String? = null
    ): List<com.litetask.app.data.model.AMapRouteData> {
        val resolvedBias = biasLocation?.takeIf { it.contains(",") } ?: resolveDefaultOriginBias()?.locationStr
        return aMapRepository.searchLocations(keyword, biasLocation = resolvedBias, city = city)
    }

    /**
     * 获取实况天气 (IO线程)
     */
    suspend fun getWeatherForAdcode(adcode: String): Pair<String, String>? {
        return aMapRepository.fetchWeather(adcode)
    }

    /**
     * 获取多日天气预报（供任务目标日期精确匹配）
     */
    suspend fun getWeatherForecastForAdcode(adcode: String): com.litetask.app.data.repository.AMapWeatherReport? {
        return aMapRepository.fetchWeatherForecast(adcode)
    }

    /**
     * 实时路线耗时与距离预估
     */
    suspend fun calculateRoute(
        originLat: Double,
        originLng: Double,
        destLat: Double,
        destLng: Double,
        mode: String,
        strategy: Int
    ): Pair<Int, Int>? {
        return aMapRepository.calculateRoute(
            originLng = originLng,
            originLat = originLat,
            destLng = destLng,
            destLat = destLat,
            mode = mode,
            strategy = strategy
        )
    }

    /**
     * 解析当前定位作为出发地选项（GCJ-02）
     */
    suspend fun resolveCurrentOriginOption(): com.litetask.app.ui.components.OriginOption? {
        val loc = locationProvider.getCurrentLocation() ?: return null
        return com.litetask.app.ui.components.OriginOption(
            name = if (AppLocaleManager.isChinese()) "当前定位" else "Current Location",
            lat = loc.latitude,
            lng = loc.longitude
        )
    }

    /**
     * 一键为指定任务添加建议出发提醒
     */
    fun addDepartureReminder(taskId: Long, triggerAtMillis: Long, label: String) {
        viewModelScope.launch {
            val added = taskRepository.addAndScheduleReminder(taskId, triggerAtMillis, label)
            withContext(Dispatchers.Main) {
                val isZh = AppLocaleManager.isChinese()
                val msg = if (added) {
                    if (isZh) "已设置出发提醒" else "Departure reminder set"
                } else {
                    if (isZh) "已有相近时间的提醒，或任务已失效" else "A nearby reminder already exists or task is inactive"
                }
                android.widget.Toast.makeText(application, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private data class OriginBias(val name: String, val lng: Double, val lat: Double) {
        val locationStr: String get() = "$lng,$lat"
    }

    private data class AiResolvedDraftBundle(
        val components: Map<Int, List<TaskComponent>>,
        val candidates: Map<Int, List<com.litetask.app.data.model.AMapRouteData>>,
        val subTasks: Map<Int, List<String>>,
        val initialReminders: Map<Int, List<com.litetask.app.data.model.ReminderConfig>>,
        val originalSnapshots: Map<Long, Task>
    )

    private var aiAnalysisJob: Job? = null

    fun cancelAiAnalysis() {
        aiAnalysisJob?.cancel()
        aiAnalysisJob = null
        locationTracker.clearPendingOrigin()
        _uiState.update {
            it.copy(
                isAnalyzing = false,
                agentStatus = "",
                agentLogs = emptyList(),
                recordingState = com.litetask.app.util.RecordingState.IDLE
            )
        }
    }

    private suspend fun resolveDefaultOriginBias(): OriginBias? {
        val cached = locationProvider.getCachedLocationOnly()
        if (cached != null) {
            return OriginBias(
                if (AppLocaleManager.isChinese()) "当前定位" else "Current Location",
                cached.longitude,
                cached.latitude
            )
        }
        val topSaved = withContext(Dispatchers.IO) {
            com.litetask.app.data.ai.AIAgentAssistant.selectFallbackOriginLocation(
                userLocationDao.getAllLocationsSync()
            )
        }
        return topSaved?.let { OriginBias(it.name, it.longitude, it.latitude) }
    }

    private suspend fun enrichRouteWithEta(
        route: com.litetask.app.data.model.AMapRouteData,
        origin: OriginBias?,
        preferredModeCode: String
    ): com.litetask.app.data.model.AMapRouteData {
        val resolvedMode = route.travelMode?.takeIf { it.isNotBlank() } ?: preferredModeCode
        if (origin == null || route.endLng == 0.0 || route.endLat == 0.0) {
            return route.copy(travelMode = resolvedMode)
        }
        val eta = runCatching {
            aMapRepository.calculateRoute(
                originLng = origin.lng,
                originLat = origin.lat,
                destLng = route.endLng,
                destLat = route.endLat,
                mode = resolvedMode,
                cityHint = route.adcode
            )
        }.getOrNull()
        return route.copy(
            startName = origin.name,
            startLng = origin.lng,
            startLat = origin.lat,
            travelMode = resolvedMode,
            estimatedDurationSec = eta?.first ?: route.estimatedDurationSec,
            estimatedDistanceMeters = eta?.second ?: route.estimatedDistanceMeters
        )
    }

    /**
     * 解析 AI 返回任务附带的目的地路线、子任务、智能提醒、网页/深链接与凭证号牌草稿
     */
    private suspend fun resolveAiParsedComponents(
        tasks: List<Task>,
        sourceText: String
    ): AiResolvedDraftBundle {
        val tasksWithComponents = mutableMapOf<Int, MutableList<TaskComponent>>()
        val candidatesMap = mutableMapOf<Int, List<com.litetask.app.data.model.AMapRouteData>>()
        val subTasksMap = mutableMapOf<Int, List<String>>()
        val initialRemindersMap = mutableMapOf<Int, List<com.litetask.app.data.model.ReminderConfig>>()
        val originalSnapshots = mutableMapOf<Long, Task>()

        // 0. 预加载修改场景下的原始任务快照（供 UI 展示前后时间/内容对比）
        tasks.forEach { task ->
            if (task.id > 0L && !originalSnapshots.containsKey(task.id)) {
                runCatching { taskRepository.getTaskByIdSync(task.id)?.task }
                    .getOrNull()
                    ?.let { originalSnapshots[task.id] = it }
            }
        }

        // 1. 解析高德目的地及多候选（Agent 直出坐标优先，不足时结合 Search + Geocode 补齐）
        val amapKey = preferenceManager.getAMapKey()
        val destinationEnabled = preferenceManager.isAiDestinationEnabled()
        val originBias = if (!amapKey.isNullOrBlank()) resolveDefaultOriginBias() else null

        if (!amapKey.isNullOrBlank()) {
            tasks.forEachIndexed { index, task ->
                val destination = task.parsedDestination
                val agentSpec = task.parsedRouteSpec
                val shouldResolve = destinationEnabled || (agentSpec != null && agentSpec.endLng != 0.0 && agentSpec.endLat != 0.0)
                if (!shouldResolve || (destination.isNullOrBlank() && agentSpec == null)) return@forEachIndexed

                val preferredMode = task.parsedTravelMode ?: "driving"
                try {
                    val searched = if (!destination.isNullOrBlank()) {
                        aMapRepository.searchLocations(
                            keyword = destination,
                            biasLocation = originBias?.locationStr
                        ).take(5)
                    } else emptyList()

                    val combinedCandidates = buildList<com.litetask.app.data.model.AMapRouteData> {
                        if (agentSpec != null && agentSpec.endLng != 0.0 && agentSpec.endLat != 0.0) {
                            add(agentSpec)
                        }
                        searched.forEach { item ->
                            val isDup = any { existing ->
                                existing.endName.equals(item.endName, ignoreCase = true) ||
                                    (kotlin.math.abs(existing.endLng - item.endLng) < 0.0002 &&
                                        kotlin.math.abs(existing.endLat - item.endLat) < 0.0002)
                            }
                            if (!isDup) add(item)
                        }
                        if (isEmpty() && !destination.isNullOrBlank()) {
                            aMapRepository.geocodeLocation(destination)?.let { add(it) }
                        }
                    }.take(5)

                    if (combinedCandidates.isNotEmpty()) {
                        val enrichedPrimary = enrichRouteWithEta(combinedCandidates[0], originBias, preferredMode)
                        val enrichedList = listOf(enrichedPrimary) + combinedCandidates.drop(1).map {
                            it.copy(travelMode = preferredMode)
                        }
                        candidatesMap[index] = enrichedList
                        tasksWithComponents.getOrPut(index) { mutableListOf() }.add(
                            TaskComponent.AMapComponent(
                                id = TempComponentIdGenerator.nextId(),
                                taskId = 0,
                                data = enrichedPrimary
                            )
                        )
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }
        }

        // 2. 挂载 AI 抽取或正则兜底的链接书签、凭证号牌与周期重复组件
        val autoSubTasksEnabled = preferenceManager.isAiAutoSubTasksEnabled()
        val autoRemindersEnabled = preferenceManager.isAiAutoRemindersEnabled()
        val nowMillis = System.currentTimeMillis()

        tasks.forEachIndexed { index, task ->
            val list = tasksWithComponents.getOrPut(index) { mutableListOf() }
            val taskSpecificText = "${task.title} ${task.description.orEmpty()}"
            val fallbackSource = if (tasks.size == 1) sourceText else taskSpecificText

            val fallbackPasses = if (task.parsedPasses.isEmpty()) {
                com.litetask.app.data.model.LinkAndPassSupport.extractPassesFallbackFromText(fallbackSource)
            } else emptyList()
            val mergedPasses = (task.parsedPasses + fallbackPasses)
                .distinctBy { it.primaryCode.trim().lowercase() }
            mergedPasses.forEach { passData ->
                list.add(
                    TaskComponent.AccessPassComponent(
                        id = TempComponentIdGenerator.nextId(),
                        taskId = 0,
                        data = passData
                    )
                )
            }

            val fallbackLinks = if (task.parsedLinks.isEmpty()) {
                com.litetask.app.data.model.LinkAndPassSupport.extractAllLinksFromText(fallbackSource)
            } else emptyList()
            val mergedLinks = (task.parsedLinks + fallbackLinks)
                .distinctBy { it.url.trim().lowercase() }
            mergedLinks.forEach { linkData ->
                list.add(
                    TaskComponent.LinkComponent(
                        id = TempComponentIdGenerator.nextId(),
                        taskId = 0,
                        data = linkData
                    )
                )
            }

            val recData = task.parsedRecurrence ?: com.litetask.app.data.model.RecurrenceEngine.extractFallbackFromText(
                fallbackSource,
                task.startTime
            )
            if (recData != null) {
                list.add(
                    TaskComponent.RecurrenceComponent(
                        id = TempComponentIdGenerator.nextId(),
                        taskId = 0,
                        data = recData
                    )
                )
            }

            // 3. 自动拆解子任务（受设置开关严格门控）
            if (autoSubTasksEnabled && task.parsedSubTasks.isNotEmpty()) {
                subTasksMap[index] = task.parsedSubTasks
            }

            // 4. 自动配置提醒（受设置开关门控；如有明确路程 ETA >= 10 分钟，自动补全出发缓冲提醒）
            if (autoRemindersEnabled) {
                val remindersForTask = task.parsedReminders.toMutableList()
                val primaryRoute = list.filterIsInstance<TaskComponent.AMapComponent>().firstOrNull()?.data
                val durationSec = primaryRoute?.estimatedDurationSec
                if (durationSec != null && durationSec >= 600) {
                    val leadMin = (((durationSec + 59) / 60) + 10).coerceIn(15, 180)
                    val triggerAt = task.startTime - leadMin * 60_000L
                    val hasExistingLeadCover = remindersForTask.any { cfg ->
                        cfg.calculateTriggerTime(task.startTime, task.deadline) <= triggerAt + 5 * 60_000L
                    }
                    if (triggerAt > nowMillis && !hasExistingLeadCover) {
                        remindersForTask.add(
                            com.litetask.app.data.model.ReminderConfig(
                                type = com.litetask.app.data.model.ReminderType.CUSTOM,
                                customValue = leadMin,
                                customUnit = com.litetask.app.data.model.ReminderTimeUnit.MINUTES,
                                customBase = com.litetask.app.data.model.ReminderBaseTime.BEFORE_START
                            )
                        )
                    }
                }
                if (remindersForTask.isNotEmpty()) {
                    initialRemindersMap[index] = remindersForTask
                }
            }
        }

        val cleanedMap = tasksWithComponents
            .filterValues { it.isNotEmpty() }
            .mapValues { it.value.toList() }
        return AiResolvedDraftBundle(
            components = cleanedMap,
            candidates = candidatesMap,
            subTasks = subTasksMap,
            initialReminders = initialRemindersMap,
            originalSnapshots = originalSnapshots
        )
    }

    fun selectAiRouteCandidate(taskIndex: Int, selected: com.litetask.app.data.model.AMapRouteData) {
        val currentMap = _uiState.value.aiParsedComponents.toMutableMap()
        val existingList = currentMap[taskIndex].orEmpty()
        val hasRoute = existingList.any { it is TaskComponent.AMapComponent }
        val updatedList = if (hasRoute) {
            existingList.map { comp ->
                if (comp is TaskComponent.AMapComponent) comp.copy(data = selected) else comp
            }
        } else {
            existingList + TaskComponent.AMapComponent(
                id = TempComponentIdGenerator.nextId(),
                taskId = 0,
                data = selected
            )
        }
        currentMap[taskIndex] = updatedList
        _uiState.update { it.copy(aiParsedComponents = currentMap) }
    }

    // ==================== 日期筛选（用于日历视图） ====================
    
    private val _selectedDate = MutableStateFlow(todayStartMillis())
    val selectedDate: StateFlow<Long> = _selectedDate.asStateFlow()
    
    /** 按日期筛选的任务（与选定日期有时间重叠） */
    val tasks: StateFlow<List<TaskDetailComposite>> = combine(
        _activeTasks,
        _selectedDate
    ) { tasks, date ->
        val dayStart = date
        val dayEnd = date + 24 * 60 * 60 * 1000L
        tasks.filter { it.task.startTime < dayEnd && it.task.deadline > dayStart }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    
    fun onDateSelected(date: Long) {
        _selectedDate.value = date
    }
    
    private fun todayStartMillis(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    // ==================== 数据加载方法 ====================
    
    /**
     * 懒更新：标记过期任务为过期状态 + 标记过期提醒为已触发
     */
    private suspend fun markOverdueTasksAsExpired() {
        try {
            val now = System.currentTimeMillis()
            taskRepository.autoSyncTaskExpiredStatus(now)
            taskRepository.autoMarkOverdueRemindersAsFired(now)
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }
    
    /**
     * 加载更多已完成任务（分页，超过前20条的部分）
     * 
     * 触发时机：列表滑动到底部
     * 加载策略：每次加载20条，从第21条开始，直到没有更多数据
     */
    fun loadMoreHistory() {
        if (_isLoadingHistory.value || _isHistoryExhausted) return
        
        viewModelScope.launch {
            _isLoadingHistory.value = true
            try {
                val offset = 20 + (_historyPage - 1) * PAGE_SIZE  // 跳过前20条
                val newItems = withContext(Dispatchers.IO) {
                    taskRepository.getHistoryTasks(PAGE_SIZE, offset)
                }
                
                if (newItems.isEmpty()) {
                    _isHistoryExhausted = true
                } else {
                    _additionalHistoryTasks.value = _additionalHistoryTasks.value + newItems
                    _historyPage++
                }
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                _isLoadingHistory.value = false
            }
        }
    }
    
    private suspend fun triggerDailyAnalysisIfNeeded() {
        val todayStart = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val existing = scheduleAdviceDao.getLatestCompleted()
        if (existing != null && existing.createdAt >= todayStart) return

        launchDailyScheduleAdviceGeneration(force = false)
    }

    fun triggerDailyAnalysis() {
        launchDailyScheduleAdviceGeneration(force = true)
    }

    private fun launchDailyScheduleAdviceGeneration(force: Boolean) {
        val previousJob = scheduleAdviceJob
        if (previousJob?.isActive == true && !force) return

        scheduleAdviceJob = viewModelScope.launch {
            if (force) {
                previousJob?.cancelAndJoin()
            }
            withContext(Dispatchers.IO) {
                generateDailyScheduleAdvice()
            }
        }
    }

    private suspend fun generateDailyScheduleAdvice() {
        var placeholderId = 0L
        val fallbackAdvice = _uiState.value.currentAdvice ?: scheduleAdviceDao.getLatestCompleted()
        try {
            placeholderId = scheduleAdviceDao.insert(
                com.litetask.app.data.model.DailyScheduleAdviceEntity(
                    shortTermJson = "{}", longTermJson = "{}", generationStatus = "GENERATING"
                )
            )
            _uiState.update {
                it.copy(
                    isGeneratingScheduleAdvice = true,
                    scheduleAdviceError = null,
                    scheduleAdviceLogs = emptyList()
                )
            }

            val isAgent = preferenceManager.isAiAgentEnabled()
            val result = if (isAgent) {
                scheduleAdviceAssistant.generateAdvice { msg ->
                    _uiState.update { state ->
                        state.copy(scheduleAdviceLogs = state.scheduleAdviceLogs + msg)
                    }
                }
            } else {
                scheduleAdviceAssistant.generateDirectAdvice { msg ->
                    _uiState.update { state ->
                        state.copy(scheduleAdviceLogs = state.scheduleAdviceLogs + msg)
                    }
                }
            }

            result.fold(
                onSuccess = { entity ->
                    val updated = entity.copy(id = placeholderId, isRead = false)
                    scheduleAdviceDao.insert(updated)
                    _uiState.update {
                        it.copy(
                            isGeneratingScheduleAdvice = false,
                            currentAdvice = updated,
                            scheduleAdviceError = null
                        )
                    }
                },
                onFailure = { e ->
                    if (placeholderId > 0) {
                        scheduleAdviceDao.updateGenerationStatus(placeholderId, "FAILED")
                    }
                    val errorMsg = e.message ?: if (AppLocaleManager.isChinese()) "生成失败" else "Generation failed"
                    _uiState.update {
                        it.copy(
                            isGeneratingScheduleAdvice = false,
                            currentAdvice = it.currentAdvice ?: fallbackAdvice,
                            scheduleAdviceError = errorMsg,
                            scheduleAdviceLogs = it.scheduleAdviceLogs + if (AppLocaleManager.isChinese()) "生成失败: $errorMsg" else "Failed: $errorMsg"
                        )
                    }
                }
            )
        } catch (e: CancellationException) {
            if (placeholderId > 0) {
                withContext(NonCancellable) {
                    try { scheduleAdviceDao.updateGenerationStatus(placeholderId, "FAILED") } catch (_: Exception) {}
                }
            }
            throw e
        } catch (e: Exception) {
            if (placeholderId > 0) {
                withContext(NonCancellable) {
                    try { scheduleAdviceDao.updateGenerationStatus(placeholderId, "FAILED") } catch (_: Exception) {}
                }
            }
            val errorMsg = e.message ?: if (AppLocaleManager.isChinese()) "未知错误" else "Unknown error"
            _uiState.update {
                it.copy(
                    isGeneratingScheduleAdvice = false,
                    currentAdvice = it.currentAdvice ?: fallbackAdvice,
                    scheduleAdviceError = errorMsg,
                    scheduleAdviceLogs = it.scheduleAdviceLogs + if (AppLocaleManager.isChinese()) "生成失败: $errorMsg" else "Failed: $errorMsg"
                )
            }
        }
    }

    fun toggleScheduleAdviceSheet(show: Boolean) {
        _uiState.update { it.copy(showScheduleAdviceSheet = show) }
        if (show) {
            viewModelScope.launch {
                val advice = _uiState.value.currentAdvice
                if (advice != null && !advice.isRead) {
                    scheduleAdviceDao.markAsRead(advice.id)
                    _uiState.update {
                        if (it.currentAdvice?.id == advice.id) {
                            it.copy(currentAdvice = advice.copy(isRead = true))
                        } else it
                    }
                }
            }
        }
    }

    fun loadLatestScheduleAdvice() {
        viewModelScope.launch(Dispatchers.IO) {
            val advice = scheduleAdviceDao.getLatestCompleted()
            _uiState.update { it.copy(currentAdvice = advice) }
        }
    }

    fun refreshScheduleAdvice() {
        launchDailyScheduleAdviceGeneration(force = true)
    }
    
    /**
     * 下拉刷新
     * 
     * 执行流程：
     * 1. 懒更新过期任务和提醒
     * 2. 重置额外历史任务分页状态
     * 
     * 注：主要数据通过Flow自动刷新
     */
    fun onRefresh() {
        if (_isRefreshing.value) return
        
        viewModelScope.launch {
            _isRefreshing.value = true
            try {
                // 懒更新（IO线程）
                withContext(Dispatchers.IO) {
                    markOverdueTasksAsExpired()
                }
                // 重置额外历史任务分页状态
                resetAdditionalHistoryPagination()
                // 动画延迟
                kotlinx.coroutines.delay(300)
            } catch (e: Exception) {
                e.printStackTrace()
            } finally {
                _isRefreshing.value = false
            }
        }
    }
    
    /**
     * 重置额外历史任务分页状态
     */
    private fun resetAdditionalHistoryPagination() {
        _additionalHistoryTasks.value = emptyList()
        _historyPage = 1
        _isHistoryExhausted = false
    }

    // ==================== 任务详情 ====================
    
    fun getTaskDetailFlow(taskId: Long): Flow<TaskDetailComposite> = 
        taskRepository.getTaskDetail(taskId)
    
    fun getTaskDetail(taskId: Long, onResult: (TaskDetailComposite) -> Unit) {
        viewModelScope.launch {
            taskRepository.getTaskDetail(taskId).take(1).collect { onResult(it) }
        }
    }

    private var recordingJob: kotlinx.coroutines.Job? = null
    
    /**
     * 检查 API Key 是否已配置
     */
    fun checkApiKey(): ApiKeyCheckResult {
        return if (preferenceManager.getAiConfigError() != null) {
            ApiKeyCheckResult.NotConfigured
        } else {
            ApiKeyCheckResult.Valid
        }
    }
    
    /**
     * 获取默认 FAB 操作
     */
    fun getDefaultFabAction(): String = preferenceManager.getDefaultFabAction()
    
    /**
     * 获取默认首页视图
     */
    fun getDefaultHomeView(): String = preferenceManager.getDefaultHomeView()
    
    /**
     * 获取甘特视图默认时间粒度
     */
    fun getGanttDefaultMode(): String = preferenceManager.getGanttDefaultMode()
    
    /**
     * 获取当前语音识别源信息
     */
    fun getSpeechSourceInfo(): com.litetask.app.util.SpeechSourceInfo {
        return speechHelper.getCurrentSourceInfo()
    }
    
    fun startRecording() {
        recordingFinalizingTimeoutJob?.cancel()
        recordingFinalizingTimeoutJob = null
        recordingJob?.cancel()
        recordingJob = viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isRecording = true,
                showVoiceResult = false,
                recognizedText = "",
                finalRecognizedText = "",
                recordingState = com.litetask.app.util.RecordingState.RECORDING
            )
            try {
                // 使用录音+实时识别
                speechHelper.startRecognition()
                    .collect { result ->
                        when (result) {
                            is com.litetask.app.util.VoiceRecordResult.RecordingStarted -> {
                                _uiState.value = _uiState.value.copy(
                                    recordingState = com.litetask.app.util.RecordingState.RECORDING
                                )
                            }
                            is com.litetask.app.util.VoiceRecordResult.RecognitionResult -> {
                                _uiState.value = _uiState.value.copy(recognizedText = result.text)
                            }
                            is com.litetask.app.util.VoiceRecordResult.FinalRecognitionResult -> {
                                val resolvedText = result.text.ifBlank { _uiState.value.recognizedText }
                                if (_uiState.value.recordingState == com.litetask.app.util.RecordingState.RECOGNIZING) {
                                    recordingFinalizingTimeoutJob?.cancel()
                                    recordingFinalizingTimeoutJob = null
                                    _uiState.value = _uiState.value.copy(
                                        isRecording = false,
                                        recognizedText = resolvedText,
                                        finalRecognizedText = resolvedText,
                                        recordingState = com.litetask.app.util.RecordingState.IDLE,
                                        showVoiceResult = true
                                    )
                                    speechHelper.release()
                                } else {
                                    _uiState.value = _uiState.value.copy(recognizedText = resolvedText)
                                }
                            }
                            is com.litetask.app.util.VoiceRecordResult.Error -> {
                                recordingFinalizingTimeoutJob?.cancel()
                                recordingFinalizingTimeoutJob = null
                                // 处理语音识别错误
                                val errorMessage = parseSpeechError(result.message)
                                _uiState.value = _uiState.value.copy(
                                    isRecording = false,
                                    showVoiceResult = false,
                                    showSpeechError = true,
                                    speechErrorMessage = errorMessage,
                                    recordingState = com.litetask.app.util.RecordingState.IDLE
                                )
                                speechHelper.release()
                            }
                            else -> {}
                        }
                    }

                // 若流在等待终稿状态下自然结束，进入确认界面
                if (_uiState.value.recordingState == com.litetask.app.util.RecordingState.RECOGNIZING) {
                    recordingFinalizingTimeoutJob?.cancel()
                    recordingFinalizingTimeoutJob = null
                    _uiState.value = _uiState.value.copy(
                        isRecording = false,
                        finalRecognizedText = _uiState.value.recognizedText,
                        recordingState = com.litetask.app.util.RecordingState.IDLE,
                        showVoiceResult = true
                    )
                    speechHelper.release()
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 协程被取消是正常行为（用户按返回键等），不显示错误
                if (_uiState.value.recordingState != com.litetask.app.util.RecordingState.IDLE &&
                    !_uiState.value.showVoiceResult
                ) {
                    _uiState.value = _uiState.value.copy(
                        isRecording = false,
                        recordingState = com.litetask.app.util.RecordingState.IDLE
                    )
                }
            } catch (e: Exception) {
                recordingFinalizingTimeoutJob?.cancel()
                recordingFinalizingTimeoutJob = null
                val errorMessage = parseSpeechError(e.message ?: "")
                _uiState.value = _uiState.value.copy(
                    isRecording = false,
                    showVoiceResult = false,
                    showSpeechError = true,
                    speechErrorMessage = errorMessage,
                    recordingState = com.litetask.app.util.RecordingState.IDLE
                )
                speechHelper.release()
            }
        }
    }
    
    /**
     * 解析语音识别错误信息
     */
    private fun parseSpeechError(errorMsg: String): String {
        return when {
            // 讯飞 / 语音识别错误码
            errorMsg.contains("App ID 不存在") || errorMsg.contains("App ID does not exist", ignoreCase = true) ->
                application.getString(R.string.error_speech_appid_not_exist)
            errorMsg.contains("App ID 已被禁用") || errorMsg.contains("App ID disabled", ignoreCase = true) ->
                application.getString(R.string.error_speech_appid_disabled)
            errorMsg.contains("没有实时语音转写权限") || errorMsg.contains("No real-time ASR permission", ignoreCase = true) ->
                application.getString(R.string.error_speech_no_permission)
            errorMsg.contains("签名错误") || errorMsg.contains("API Key") || errorMsg.contains("Signature", ignoreCase = true) ->
                application.getString(R.string.error_speech_apikey_invalid)
            errorMsg.contains("签名无效") || errorMsg.contains("Invalid signature", ignoreCase = true) ->
                application.getString(R.string.error_speech_signa_invalid)
            errorMsg.contains("时间戳过期") || errorMsg.contains("Timestamp expired", ignoreCase = true) ->
                application.getString(R.string.error_speech_timestamp_expired)
            errorMsg.contains("转写时长已用完") || errorMsg.contains("quota", ignoreCase = true) || errorMsg.contains("exhausted", ignoreCase = true) ->
                application.getString(R.string.error_speech_quota_exhausted)
            errorMsg.contains("并发数超限") || errorMsg.contains("concurrent", ignoreCase = true) ->
                application.getString(R.string.error_speech_concurrent_limit)
            errorMsg.contains("凭证未配置") || errorMsg.contains("not configured", ignoreCase = true) ->
                application.getString(R.string.error_speech_not_configured)
            // 通用错误
            errorMsg.contains("连接失败") || errorMsg.contains("网络") ||
                errorMsg.contains("Connection failed", ignoreCase = true) || errorMsg.contains("network", ignoreCase = true) ->
                application.getString(R.string.error_speech_network)
            errorMsg.contains("超时") || errorMsg.contains("timed out", ignoreCase = true) || errorMsg.contains("timeout", ignoreCase = true) ->
                application.getString(R.string.error_speech_timeout)
            else -> errorMsg.ifEmpty { application.getString(R.string.error_speech_unknown) }
        }
    }
    
    /**
     * 关闭语音识别错误提示
     */
    fun dismissSpeechError() {
        _uiState.value = _uiState.value.copy(showSpeechError = false, speechErrorMessage = "")
    }
    
    // 录音时长
    val recordingDuration: StateFlow<Long> = speechHelper.recordingDuration

    fun stopRecording() {
        recordingFinalizingTimeoutJob?.cancel()
        recordingFinalizingTimeoutJob = null
        recordingJob?.cancel()
        recordingJob = null
        speechHelper.release()
    }
    
    fun finishRecording() {
        if (speechHelper.currentProviderRequiresFinalPass() &&
            _uiState.value.recordingState == com.litetask.app.util.RecordingState.RECORDING
        ) {
            // MiMo ASR：先停麦克风并等待完整整句终稿识别，避免尾音截断或残缺预览
            speechHelper.stopListeningGracefully()
            _uiState.value = _uiState.value.copy(
                isRecording = false,
                recordingState = com.litetask.app.util.RecordingState.RECOGNIZING
            )
            recordingFinalizingTimeoutJob?.cancel()
            recordingFinalizingTimeoutJob = viewModelScope.launch {
                kotlinx.coroutines.delay(12_000L)
                if (_uiState.value.recordingState == com.litetask.app.util.RecordingState.RECOGNIZING) {
                    recordingJob?.cancel()
                    recordingJob = null
                    speechHelper.release()
                    _uiState.value = _uiState.value.copy(
                        isRecording = false,
                        finalRecognizedText = _uiState.value.recognizedText,
                        recordingState = com.litetask.app.util.RecordingState.IDLE,
                        showVoiceResult = true
                    )
                }
            }
            return
        }

        // 流式 ASR（讯飞 / Android STT）：直接停止录音并进入编辑确认状态
        recordingFinalizingTimeoutJob?.cancel()
        recordingFinalizingTimeoutJob = null
        recordingJob?.cancel()
        recordingJob = null
        speechHelper.release()
        
        // 停止录音但保持界面显示，让用户可以编辑或看到空状态提示
        _uiState.value = _uiState.value.copy(
            isRecording = false,
            recordingState = com.litetask.app.util.RecordingState.IDLE,
            showVoiceResult = true  // 显示结果界面（无论有无识别文字）
        )
    }
    
    fun finishRecordingWithText(editedText: String) {
        // 用户确认后，使用编辑后的文本进行 AI 分析
        if (editedText.isNotBlank()) {
            _uiState.value = _uiState.value.copy(
                isRecording = false,
                showVoiceResult = false,
                recordingState = com.litetask.app.util.RecordingState.PLAYING // 复用作为"分析中"状态
            )
            processVoiceCommand(editedText)
        } else {
            cancelRecording()
        }
    }
    
    fun cancelRecording() {
        recordingFinalizingTimeoutJob?.cancel()
        recordingFinalizingTimeoutJob = null
        recordingJob?.cancel()
        recordingJob = null
        speechHelper.release()
        _uiState.value = _uiState.value.copy(
            isRecording = false,
            showVoiceResult = false,
            recognizedText = "",
            finalRecognizedText = "",
            recordingState = com.litetask.app.util.RecordingState.IDLE
        )
    }

    private fun processVoiceCommand(text: String) {
        val isZh = AppLocaleManager.isChinese()
        executeAiTaskAnalysis(
            sourceType = com.litetask.app.data.model.AIHistorySource.VOICE,
            rawHistoryText = text,
            promptText = text,
            initialStatus = if (isZh) "正在理解您的语音..." else "Understanding your voice...",
            initialLogs = listOf(if (isZh) "语音识别完成: $text" else "Speech recognized: $text")
        )
    }

    /**
     * 文字输入分析：直接调用 AI 分析文本
     */
    fun analyzeTextInput(
        text: String,
        imageUris: List<android.net.Uri> = emptyList(),
        extraAttachmentUris: List<android.net.Uri> = emptyList()
    ) {
        val allAttachmentUris = (imageUris + extraAttachmentUris).distinct()
        executeAiTaskAnalysis(
            sourceType = com.litetask.app.data.model.AIHistorySource.TEXT,
            rawHistoryText = text,
            promptText = text,
            imageUris = imageUris,
            extraAttachmentUris = extraAttachmentUris,
            allAttachmentUris = allAttachmentUris,
            initialStatus = if (AppLocaleManager.isChinese()) "正在准备分析..." else "Preparing analysis...",
            initialLogs = emptyList()
        )
    }

    private fun executeAiTaskAnalysis(
        sourceType: com.litetask.app.data.model.AIHistorySource,
        rawHistoryText: String,
        promptText: String,
        imageUris: List<android.net.Uri> = emptyList(),
        extraAttachmentUris: List<android.net.Uri> = emptyList(),
        allAttachmentUris: List<android.net.Uri> = emptyList(),
        initialStatus: String,
        initialLogs: List<String>
    ) {
        aiAnalysisJob?.cancel()
        aiAnalysisJob = viewModelScope.launch {
            val thisJob = kotlinx.coroutines.currentCoroutineContext()[Job]
            var effectiveText = promptText
            try {
                val extraNames = if (extraAttachmentUris.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        extraAttachmentUris.map { ShareIntentParser.resolveDisplayName(application, it) }
                    }
                } else {
                    emptyList()
                }
                effectiveText = if (extraNames.isNotEmpty()) {
                    val base = promptText.trim()
                    val suffix = if (AppLocaleManager.isChinese()) {
                        "（附带分享文件：${extraNames.joinToString("、")}）"
                    } else {
                        " (Shared files: ${extraNames.joinToString(", ")})"
                    }
                    if (base.isEmpty()) suffix else "$base\n$suffix"
                } else {
                    promptText
                }

                val startLogs = if (initialLogs.isNotEmpty()) {
                    initialLogs
                } else {
                    listOf(
                        if (AppLocaleManager.isChinese()) {
                            "文本输入: $effectiveText" + (if (imageUris.isNotEmpty()) " (含${imageUris.size}张图片)" else "")
                        } else {
                            "Text input: $effectiveText" + (if (imageUris.isNotEmpty()) " (${imageUris.size} images)" else "")
                        }
                    )
                }
                _uiState.value = _uiState.value.copy(
                    isAnalyzing = true,
                    agentStatus = initialStatus,
                    agentLogs = startLogs
                )

                val imageBases64 = if (imageUris.isNotEmpty()) {
                    imageUris.mapNotNull { uriToBase64(application, it) }.takeIf { it.isNotEmpty() }
                } else null

                val result = aiRepository.parseTasksFromText("", effectiveText, imageBases64) { progress ->
                    _uiState.value = _uiState.value.copy(
                        agentStatus = progress,
                        agentLogs = _uiState.value.agentLogs + progress
                    )
                }

                result.onSuccess { tasks ->
                    val draftBundle = resolveAiParsedComponents(tasks, effectiveText)
                    val mergedComponents = draftBundle.components
                        .mapValues { it.value.toMutableList() }
                        .toMutableMap()

                    // 分享/图片附件：多任务时按标题与文件关键词匹配到最相关任务（避免 N 份冗余拷贝）
                    if (tasks.isNotEmpty() && allAttachmentUris.isNotEmpty()) {
                        val importedAttachments = withContext(Dispatchers.IO) {
                            allAttachmentUris.mapNotNull { uri ->
                                AttachmentStorageHelper.importFromUri(application, uri)?.let { data ->
                                    TaskComponent.FileComponent(
                                        id = TempComponentIdGenerator.nextId(),
                                        taskId = 0L,
                                        data = data
                                    )
                                }
                            }
                        }
                        if (importedAttachments.isNotEmpty()) {
                            val targetIdx = resolveAttachmentTargetTaskIndex(tasks, extraNames)
                            mergedComponents.getOrPut(targetIdx) { mutableListOf() }.addAll(importedAttachments)
                        }
                    }

                    recordAiHistory(
                        content = effectiveText,
                        sourceType = sourceType,
                        parsedCount = tasks.size,
                        isSuccess = true,
                        imageCount = imageUris.size
                    )

                    _uiState.value = _uiState.value.copy(
                        isAnalyzing = false,
                        showAiResult = true,
                        aiParsedTasks = tasks,
                        aiParsedComponents = mergedComponents.mapValues { it.value.toList() },
                        aiRouteCandidates = draftBundle.candidates,
                        aiParsedSubTasks = draftBundle.subTasks,
                        aiInitialReminders = draftBundle.initialReminders,
                        aiOriginalTaskSnapshots = draftBundle.originalSnapshots,
                        agentStatus = "",
                        agentLogs = emptyList(),
                        recordingState = com.litetask.app.util.RecordingState.IDLE
                    )
                }.onFailure { error ->
                    val errorMessage = parseAiError(error.message ?: "")
                    recordAiHistory(
                        content = effectiveText.ifBlank { rawHistoryText },
                        sourceType = sourceType,
                        parsedCount = 0,
                        isSuccess = false,
                        imageCount = imageUris.size,
                        errorMessage = errorMessage
                    )
                    _uiState.value = _uiState.value.copy(
                        isAnalyzing = false,
                        showAiError = true,
                        aiErrorMessage = errorMessage,
                        agentStatus = "",
                        agentLogs = emptyList(),
                        recordingState = com.litetask.app.util.RecordingState.IDLE
                    )
                }
            } catch (e: CancellationException) {
                if (aiAnalysisJob === thisJob) {
                    locationTracker.clearPendingOrigin()
                    _uiState.update {
                        it.copy(
                            isAnalyzing = false,
                            agentStatus = "",
                            agentLogs = emptyList(),
                            recordingState = com.litetask.app.util.RecordingState.IDLE
                        )
                    }
                }
                throw e
            }
        }
    }

    private fun resolveAttachmentTargetTaskIndex(
        tasks: List<Task>,
        attachmentNames: List<String>
    ): Int {
        if (tasks.size <= 1) return 0
        val stems = attachmentNames.map { name -> name.substringBeforeLast('.').trim().lowercase() }
            .filter { it.length >= 2 }
        val hintIdx = tasks.indexOfFirst { task ->
            val hay = "${task.title} ${task.description.orEmpty()}".lowercase()
            stems.any { hay.contains(it) } ||
                hay.contains("附件") || hay.contains("文档") || hay.contains("文件") || hay.contains("截图") ||
                hay.contains("attachment") || hay.contains("document") || hay.contains("file") || hay.contains("screenshot")
        }
        return if (hintIdx >= 0) hintIdx else 0
    }

    fun dismissAiError() {
        _uiState.value = _uiState.value.copy(showAiError = false, aiErrorMessage = "")
    }

    /**
     * 确认添加任务（带提醒、扩展组件与自动拆解子任务）
     */
    fun confirmAddTasksWithReminders(
        tasks: List<Task>,
        taskReminders: Map<Int, List<com.litetask.app.data.model.ReminderConfig>>,
        taskComponents: Map<Int, List<com.litetask.app.data.model.TaskComponent>> = emptyMap(),
        taskSubTasks: Map<Int, List<String>> = emptyMap()
    ) {
        viewModelScope.launch {
            if (tasks.isNotEmpty()) {
                tasks.forEachIndexed { index, task ->
                    val reminderConfigs = taskReminders[index] ?: emptyList()
                    val components = taskComponents[index] ?: emptyList()
                    val subTasks = taskSubTasks[index].orEmpty()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }

                    val reminders = reminderConfigs.mapNotNull { config ->
                        val triggerAt = config.calculateTriggerTime(task.startTime, task.deadline)
                        if (triggerAt > 0 && config.type != com.litetask.app.data.model.ReminderType.NONE) {
                            com.litetask.app.data.model.Reminder(
                                taskId = 0,
                                triggerAt = triggerAt,
                                label = config.generateLabel()
                            )
                        } else null
                    }

                    if (task.id != 0L) {
                        val hasComponents = components.isNotEmpty()
                        if (taskReminders.containsKey(index) && !task.isDone) {
                            taskRepository.updateTaskWithReminders(
                                task = task,
                                reminders = reminders,
                                syncToCalendar = !hasComponents
                            )
                        } else {
                            // Agent 修改已有任务但未显式调整提醒时，保留原有提醒不被清空
                            taskRepository.updateTask(
                                task = task,
                                syncToCalendar = !hasComponents
                            )
                        }
                        cleanupTaskFromAdditionalHistory(task.id)
                        if (subTasks.isNotEmpty()) {
                            taskRepository.insertSubTasksBatch(task.id, subTasks, replaceUncompleted = false)
                        }
                        if (hasComponents) {
                            val existingKeys = taskRepository.getComponentsByTaskIdSync(task.id)
                                .map { it.type to it.dataJson }
                                .toMutableSet()
                            components.forEach { component ->
                                val entity = component.toEntity(task.id)
                                if (existingKeys.add(entity.type to entity.dataJson)) {
                                    taskRepository.insertComponent(entity, syncCalendar = false)
                                }
                            }
                            taskRepository.triggerCalendarAutoSyncForTask(task.id)
                        }
                    } else {
                        taskRepository.insertTaskWithFullBundle(
                            task = task,
                            reminders = reminders,
                            subTasks = subTasks,
                            components = components,
                            syncToCalendar = true
                        )
                    }
                }
            }
            val previousPendingComponents = _uiState.value.aiParsedComponents.values.flatten()
            val retainedPaths = taskComponents.values
                .flatten()
                .filterIsInstance<TaskComponent.FileComponent>()
                .mapNotNull { it.data.managedFilePath }
                .toSet()
            val discardedFiles = previousPendingComponents
                .filterIsInstance<TaskComponent.FileComponent>()
                .filter { it.data.managedFilePath != null && it.data.managedFilePath !in retainedPaths }

            _uiState.value = _uiState.value.copy(
                showAiResult = false,
                aiParsedTasks = emptyList(),
                aiParsedComponents = emptyMap(),
                aiRouteCandidates = emptyMap(),
                aiParsedSubTasks = emptyMap(),
                aiInitialReminders = emptyMap(),
                aiOriginalTaskSnapshots = emptyMap()
            )
            if (discardedFiles.isNotEmpty()) {
                viewModelScope.launch(Dispatchers.IO) {
                    discardedFiles.forEach {
                        AttachmentStorageHelper.deleteManagedFileIfOwned(application, it.data)
                    }
                }
            }
            WidgetUpdateHelper.refreshAllWidgets(application)
            if (tasks.isNotEmpty()) {
                viewModelScope.launch(Dispatchers.IO) {
                    locationTracker.commitPendingOrigin()
                    tasks.forEachIndexed { index, task ->
                        val amapComps = taskComponents[index]
                            ?.filterIsInstance<TaskComponent.AMapComponent>()
                            .orEmpty()
                        if (amapComps.isNotEmpty()) {
                            locationTracker.saveDestinationsFromComponents(amapComps)
                        } else {
                            locationTracker.saveDestinationFromTasks(listOf(task))
                        }
                    }
                }
            }
        }
    }
    
    fun updateAiParsedTask(index: Int, task: Task) {
        val currentTasks = _uiState.value.aiParsedTasks.toMutableList()
        if (index in currentTasks.indices) {
            currentTasks[index] = task
            _uiState.value = _uiState.value.copy(aiParsedTasks = currentTasks)
        }
    }

    private fun <T> reindexAfterRemoval(source: Map<Int, T>, removedIndex: Int): Map<Int, T> {
        return source.entries.mapNotNull { (k, v) ->
            when {
                k < removedIndex -> k to v
                k > removedIndex -> (k - 1) to v
                else -> null
            }
        }.toMap()
    }
    
    fun deleteAiParsedTask(index: Int) {
        val currentTasks = _uiState.value.aiParsedTasks.toMutableList()
        if (index in currentTasks.indices) {
            val removedFiles = _uiState.value.aiParsedComponents[index]
                ?.filterIsInstance<TaskComponent.FileComponent>()
                .orEmpty()
            currentTasks.removeAt(index)
            val reindexedComponents = reindexAfterRemoval(_uiState.value.aiParsedComponents, index)
            val reindexedCandidates = reindexAfterRemoval(_uiState.value.aiRouteCandidates, index)
            val reindexedSubTasks = reindexAfterRemoval(_uiState.value.aiParsedSubTasks, index)
            val reindexedReminders = reindexAfterRemoval(_uiState.value.aiInitialReminders, index)
            _uiState.value = _uiState.value.copy(
                aiParsedTasks = currentTasks,
                aiParsedComponents = reindexedComponents,
                aiRouteCandidates = reindexedCandidates,
                aiParsedSubTasks = reindexedSubTasks,
                aiInitialReminders = reindexedReminders
            )
            if (removedFiles.isNotEmpty()) {
                val retainedPaths = reindexedComponents.values.flatten()
                    .filterIsInstance<TaskComponent.FileComponent>()
                    .mapNotNull { it.data.managedFilePath }
                    .toSet()
                viewModelScope.launch(Dispatchers.IO) {
                    removedFiles.forEach {
                        if (it.data.managedFilePath !in retainedPaths) {
                            AttachmentStorageHelper.deleteManagedFileIfOwned(application, it.data)
                        }
                    }
                }
            }
        }
    }

    // ==================== 任务 CRUD 操作 ====================
    
    fun addTask(task: Task) {
        viewModelScope.launch { 
            taskRepository.insertTask(task)
            WidgetUpdateHelper.refreshAllWidgets(application)
        }
    }
    
    /** 添加任务（带组件和提醒） */
    fun addTaskWithComponents(
        task: Task, 
        reminderConfigs: List<com.litetask.app.data.model.ReminderConfig>,
        components: List<com.litetask.app.data.model.TaskComponent>
    ) {
        viewModelScope.launch {
            // 1. 插入任务并获取 ID (Repository 需要修改以返回新 ID，目前暂不支持，先用 work-around)
            // 由于 Room 的 insertTask 返回 Row ID，我们需要 Repository 返回它
            // 临时方案：先插入任务，再查询最新插入的任务 ID (存在并发风险，单人使用尚可)
            
            // 更稳健的方案：修改 TaskRepository.insertTaskWithReminders 返回 taskId
            // 这里假设我们稍后会修改 Repository，先写逻辑
            
            // 计算提醒
            val reminders = reminderConfigs.mapNotNull { config ->
                val triggerAt = config.calculateTriggerTime(task.startTime, task.deadline)
                if (triggerAt > 0 && config.type != com.litetask.app.data.model.ReminderType.NONE) {
                    com.litetask.app.data.model.Reminder(taskId = 0, triggerAt = triggerAt, label = config.generateLabel())
                } else null
            }
            
            // 插入任务、提醒与组件，并在全部落库后统一触发系统日历同步
            taskRepository.insertTaskWithComponentsAndReminders(
                task = task,
                reminders = reminders,
                components = components
            )
            
            WidgetUpdateHelper.refreshAllWidgets(application)
            if (components.any { it is com.litetask.app.data.model.TaskComponent.AMapComponent }) {
                viewModelScope.launch(Dispatchers.IO) {
                    locationTracker.saveDestinationsFromComponents(components)
                }
            }
        }
    }
    
    /** 添加任务并设置提醒 */
    fun addTaskWithReminders(task: Task, reminderConfigs: List<com.litetask.app.data.model.ReminderConfig>) {
        viewModelScope.launch {
            val reminders = reminderConfigs.mapNotNull { config ->
                val triggerAt = config.calculateTriggerTime(task.startTime, task.deadline)
                if (triggerAt > 0 && config.type != com.litetask.app.data.model.ReminderType.NONE) {
                    com.litetask.app.data.model.Reminder(taskId = 0, triggerAt = triggerAt, label = config.generateLabel())
                } else null
            }
            taskRepository.insertTaskWithReminders(task, reminders)
            WidgetUpdateHelper.refreshAllWidgets(application)
        }
    }

    fun toggleTaskDone(task: Task) {
        viewModelScope.launch {
            if (!task.isDone) {
                // 未完成 -> 已完成
                val spawned = taskRepository.markTaskDone(task)
                if (spawned != null) showRecurrenceSpawnBanner(spawned)
                refreshHistoryAfterCompletion()
            } else {
                // 已完成 -> 未完成：使用状态跟踪更新，确保数据一致性
                taskRepository.updateTaskWithStatusTracking(task, task.copy(isDone = false))
                // 从额外历史列表中移除（如果存在）
                cleanupTaskFromAdditionalHistory(task.id)
            }
            WidgetUpdateHelper.refreshAllWidgets(application)
        }
    }

    fun updateTask(task: Task) {
        viewModelScope.launch {
            if (task.isDone && task.completedAt == null) {
                // 核心逻辑：只有从未完成变为完成（即 completedAt 为空）时，才触发完成专门处理
                // 这确保了编辑已完成任务时，原始完成时间不会被“现在”覆盖
                val spawned = taskRepository.markTaskDone(task)
                if (spawned != null) showRecurrenceSpawnBanner(spawned)
                refreshHistoryAfterCompletion()
            } else {
                // 已完成任务的编辑，或者从未完成到未完成的更新
                taskRepository.updateTask(task)
                // 如果任务从历史列表中重新激活，从额外历史列表移除
                if (!task.isDone) {
                    cleanupTaskFromAdditionalHistory(task.id)
                }
            }
            WidgetUpdateHelper.refreshAllWidgets(application)
        }
    }
    
    /**
     * 更新任务状态（带状态跟踪）
     */
    fun updateTaskWithStatusTracking(oldTask: Task, newTask: Task) {
        viewModelScope.launch {
            val spawned = taskRepository.updateTaskWithStatusTracking(oldTask, newTask)
            if (spawned != null) showRecurrenceSpawnBanner(spawned)
            
            // 如果任务状态发生变化，更新UI列表
            when {
                !oldTask.isDone && newTask.isDone -> {
                    // 任务完成，刷新历史列表
                    refreshHistoryAfterCompletion()
                }
                oldTask.isDone && !newTask.isDone -> {
                    // 任务重新激活，从额外历史列表移除
                    cleanupTaskFromAdditionalHistory(newTask.id)
                }
            }
            
            WidgetUpdateHelper.refreshAllWidgets(application)
        }
    }

    fun dismissRecurrenceSpawnBanner() {
        recurrenceBannerJob?.cancel()
        recurrenceBannerJob = null
        _uiState.update { it.copy(recentRecurrenceSpawn = null) }
    }

    fun undoRecentRecurrenceSpawn() {
        val spawn = _uiState.value.recentRecurrenceSpawn ?: return
        dismissRecurrenceSpawnBanner()
        viewModelScope.launch {
            taskRepository.undoGeneratedRecurrence(spawn)
            WidgetUpdateHelper.refreshAllWidgets(application)
        }
    }

    private fun showRecurrenceSpawnBanner(spawn: com.litetask.app.data.model.RecurrenceEngine.RecurrenceSpawnResult) {
        recurrenceBannerJob?.cancel()
        _uiState.update { it.copy(recentRecurrenceSpawn = spawn) }
        recurrenceBannerJob = viewModelScope.launch {
            kotlinx.coroutines.delay(8000L)
            _uiState.update { state ->
                if (state.recentRecurrenceSpawn?.nextTask?.id == spawn.nextTask.id) {
                    state.copy(recentRecurrenceSpawn = null)
                } else state
            }
        }
    }
    
    /**
     * 重新激活过期任务
     */
    fun reactivateExpiredTask(task: Task, newDeadline: Long) {
        viewModelScope.launch {
            taskRepository.reactivateExpiredTask(task.id, newDeadline)
            WidgetUpdateHelper.refreshAllWidgets(application)
        }
    }
    
    /**
     * 获取过期任务列表
     */
    suspend fun getExpiredTasks(limit: Int, offset: Int) = 
        taskRepository.getExpiredTasks(limit, offset)
    
    /** 更新任务并更新提醒（保留已有组件不被清空） */
    fun updateTaskWithReminders(task: Task, reminderConfigs: List<com.litetask.app.data.model.ReminderConfig>) {
        viewModelScope.launch {
            if (task.isDone) {
                taskRepository.updateTask(task)
                WidgetUpdateHelper.refreshAllWidgets(application)
                return@launch
            }
            val reminders = reminderConfigs.mapNotNull { config ->
                val triggerAt = config.calculateTriggerTime(task.startTime, task.deadline)
                if (triggerAt > 0 && config.type != com.litetask.app.data.model.ReminderType.NONE) {
                    com.litetask.app.data.model.Reminder(
                        taskId = task.id,
                        triggerAt = triggerAt,
                        label = config.generateLabel()
                    )
                } else null
            }
            taskRepository.updateTaskWithReminders(task, reminders)
            cleanupTaskFromAdditionalHistory(task.id)
            WidgetUpdateHelper.refreshAllWidgets(application)
        }
    }

    /** 更新任务（带组件和提醒） */
    fun updateTaskWithComponents(
        task: Task, 
        reminderConfigs: List<com.litetask.app.data.model.ReminderConfig>,
        components: List<TaskComponent>
    ) {
        viewModelScope.launch {
            // 对于已完成任务，只更新任务信息，不处理提醒（已完成任务不需要提醒）
            if (task.isDone) {
                taskRepository.updateTask(task, syncToCalendar = false)
                // 更新组件 (即使已完成也允许编辑组件，由增量同步统一触发日历同步)
                updateComponentsForTask(task.id, components)

                WidgetUpdateHelper.refreshAllWidgets(application)
                return@launch
            }

            val reminders = reminderConfigs.mapNotNull { config ->
                val triggerAt = config.calculateTriggerTime(task.startTime, task.deadline)
                if (triggerAt > 0 && config.type != com.litetask.app.data.model.ReminderType.NONE) {
                    com.litetask.app.data.model.Reminder(taskId = task.id, triggerAt = triggerAt, label = config.generateLabel())
                } else null
            }
            taskRepository.updateTaskWithReminders(task, reminders, syncToCalendar = false)

            // 增量同步组件并统一触发系统日历同步
            updateComponentsForTask(task.id, components)

            cleanupTaskFromAdditionalHistory(task.id)
            WidgetUpdateHelper.refreshAllWidgets(application)
        }
    }

    /**
     * 增量同步任务的组件（保留未变更组件 ID 与创建时间，避免覆盖式删除导致引用或历史失效）
     */
    private suspend fun updateComponentsForTask(taskId: Long, newComponents: List<TaskComponent>) {
        val oldComponents = taskRepository.syncTaskComponents(
            taskId = taskId,
            newComponents = newComponents,
            syncCalendar = true
        )
        val addedOrChangedRoutes = TaskComponentRegistry.extractAddedOrChangedRoutes(
            oldComponents = oldComponents,
            newComponents = newComponents
        )
        val remainingFilePaths = newComponents.filterIsInstance<TaskComponent.FileComponent>()
            .mapNotNull { it.data.managedFilePath }
            .toSet()
        val removedManagedFiles = oldComponents.filterIsInstance<TaskComponent.FileComponent>()
            .filter { it.data.managedFilePath != null && it.data.managedFilePath !in remainingFilePaths }
        val remainingVoicePaths = newComponents.filterIsInstance<TaskComponent.VoiceNoteComponent>()
            .map { it.data.filePath }
            .toSet()
        val removedVoiceNotes = oldComponents.filterIsInstance<TaskComponent.VoiceNoteComponent>()
            .filter { it.data.filePath.isNotBlank() && it.data.filePath !in remainingVoicePaths }
        if (addedOrChangedRoutes.isNotEmpty() || removedManagedFiles.isNotEmpty() || removedVoiceNotes.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                if (addedOrChangedRoutes.isNotEmpty()) {
                    locationTracker.saveDestinationsFromComponents(addedOrChangedRoutes)
                }
                (removedManagedFiles + removedVoiceNotes).forEach { cleanupUnusedManagedComponentMedia(it) }
            }
        }
    }

    fun deleteTask(task: Task) {
        viewModelScope.launch { 
            taskRepository.deleteTaskWithReminders(task)
            WidgetUpdateHelper.refreshAllWidgets(application)
        }
    }
    
    /** 任务完成后刷新额外历史列表 */
    private suspend fun refreshHistoryAfterCompletion() {
        // 由于主要数据通过Flow自动更新，这里只需要重置额外的历史任务
        resetAdditionalHistoryPagination()
        
        // 延迟一小段时间确保数据库更新完成，避免UI闪烁
        kotlinx.coroutines.delay(80)
    }
    
    /**
     * 从额外历史列表中移除指定任务
     */
    private fun cleanupTaskFromAdditionalHistory(taskId: Long) {
        val current = _additionalHistoryTasks.value
        val filtered = current.filter { it.task.id != taskId }
        if (filtered.size != current.size) {
            _additionalHistoryTasks.value = filtered
        }
    }

    // ==================== 子任务操作 ====================
    
    fun addSubTask(taskId: Long, content: String) {
        viewModelScope.launch {
            taskRepository.addSubTask(taskId, content)
        }
    }
    
    fun updateSubTaskStatus(subTaskId: Long, completed: Boolean) {
        viewModelScope.launch { taskRepository.updateSubTaskStatus(subTaskId, completed) }
    }

    fun updateSubTaskContent(taskId: Long, subTaskId: Long, content: String) {
        viewModelScope.launch {
            taskRepository.updateSubTaskContent(taskId, subTaskId, content)
        }
    }

    fun reorderSubTasks(taskId: Long, orderedSubTasks: List<SubTask>) {
        viewModelScope.launch {
            taskRepository.reorderSubTasks(taskId, orderedSubTasks)
        }
    }
    
    fun deleteSubTask(subTask: SubTask) {
        viewModelScope.launch { taskRepository.deleteSubTask(subTask) }
    }
    
    fun updateTaskWithSubTasks(task: Task, subTasks: List<SubTask>) {
        viewModelScope.launch { taskRepository.updateTaskWithSubTasks(task, subTasks) }
    }

    // ==================== 提醒相关 ====================
    
    fun getRemindersForTask(taskId: Long): Flow<List<com.litetask.app.data.model.Reminder>> =
        taskRepository.getRemindersByTaskId(taskId)
    
    suspend fun getRemindersForTaskSync(taskId: Long): List<com.litetask.app.data.model.Reminder> =
        taskRepository.getRemindersByTaskIdSync(taskId)

    fun dismissAiResult() {
        locationTracker.clearPendingOrigin()
        val pendingFiles = _uiState.value.aiParsedComponents.values
            .flatten()
            .filterIsInstance<TaskComponent.FileComponent>()
        _uiState.value = _uiState.value.copy(
            showAiResult = false,
            aiParsedTasks = emptyList(),
            aiParsedComponents = emptyMap(),
            aiRouteCandidates = emptyMap(),
            aiParsedSubTasks = emptyMap(),
            aiInitialReminders = emptyMap(),
            aiOriginalTaskSnapshots = emptyMap()
        )
        if (pendingFiles.isNotEmpty()) {
            viewModelScope.launch(Dispatchers.IO) {
                pendingFiles.forEach {
                    AttachmentStorageHelper.deleteManagedFileIfOwned(application, it.data)
                }
            }
        }
    }
    
    // ==================== AI 子任务生成 ====================

    /**
     * 生成子任务（支持补充上下文、模式切换与多模态图片）
     */
    fun generateSubTasksWithContext(
        task: Task,
        additionalContext: String = "",
        mode: SubTaskGenerationMode = SubTaskGenerationMode.APPEND_NEXT,
        imageUris: List<android.net.Uri> = emptyList()
    ) {
        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isAnalyzing = true,
                agentStatus = if (AppLocaleManager.isChinese()) "正在准备任务上下文..." else "Preparing task context...",
                agentLogs = listOf(
                    if (AppLocaleManager.isChinese()) {
                        "主任务: ${task.title}" +
                            (if (imageUris.isNotEmpty()) " (含${imageUris.size}张参考图片)" else "")
                    } else {
                        "Main task: ${task.title}" +
                            (if (imageUris.isNotEmpty()) " (${imageUris.size} reference images)" else "")
                    }
                ),
                subTaskGenerationMode = mode,
                subTaskRefinementError = null
            )

            val configError = preferenceManager.getAiConfigError()
            if (configError != null) {
                _uiState.value = _uiState.value.copy(
                    isAnalyzing = false,
                    showAiError = true,
                    aiErrorMessage = configError,
                    showSubTaskInput = false
                )
                return@launch
            }

            try {
                val imageBases64 = imageUris.mapNotNull { uriToBase64(application, it) }.takeIf { it.isNotEmpty() }

                val result = aiRepository.generateSubTasks(
                    task = task,
                    additionalContext = additionalContext,
                    imageBases64 = imageBases64,
                    mode = mode
                ) { progress ->
                    _uiState.value = _uiState.value.copy(
                        agentStatus = progress,
                        agentLogs = _uiState.value.agentLogs + progress
                    )
                }

                result.onSuccess { subTasks ->
                    recordAiHistory(
                        content = SubTaskGenerationSupport.buildSubTaskHistorySummary(
                            mode = mode,
                            additionalContext = additionalContext,
                            refinementFeedback = "",
                            generatedSteps = subTasks
                        ),
                        sourceType = com.litetask.app.data.model.AIHistorySource.SUBTASK,
                        parsedCount = subTasks.size,
                        isSuccess = true,
                        targetTitle = task.title,
                        imageCount = imageUris.size
                    )

                    _uiState.value = _uiState.value.copy(
                        isAnalyzing = false,
                        showSubTaskResult = true,
                        generatedSubTasks = subTasks,
                        currentTask = task,
                        showSubTaskInput = false,
                        subTaskGenerationMode = mode,
                        lastSubTaskAdditionalContext = additionalContext,
                        lastSubTaskImageBases64 = imageBases64,
                        isRefiningSubTasks = false,
                        subTaskRefinementError = null
                    )
                }.onFailure { error ->
                    val errorMessage = parseAiError(error.message ?: "")
                    recordAiHistory(
                        content = additionalContext,
                        sourceType = com.litetask.app.data.model.AIHistorySource.SUBTASK,
                        parsedCount = 0,
                        isSuccess = false,
                        targetTitle = task.title,
                        imageCount = imageUris.size,
                        errorMessage = errorMessage
                    )
                    _uiState.value = _uiState.value.copy(
                        isAnalyzing = false,
                        showAiError = true,
                        aiErrorMessage = errorMessage,
                        showSubTaskInput = false
                    )
                }
            } catch (e: Exception) {
                val errorMessage = parseAiError(e.message ?: "")
                recordAiHistory(
                    content = additionalContext,
                    sourceType = com.litetask.app.data.model.AIHistorySource.SUBTASK,
                    parsedCount = 0,
                    isSuccess = false,
                    targetTitle = task.title,
                    imageCount = imageUris.size,
                    errorMessage = errorMessage
                )
                _uiState.value = _uiState.value.copy(
                    isAnalyzing = false,
                    showAiError = true,
                    aiErrorMessage = if (AppLocaleManager.isChinese()) {
                        "子任务生成失败: ${e.message ?: errorMessage}"
                    } else {
                        "Subtask generation failed: ${e.message ?: errorMessage}"
                    },
                    showSubTaskInput = false
                )
            }
        }
    }

    /**
     * 在结果确认弹窗内按微调意见重新生成一版子任务（保持上下文与图片不丢失）
     */
    fun refineGeneratedSubTasks(currentDraftSteps: List<String>, feedback: String) {
        val state = _uiState.value
        val task = state.currentTask ?: return
        if (state.isRefiningSubTasks) return
        val trimmedFeedback = feedback.trim().ifEmpty {
            if (AppLocaleManager.isChinese()) "请重新生成一版视角更清晰的执行步骤" else "Please regenerate clearer actionable execution steps"
        }

        viewModelScope.launch {
            _uiState.value = _uiState.value.copy(
                isRefiningSubTasks = true,
                subTaskRefinementError = null
            )
            try {
                val result = aiRepository.generateSubTasks(
                    task = task,
                    additionalContext = state.lastSubTaskAdditionalContext,
                    imageBases64 = state.lastSubTaskImageBases64,
                    mode = state.subTaskGenerationMode,
                    previousGeneratedSteps = currentDraftSteps,
                    refinementFeedback = trimmedFeedback
                )
                result.onSuccess { refinedSteps ->
                    recordAiHistory(
                        content = SubTaskGenerationSupport.buildSubTaskHistorySummary(
                            mode = state.subTaskGenerationMode,
                            additionalContext = state.lastSubTaskAdditionalContext,
                            refinementFeedback = trimmedFeedback,
                            generatedSteps = refinedSteps
                        ),
                        sourceType = com.litetask.app.data.model.AIHistorySource.SUBTASK,
                        parsedCount = refinedSteps.size,
                        isSuccess = true,
                        targetTitle = task.title,
                        imageCount = state.lastSubTaskImageBases64?.size ?: 0
                    )
                    _uiState.value = _uiState.value.copy(
                        isRefiningSubTasks = false,
                        generatedSubTasks = refinedSteps,
                        subTaskRefinementError = null
                    )
                }.onFailure { error ->
                    val errMsg = parseAiError(error.message ?: "")
                    recordAiHistory(
                        content = trimmedFeedback,
                        sourceType = com.litetask.app.data.model.AIHistorySource.SUBTASK,
                        parsedCount = 0,
                        isSuccess = false,
                        targetTitle = task.title,
                        imageCount = state.lastSubTaskImageBases64?.size ?: 0,
                        errorMessage = errMsg
                    )
                    _uiState.value = _uiState.value.copy(
                        isRefiningSubTasks = false,
                        subTaskRefinementError = errMsg
                    )
                }
            } catch (e: Exception) {
                _uiState.value = _uiState.value.copy(
                    isRefiningSubTasks = false,
                    subTaskRefinementError = parseAiError(e.message ?: "")
                )
            }
        }
    }
    
    /**
     * 统一记录 AI 解析与拆解历史，保持用户原始输入纯净并保留结构化上下文
     */
    private fun recordAiHistory(
        content: String,
        sourceType: com.litetask.app.data.model.AIHistorySource,
        parsedCount: Int,
        isSuccess: Boolean,
        targetTitle: String? = null,
        imageCount: Int = 0,
        errorMessage: String? = null
    ) {
        viewModelScope.launch {
            aiHistoryRepository.insertHistory(
                com.litetask.app.data.model.AIHistory(
                    content = content.trim(),
                    sourceType = sourceType,
                    parsedCount = parsedCount.coerceAtLeast(0),
                    isSuccess = isSuccess,
                    targetTitle = targetTitle?.trim()?.takeIf { it.isNotEmpty() },
                    imageCount = imageCount.coerceAtLeast(0),
                    errorMessage = errorMessage?.trim()?.takeIf { it.isNotEmpty() }
                )
            )
        }
    }

    /**
     * 解析 AI 错误信息
     */
    private fun parseAiError(errorMsg: String): String {
        val isZh = AppLocaleManager.isChinese()
        return when {
            errorMsg.contains("API Key 无效") || errorMsg.contains("Invalid API Key", ignoreCase = true) ->
                application.getString(R.string.error_api_key_invalid)
            errorMsg.contains("未设置 API Key") || errorMsg.contains("API Key is not set", ignoreCase = true) || errorMsg.contains("API Key not configured", ignoreCase = true) ->
                application.getString(R.string.error_api_key_not_set)
            errorMsg.contains("权限不足") || errorMsg.contains("Insufficient permission", ignoreCase = true) ->
                application.getString(R.string.error_api_key_permission)
            errorMsg.contains("请求过于频繁") || errorMsg.contains("Too many requests", ignoreCase = true) || errorMsg.contains("rate limit", ignoreCase = true) ->
                application.getString(R.string.error_rate_limit)
            errorMsg.contains("无法连接") || errorMsg.contains("网络") ||
                errorMsg.contains("Unable to connect", ignoreCase = true) || errorMsg.contains("network", ignoreCase = true) ->
                application.getString(R.string.error_network)
            errorMsg.contains("超时") || errorMsg.contains("timed out", ignoreCase = true) || errorMsg.contains("timeout", ignoreCase = true) ->
                application.getString(R.string.error_timeout)
            errorMsg.contains("未能生成有效的子任务") || errorMsg.contains("No valid subtasks generated", ignoreCase = true) ->
                if (isZh) {
                    "AI 无法为该任务生成有效的子任务。请尝试：\n• 提供更详细的任务描述\n• 使用长按详细输入模式\n• 稍后重试"
                } else {
                    "AI could not generate valid subtasks. Try:\n• Providing more details\n• Using Detailed Input mode\n• Trying again later"
                }
            errorMsg.contains("生成的子任务数量不足") || errorMsg.contains("Not enough subtasks", ignoreCase = true) ->
                if (isZh) {
                    "任务可能过于简单或描述不够详细。建议：\n• 确认任务是否需要拆解\n• 提供更多任务背景信息\n• 使用详细输入模式"
                } else {
                    "This task may be too brief or simple. Try:\n• Checking whether breakdown is needed\n• Adding more context\n• Using Detailed Input mode"
                }
            errorMsg.contains("响应格式错误") || errorMsg.contains("响应格式异常") || errorMsg.contains("Invalid response format", ignoreCase = true) ->
                if (isZh) "AI 响应格式异常，请稍后重试" else "Unexpected AI response format. Please try again."
            errorMsg.contains("API 错误") || errorMsg.contains("API error", ignoreCase = true) ->
                if (isZh) "AI 服务出现问题，请稍后重试" else "AI service error. Please try again later."
            errorMsg.contains("当前 AI 提供商不支持") || errorMsg.contains("does not support", ignoreCase = true) ->
                if (isZh) "当前 AI 提供商不支持子任务生成功能" else "The current AI provider does not support subtask generation."
            else -> errorMsg.ifEmpty { application.getString(R.string.error_ai_analysis) }
        }
    }
    
    /**
     * 显示子任务详细输入对话框，并异步同步该任务的已有子任务用于展示和模式切换
     */
    fun showSubTaskInputDialog(task: Task) {
        _uiState.value = _uiState.value.copy(
            showSubTaskInput = true,
            currentTask = task,
            currentTaskSubTasks = emptyList(),
            subTaskGenerationMode = SubTaskGenerationMode.APPEND_NEXT,
            subTaskRefinementError = null
        )
        viewModelScope.launch {
            val detail = taskRepository.getTaskByIdSync(task.id)
            if (_uiState.value.currentTask?.id == task.id) {
                _uiState.value = _uiState.value.copy(
                    currentTaskSubTasks = detail?.subTasks?.sortedByOrder().orEmpty()
                )
            }
        }
    }
    
    /**
     * 关闭子任务输入对话框
     */
    fun dismissSubTaskInput() {
        _uiState.value = _uiState.value.copy(
            showSubTaskInput = false,
            currentTask = null,
            currentTaskSubTasks = emptyList(),
            lastSubTaskAdditionalContext = "",
            lastSubTaskImageBases64 = null
        )
    }
    
    /**
     * 确认添加生成的子任务
     */
    fun confirmAddSubTasks(subTasks: List<String>, replaceUncompleted: Boolean = false) {
        val currentTask = _uiState.value.currentTask
        
        if (currentTask != null && subTasks.isNotEmpty()) {
            viewModelScope.launch {
                taskRepository.insertSubTasksBatch(
                    taskId = currentTask.id,
                    contents = subTasks,
                    replaceUncompleted = replaceUncompleted
                )
            }
        }
        
        _uiState.value = _uiState.value.copy(
            showSubTaskResult = false,
            generatedSubTasks = emptyList(),
            currentTask = null,
            currentTaskSubTasks = emptyList(),
            lastSubTaskAdditionalContext = "",
            lastSubTaskImageBases64 = null,
            isRefiningSubTasks = false,
            subTaskRefinementError = null
        )
    }
    
    fun dismissSubTaskResult() {
        _uiState.value = _uiState.value.copy(
            showSubTaskResult = false,
            generatedSubTasks = emptyList(),
            currentTask = null,
            currentTaskSubTasks = emptyList(),
            lastSubTaskAdditionalContext = "",
            lastSubTaskImageBases64 = null,
            isRefiningSubTasks = false,
            subTaskRefinementError = null
        )
    }

    suspend fun getComponentsForTaskSync(taskId: Long): List<TaskComponent> {
        return taskRepository.getComponentsByTaskIdSync(taskId).toTaskComponentsSafe()
    }

    /**
     * 为已有任务直接新增单个扩展组件（如详情弹窗快捷添加）
     */
    fun addComponentToTask(taskId: Long, component: TaskComponent) {
        addComponentsToTask(taskId, listOf(component))
    }

    /**
     * 批量挂载组件到已有任务（供详情页添加与系统级外部分享落地）
     */
    fun addComponentsToTask(taskId: Long, components: List<TaskComponent>) {
        if (taskId <= 0L || components.isEmpty()) return
        viewModelScope.launch {
            val existingKeys = taskRepository.getComponentsByTaskIdSync(taskId)
                .map { it.type to it.dataJson }
                .toMutableSet()
            val addedRoutes = mutableListOf<TaskComponent.AMapComponent>()
            components.forEach { component ->
                val entity = component.toEntity(taskId)
                if (existingKeys.add(entity.type to entity.dataJson)) {
                    taskRepository.insertComponent(entity, syncCalendar = false)
                    if (component is TaskComponent.AMapComponent) {
                        addedRoutes.add(component)
                    }
                }
            }
            taskRepository.triggerCalendarAutoSyncForTask(taskId)
            if (addedRoutes.isNotEmpty()) {
                withContext(Dispatchers.IO) {
                    locationTracker.saveDestinationsFromComponents(addedRoutes)
                }
            }
            WidgetUpdateHelper.refreshAllWidgets(application)
        }
    }

    private suspend fun buildShareComponents(
        taskId: Long,
        links: List<LinkBookmarkData>,
        passes: List<AccessPassData>,
        uris: List<android.net.Uri>
    ): List<TaskComponent> = withContext(Dispatchers.IO) {
        val result = mutableListOf<TaskComponent>()
        links.forEach { link ->
            result.add(TaskComponent.LinkComponent(TempComponentIdGenerator.nextId(), taskId, link))
        }
        passes.forEach { pass ->
            result.add(TaskComponent.AccessPassComponent(TempComponentIdGenerator.nextId(), taskId, pass))
        }
        uris.forEach { uri ->
            AttachmentStorageHelper.importFromUri(application, uri)?.let { data ->
                result.add(TaskComponent.FileComponent(TempComponentIdGenerator.nextId(), taskId, data))
            }
        }
        result
    }

    fun importShareToExistingTask(
        taskId: Long,
        links: List<LinkBookmarkData>,
        passes: List<AccessPassData>,
        uris: List<android.net.Uri>,
        onFinished: (Int) -> Unit
    ) {
        viewModelScope.launch {
            val components = buildShareComponents(taskId, links, passes, uris)
            if (components.isNotEmpty()) {
                addComponentsToTask(taskId, components)
            }
            onFinished(components.size)
        }
    }

    fun prepareShareForManualAdd(
        links: List<LinkBookmarkData>,
        passes: List<AccessPassData>,
        uris: List<android.net.Uri>,
        onReady: (List<TaskComponent>) -> Unit
    ) {
        viewModelScope.launch {
            val components = buildShareComponents(0L, links, passes, uris)
            onReady(components)
        }
    }

    /**
     * 更新单个已落库的扩展组件
     */
    fun updateComponentInTask(component: TaskComponent) {
        if (component.taskId <= 0L || component.id <= 0L) return
        viewModelScope.launch {
            taskRepository.updateComponent(component.toEntity(component.taskId), syncCalendar = true)
            if (component is TaskComponent.AMapComponent) {
                withContext(Dispatchers.IO) {
                    locationTracker.saveDestinationsFromComponents(listOf(component))
                }
            }
            WidgetUpdateHelper.refreshAllWidgets(application)
        }
    }

    /**
     * 对语音备忘录音频文件执行解码与语音转文字。
     */
    suspend fun transcribeVoiceNote(data: com.litetask.app.data.model.VoiceNoteData): Result<String> {
        return speechHelper.transcribeAudioFile(data.filePath)
    }

    private suspend fun cleanupUnusedManagedComponentMedia(component: TaskComponent) {
        when (component) {
            is TaskComponent.FileComponent -> {
                if (!taskRepository.isManagedFileStillReferenced(component.data.managedFilePath)) {
                    AttachmentStorageHelper.deleteManagedFileIfOwned(application, component.data)
                }
            }
            is TaskComponent.VoiceNoteComponent -> {
                if (!taskRepository.isManagedFileStillReferenced(component.data.filePath)) {
                    AttachmentStorageHelper.deleteManagedVoiceNoteIfOwned(application, component.data)
                }
            }
            else -> Unit
        }
    }

    /**
     * 删除任务组件
     */
    fun deleteComponent(component: TaskComponent) {
        if (component.id <= 0L) return
        viewModelScope.launch {
            taskRepository.deleteComponent(component.toEntity(component.taskId), syncCalendar = true)
            if (component is TaskComponent.FileComponent || component is TaskComponent.VoiceNoteComponent) {
                withContext(Dispatchers.IO) {
                    cleanupUnusedManagedComponentMedia(component)
                }
            }
            WidgetUpdateHelper.refreshAllWidgets(application)
        }
    }

    /**
     * 判断当前模型是否支持多模态（图片）输入
     */
    fun isMultimodalModel(): Boolean {
        return preferenceManager.isMultimodalEnabled()
    }

    /**
     * 将图片 URI 转为 Base64 并进行采样与压缩（IO 线程执行，限制在约 1MB~5MB 内）
     */
    suspend fun uriToBase64(context: android.content.Context, uri: android.net.Uri): String? = withContext(Dispatchers.IO) {
        try {
            val boundsOptions = android.graphics.BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                android.graphics.BitmapFactory.decodeStream(stream, null, boundsOptions)
            }
            if (boundsOptions.outWidth <= 0 || boundsOptions.outHeight <= 0) {
                return@withContext null
            }

            val maxDimension = 1600
            var sampleSize = 1
            while (
                boundsOptions.outWidth / sampleSize > maxDimension ||
                boundsOptions.outHeight / sampleSize > maxDimension
            ) {
                sampleSize *= 2
            }

            val decodeOptions = android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sampleSize
            }
            val bitmap = context.contentResolver.openInputStream(uri)?.use { stream ->
                android.graphics.BitmapFactory.decodeStream(stream, null, decodeOptions)
            } ?: return@withContext null

            try {
                val out = java.io.ByteArrayOutputStream()
                val targetBytes = 1024 * 1024
                val maxBytes = 5 * 1024 * 1024
                val qualities = intArrayOf(85, 70, 55, 40)
                var compressed: ByteArray? = null
                for (q in qualities) {
                    out.reset()
                    bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, q, out)
                    val candidate = out.toByteArray()
                    compressed = candidate
                    if (candidate.size <= targetBytes) break
                }
                val finalBytes = compressed?.takeIf { it.size <= maxBytes } ?: return@withContext null
                android.util.Base64.encodeToString(finalBytes, android.util.Base64.NO_WRAP)
            } finally {
                bitmap.recycle()
            }
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }
}

data class HomeUiState(
    val isRecording: Boolean = false,
    val isAnalyzing: Boolean = false,
    val showAiResult: Boolean = false,
    val showVoiceResult: Boolean = false,   // 录音结束后显示结果界面（无论有无识别文字）
    val showAiError: Boolean = false,       // 显示 AI 错误界面
    val aiErrorMessage: String = "",        // AI 错误信息
    val showSpeechError: Boolean = false,   // 显示语音识别错误界面
    val speechErrorMessage: String = "",    // 语音识别错误信息
    val aiParsedTasks: List<Task> = emptyList(),
    val aiParsedComponents: Map<Int, List<com.litetask.app.data.model.TaskComponent>> = emptyMap(), // AI 解析生成的组件（如地图）
    val aiRouteCandidates: Map<Int, List<com.litetask.app.data.model.AMapRouteData>> = emptyMap(), // AI 目的地多候选列表
    val aiParsedSubTasks: Map<Int, List<String>> = emptyMap(), // AI 自动拆解的子任务步骤
    val aiInitialReminders: Map<Int, List<com.litetask.app.data.model.ReminderConfig>> = emptyMap(), // AI 预配置的提醒列表
    val aiOriginalTaskSnapshots: Map<Long, Task> = emptyMap(), // Agent 修改已有任务前的原始快照
    val recognizedText: String = "",        // 实时识别的文字
    val finalRecognizedText: String = "",   // 最终识别结果
    val recordingState: com.litetask.app.util.RecordingState = com.litetask.app.util.RecordingState.IDLE,
    
    // 子任务生成相关
    val showSubTaskInput: Boolean = false,  // 显示子任务详细输入对话框
    val showSubTaskResult: Boolean = false, // 显示子任务生成结果
    val generatedSubTasks: List<String> = emptyList(), // 生成的子任务列表
    val currentTask: Task? = null,          // 当前处理的任务
    val currentTaskSubTasks: List<SubTask> = emptyList(), // 当前任务已有子任务（用于模式与去重对比）
    val subTaskGenerationMode: SubTaskGenerationMode = SubTaskGenerationMode.APPEND_NEXT,
    val lastSubTaskAdditionalContext: String = "",
    val lastSubTaskImageBases64: List<String>? = null,
    val isRefiningSubTasks: Boolean = false,
    val subTaskRefinementError: String? = null,

    // Agent 思考过程相关
    val agentStatus: String = "",           // 当前 Agent 正在执行的操作
    val agentLogs: List<String> = emptyList(), // Agent 历史操作日志
    
    // 日程建议相关
    val isGeneratingScheduleAdvice: Boolean = false,
    val currentAdvice: com.litetask.app.data.model.DailyScheduleAdviceEntity? = null,
    val scheduleAdviceLogs: List<String> = emptyList(),
    val scheduleAdviceError: String? = null,
    val showScheduleAdviceSheet: Boolean = false,

    // 专注计时弹窗状态
    val showFocusSheet: Boolean = false,
    val focusTargetTask: Task? = null,

    // 周期重复任务自动生成下一期横幅
    val recentRecurrenceSpawn: com.litetask.app.data.model.RecurrenceEngine.RecurrenceSpawnResult? = null
)

// 检查 API Key 结果
sealed class ApiKeyCheckResult {
    object Valid : ApiKeyCheckResult()
    object NotConfigured : ApiKeyCheckResult()
}