package com.litetask.app.data.ai

import com.litetask.app.data.local.DailyScheduleAdviceDao
import com.litetask.app.data.local.PreferenceManager
import com.litetask.app.data.model.DailyScheduleAdviceEntity
import com.litetask.app.util.AppLocaleManager
import com.litetask.app.util.DailyAdviceScheduleSupport
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Singleton

sealed class BackgroundAdviceRunResult {
    data class Generated(val advice: DailyScheduleAdviceEntity) : BackgroundAdviceRunResult()
    data class Skipped(val reason: String) : BackgroundAdviceRunResult()
    data class Failed(val errorMessage: String, val retryable: Boolean) : BackgroundAdviceRunResult()
}

/**
 * 每日日程规划统一编排中心：
 * 协调前台首页与后台定时 Worker 的生成流程，通过进程级互斥锁、实时日志流与超时保护避免重复扣费或假死。
 */
@Singleton
class DailyScheduleAdviceCoordinator @Inject constructor(
    private val scheduleAdviceDao: DailyScheduleAdviceDao,
    private val scheduleAdviceAssistant: DailyScheduleAdviceAssistant,
    private val preferenceManager: PreferenceManager
) {
    companion object {
        private const val STALE_ADVICE_CUTOFF_MS = 5 * 60_000L
        private const val MAX_GENERATION_TIMEOUT_MS = 3 * 60_000L
    }

    private val generationMutex = Mutex()

    private val _isGenerating = MutableStateFlow(false)
    val isGenerating: StateFlow<Boolean> = _isGenerating.asStateFlow()

    private val _liveLogs = MutableStateFlow<List<String>>(emptyList())
    val liveLogs: StateFlow<List<String>> = _liveLogs.asStateFlow()

    suspend fun failStaleGenerating() = withContext(Dispatchers.IO) {
        scheduleAdviceDao.failStaleGenerating(System.currentTimeMillis() - STALE_ADVICE_CUTOFF_MS)
    }

    /**
     * 前台首页初始化时的自动补检：
     * 若今日已有已完成记录，或后台任务正在生成，则直接跳过不重复请求。
     */
    suspend fun generateIfNeededForToday(
        onProgress: (String) -> Unit = {}
    ): Result<DailyScheduleAdviceEntity>? = withContext(Dispatchers.IO) {
        if (generationMutex.isLocked) return@withContext null
        generationMutex.withLock {
            val todayStart = Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, 0)
                set(Calendar.MINUTE, 0)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }.timeInMillis
            val existing = scheduleAdviceDao.getLatestCompleted()
            if (existing != null && existing.createdAt >= todayStart) {
                return@withLock null
            }
            executeGenerationLocked(isBackground = false, onProgress = onProgress)
        }
    }

    /**
     * 前台手动刷新：等待当前互斥锁释放后执行一次新的生成。
     */
    suspend fun generateForegroundForce(
        onProgress: (String) -> Unit = {}
    ): Result<DailyScheduleAdviceEntity> = withContext(Dispatchers.IO) {
        generationMutex.withLock {
            executeGenerationLocked(isBackground = false, onProgress = onProgress)
        }
    }

    /**
     * 后台定时任务入口：
     * 检查 API 配置、去重窗口并调用后台安全模式（仅缓存定位/锚定地点）生成日程建议。
     */
    suspend fun runBackgroundScheduledAnalysis(
        timeoutMs: Long = MAX_GENERATION_TIMEOUT_MS
    ): BackgroundAdviceRunResult = withContext(Dispatchers.IO) {
        if (generationMutex.isLocked) {
            return@withContext BackgroundAdviceRunResult.Skipped("ALREADY_RUNNING")
        }

        generationMutex.withLock {
            val now = System.currentTimeMillis()
            val todayIso = DailyAdviceScheduleSupport.formatLocalDateIso(now)
            scheduleAdviceDao.failStaleGenerating(now - STALE_ADVICE_CUTOFF_MS)

            val providerId = preferenceManager.getAiProvider()
            val apiKey = preferenceManager.getApiKey(providerId).orEmpty()
            val configError = preferenceManager.getAiConfigError(apiKey)
            if (configError != null) {
                preferenceManager.recordDailyAdviceBackgroundRun(
                    dateIso = todayIso,
                    runAtMillis = now,
                    status = DailyAdviceScheduleSupport.STATUS_SKIPPED_NO_KEY,
                    error = configError,
                    markTodayCompleted = false
                )
                return@withLock BackgroundAdviceRunResult.Skipped("NO_API_KEY")
            }

            val latestCompleted = scheduleAdviceDao.getLatestCompleted()
            val shouldSkip = DailyAdviceScheduleSupport.shouldSkipScheduledGeneration(
                nowMillis = now,
                lastScheduledRunDate = preferenceManager.getDailyAdviceLastRunDate(),
                latestCompletedCreatedAt = latestCompleted?.createdAt,
                force = false,
                rescheduledAtMillis = preferenceManager.getDailyAdviceRescheduledAt()
            )
            if (shouldSkip) {
                preferenceManager.recordDailyAdviceBackgroundRun(
                    dateIso = todayIso,
                    runAtMillis = now,
                    status = DailyAdviceScheduleSupport.STATUS_SKIPPED_RECENT,
                    error = "",
                    markTodayCompleted = true
                )
                return@withLock BackgroundAdviceRunResult.Skipped("RECENT_OR_ALREADY_DONE_TODAY")
            }

            executeGenerationLocked(
                isBackground = true,
                timeoutMs = timeoutMs,
                onProgress = {}
            ).fold(
                onSuccess = { advice ->
                    preferenceManager.recordDailyAdviceBackgroundRun(
                        dateIso = todayIso,
                        runAtMillis = System.currentTimeMillis(),
                        status = DailyAdviceScheduleSupport.STATUS_SUCCESS,
                        error = "",
                        markTodayCompleted = true
                    )
                    BackgroundAdviceRunResult.Generated(advice)
                },
                onFailure = { error ->
                    val message = error.message
                        ?: if (AppLocaleManager.isChinese()) "后台生成失败" else "Background generation failed"
                    preferenceManager.recordDailyAdviceBackgroundRun(
                        dateIso = todayIso,
                        runAtMillis = System.currentTimeMillis(),
                        status = DailyAdviceScheduleSupport.STATUS_FAILED,
                        error = message,
                        markTodayCompleted = false
                    )
                    BackgroundAdviceRunResult.Failed(errorMessage = message, retryable = true)
                }
            )
        }
    }

    private suspend fun executeGenerationLocked(
        isBackground: Boolean,
        timeoutMs: Long = MAX_GENERATION_TIMEOUT_MS,
        onProgress: (String) -> Unit
    ): Result<DailyScheduleAdviceEntity> {
        var placeholderId = 0L
        _liveLogs.value = emptyList()
        _isGenerating.value = true

        val dispatchProgress: (String) -> Unit = { msg ->
            if (msg.isNotBlank()) {
                _liveLogs.update { it + msg }
            }
            onProgress(msg)
        }

        return try {
            placeholderId = scheduleAdviceDao.insert(
                DailyScheduleAdviceEntity(
                    shortTermJson = "{}",
                    longTermJson = "{}",
                    generationStatus = "GENERATING"
                )
            )
            val isAgent = preferenceManager.isAiAgentEnabled()
            val result = withTimeout(timeoutMs) {
                if (isAgent) {
                    scheduleAdviceAssistant.generateAdvice(
                        isBackground = isBackground,
                        onProgress = dispatchProgress
                    )
                } else {
                    scheduleAdviceAssistant.generateDirectAdvice(
                        isBackground = isBackground,
                        onProgress = dispatchProgress
                    )
                }
            }

            result.fold(
                onSuccess = { entity ->
                    val updated = entity.copy(id = placeholderId, isRead = false)
                    scheduleAdviceDao.insert(updated)
                    Result.success(updated)
                },
                onFailure = { e ->
                    if (placeholderId > 0L) {
                        scheduleAdviceDao.updateGenerationStatus(placeholderId, "FAILED")
                    }
                    Result.failure(e)
                }
            )
        } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
            if (placeholderId > 0L) {
                withContext(NonCancellable) {
                    runCatching { scheduleAdviceDao.updateGenerationStatus(placeholderId, "FAILED") }
                }
            }
            val timeoutMsg = if (AppLocaleManager.isChinese()) {
                "日程分析超时，请检查网络或切换响应更快的模型后重试"
            } else {
                "Schedule analysis timed out. Check your connection or try a faster model."
            }
            _liveLogs.update { it + timeoutMsg }
            Result.failure(Exception(timeoutMsg))
        } catch (e: CancellationException) {
            if (placeholderId > 0L) {
                withContext(NonCancellable) {
                    runCatching { scheduleAdviceDao.updateGenerationStatus(placeholderId, "FAILED") }
                }
            }
            throw e
        } catch (e: Exception) {
            if (placeholderId > 0L) {
                runCatching { scheduleAdviceDao.updateGenerationStatus(placeholderId, "FAILED") }
            }
            Result.failure(e)
        } finally {
            _isGenerating.value = false
        }
    }
}
