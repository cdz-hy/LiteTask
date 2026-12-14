package com.litetask.app.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.litetask.app.data.local.PreferenceManager
import com.litetask.app.util.DailyAdviceScheduleSupport
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 每日定时后台日程规划调度器：
 * 使用 AlarmManager 滚动预约每日触发时间（不使用 setAlarmClock，避免状态栏常驻闹钟图标），
 * 到点后由广播接收器秒级交棒给 WorkManager 执行长耗时 AI 分析与通知推送。
 */
@Singleton
class DailyAdviceScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val preferenceManager: PreferenceManager
) {
    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface SchedulerEntryPoint {
        fun dailyAdviceScheduler(): DailyAdviceScheduler
        fun preferenceManager(): PreferenceManager
    }

    private val alarmManager: AlarmManager by lazy {
        context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    }

    fun canScheduleExactAlarms(): Boolean {
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.S || alarmManager.canScheduleExactAlarms()
    }

    fun getNextScheduledTriggerMillis(nowMillis: Long = System.currentTimeMillis()): Long? {
        if (!preferenceManager.isDailyAdviceAutoEnabled()) return null
        return DailyAdviceScheduleSupport.computeNextTriggerMillis(
            nowMillis = nowMillis,
            hour = preferenceManager.getDailyAdviceScheduleHour(),
            minute = preferenceManager.getDailyAdviceScheduleMinute()
        )
    }

    /**
     * 按当前设置同步定时闹钟：开启则注册下一次触发时间，关闭则取消闹钟与待跑任务。
     *
     * @param forceTomorrow 闹钟刚触发时传 true，避免同分钟重复触发，直接预约次日
     * @param checkCatchUp 开机 / 冷启动 / 时区恢复时传 true，若错过今日时间且在补跑窗口内则自动补跑一次
     */
    fun syncSchedule(
        forceTomorrow: Boolean = false,
        checkCatchUp: Boolean = false
    ): Long? {
        if (!preferenceManager.isDailyAdviceAutoEnabled()) {
            cancelSchedule()
            return null
        }

        val now = System.currentTimeMillis()
        val hour = preferenceManager.getDailyAdviceScheduleHour()
        val minute = preferenceManager.getDailyAdviceScheduleMinute()

        if (checkCatchUp && DailyAdviceScheduleSupport.shouldCatchUpMissedToday(
                nowMillis = now,
                hour = hour,
                minute = minute,
                lastScheduledRunDate = preferenceManager.getDailyAdviceLastRunDate()
            )
        ) {
            Log.i(TAG, "Missed today's daily schedule advice slot within catch-up window, enqueuing worker")
            DailyScheduleAdviceWorker.enqueueScheduledWork(context)
        }

        val nextTriggerMillis = DailyAdviceScheduleSupport.computeNextTriggerMillis(
            nowMillis = now,
            hour = hour,
            minute = minute,
            forceTomorrow = forceTomorrow
        )
        val pendingIntent = createAlarmPendingIntent()
        alarmManager.cancel(pendingIntent)

        try {
            if (canScheduleExactAlarms()) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    nextTriggerMillis,
                    pendingIntent
                )
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    nextTriggerMillis,
                    pendingIntent
                )
            }
            Log.i(TAG, "Scheduled daily schedule advice alarm at $nextTriggerMillis (exact=${canScheduleExactAlarms()})")
        } catch (e: SecurityException) {
            Log.w(TAG, "Exact alarm rejected by system, falling back to inexact allow-while-idle: ${e.message}")
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                nextTriggerMillis,
                pendingIntent
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to schedule daily advice alarm: ${e.message}", e)
        }

        return nextTriggerMillis
    }

    fun cancelSchedule() {
        runCatching { alarmManager.cancel(createAlarmPendingIntent()) }
        DailyScheduleAdviceWorker.cancelScheduledWork(context)
        Log.d(TAG, "Cancelled daily schedule advice alarm and pending work")
    }

    private fun createAlarmPendingIntent(): PendingIntent {
        val intent = Intent(context, DailyAdviceAlarmReceiver::class.java).apply {
            action = DailyAdviceAlarmReceiver.ACTION_DAILY_ADVICE_TRIGGER
        }
        return PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        private const val TAG = "DailyAdviceScheduler"
        private const val ALARM_REQUEST_CODE = 91021

        fun syncFromContext(
            context: Context,
            forceTomorrow: Boolean = false,
            checkCatchUp: Boolean = false
        ) {
            runCatching {
                val entryPoint = EntryPointAccessors.fromApplication(
                    context.applicationContext,
                    SchedulerEntryPoint::class.java
                )
                entryPoint.dailyAdviceScheduler().syncSchedule(
                    forceTomorrow = forceTomorrow,
                    checkCatchUp = checkCatchUp
                )
            }.onFailure { e ->
                Log.e(TAG, "Failed to sync daily advice schedule from context: ${e.message}", e)
            }
        }
    }
}
