package com.litetask.app.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.litetask.app.MainActivity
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
 * - 具备精确闹钟权限时，使用最高优先级的 `AlarmManager.setAlarmClock` + `PendingIntent.getForegroundService`
 *   直接唤醒 `DailyScheduleAdviceService`（`shortService`），穿透国产 ROM（小米 HyperOS/MIUI 等）后台冻结与 Doze；
 * - 无精确闹钟权限时，优雅降级为 `setAndAllowWhileIdle` 广播 + `WorkManager` 执行。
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

        val fgsPendingIntent = createForegroundServicePendingIntent()
        val broadcastPendingIntent = createBroadcastPendingIntent()
        alarmManager.cancel(fgsPendingIntent)
        alarmManager.cancel(broadcastPendingIntent)

        try {
            if (canScheduleExactAlarms()) {
                val alarmClockInfo = AlarmManager.AlarmClockInfo(nextTriggerMillis, createShowIntent())
                alarmManager.setAlarmClock(alarmClockInfo, fgsPendingIntent)
                Log.i(TAG, "Scheduled daily advice AlarmClock -> shortService at $nextTriggerMillis")
            } else {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    nextTriggerMillis,
                    broadcastPendingIntent
                )
                Log.i(TAG, "Scheduled inexact daily advice alarm at $nextTriggerMillis")
            }
        } catch (e: SecurityException) {
            Log.w(TAG, "AlarmClock rejected by system, falling back to inexact allow-while-idle: ${e.message}")
            alarmManager.setAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP,
                nextTriggerMillis,
                broadcastPendingIntent
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to schedule daily advice alarm: ${e.message}", e)
        }

        return nextTriggerMillis
    }

    fun cancelSchedule() {
        runCatching { alarmManager.cancel(createForegroundServicePendingIntent()) }
        runCatching { alarmManager.cancel(createBroadcastPendingIntent()) }
        DailyScheduleAdviceWorker.cancelScheduledWork(context)
        Log.d(TAG, "Cancelled daily schedule advice alarms and pending work")
    }

    private fun createForegroundServicePendingIntent(): PendingIntent {
        val intent = DailyScheduleAdviceService.createTriggerIntent(context)
        return PendingIntent.getForegroundService(
            context,
            ALARM_FGS_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createBroadcastPendingIntent(): PendingIntent {
        val intent = Intent(context, DailyAdviceAlarmReceiver::class.java).apply {
            action = DailyAdviceAlarmReceiver.ACTION_DAILY_ADVICE_TRIGGER
        }
        return PendingIntent.getBroadcast(
            context,
            ALARM_BROADCAST_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun createShowIntent(): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(NotificationHelper.EXTRA_OPEN_SCHEDULE_ADVICE, true)
        }
        return PendingIntent.getActivity(
            context,
            ALARM_SHOW_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    companion object {
        private const val TAG = "DailyAdviceScheduler"
        private const val ALARM_BROADCAST_REQUEST_CODE = 91021
        private const val ALARM_FGS_REQUEST_CODE = 91022
        private const val ALARM_SHOW_REQUEST_CODE = 91023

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
