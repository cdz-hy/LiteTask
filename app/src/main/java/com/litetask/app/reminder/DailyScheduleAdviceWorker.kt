package com.litetask.app.reminder

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.litetask.app.data.ai.BackgroundAdviceRunResult
import com.litetask.app.data.ai.DailyScheduleAdviceCoordinator
import com.litetask.app.data.local.PreferenceManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit

/**
 * 后台每日日程规划 WorkManager 执行器。
 * 具备联网约束、长耗时协程执行及失败退避重试能力，生成成功后按设置发送富文本通知。
 */
class DailyScheduleAdviceWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface WorkerEntryPoint {
        fun coordinator(): DailyScheduleAdviceCoordinator
        fun preferenceManager(): PreferenceManager
    }

    override suspend fun doWork(): Result {
        val entryPoint = EntryPointAccessors.fromApplication(
            applicationContext,
            WorkerEntryPoint::class.java
        )
        val preferenceManager = entryPoint.preferenceManager()
        val coordinator = entryPoint.coordinator()

        if (!preferenceManager.isDailyAdviceAutoEnabled()) {
            Log.d(TAG, "Daily background advice disabled, skipping worker")
            return Result.success()
        }

        return when (val outcome = coordinator.runBackgroundScheduledAnalysis()) {
            is BackgroundAdviceRunResult.Generated -> {
                val shouldNotify = preferenceManager.isDailyAdviceNotifyEnabled()
                if (shouldNotify) {
                    NotificationHelper.showDailyScheduleAdviceNotification(
                        context = applicationContext,
                        advice = outcome.advice
                    )
                }
                Log.i(TAG, "Background schedule advice generated successfully (notified=$shouldNotify)")
                Result.success()
            }

            is BackgroundAdviceRunResult.Skipped -> {
                Log.d(TAG, "Background schedule advice skipped: ${outcome.reason}")
                Result.success()
            }

            is BackgroundAdviceRunResult.Failed -> {
                Log.w(TAG, "Background schedule advice failed (attempt=$runAttemptCount): ${outcome.errorMessage}")
                if (outcome.retryable && runAttemptCount < MAX_RETRY_ATTEMPTS) {
                    Result.retry()
                } else {
                    Result.failure()
                }
            }
        }
    }

    companion object {
        private const val TAG = "DailyAdviceWorker"
        private const val UNIQUE_WORK_SCHEDULED = "litetask_daily_schedule_advice_scheduled"
        private const val MAX_RETRY_ATTEMPTS = 2

        fun enqueueScheduledWork(context: Context) {
            val builder = OneTimeWorkRequestBuilder<DailyScheduleAdviceWorker>()
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build()
                )
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                builder.setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            }

            WorkManager.getInstance(context).enqueueUniqueWork(
                UNIQUE_WORK_SCHEDULED,
                ExistingWorkPolicy.KEEP,
                builder.build()
            )
        }

        fun cancelScheduledWork(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_SCHEDULED)
        }
    }
}
