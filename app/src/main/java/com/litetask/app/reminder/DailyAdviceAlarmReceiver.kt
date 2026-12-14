package com.litetask.app.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import dagger.hilt.android.EntryPointAccessors

/**
 * 每日定时后台日程规划广播接收器：
 * 1. 收到每日定时闹钟时，立即滚动预约明日闹钟并交由 WorkManager 异步执行 AI 规划；
 * 2. 收到系统时间/时区变化或应用覆盖升级广播时，自动校准下一次触发时间。
 */
class DailyAdviceAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val entryPoint = runCatching {
            EntryPointAccessors.fromApplication(
                context.applicationContext,
                DailyAdviceScheduler.SchedulerEntryPoint::class.java
            )
        }.getOrNull() ?: return

        val preferenceManager = entryPoint.preferenceManager()
        val scheduler = entryPoint.dailyAdviceScheduler()

        when (action) {
            ACTION_DAILY_ADVICE_TRIGGER -> {
                if (!preferenceManager.isDailyAdviceAutoEnabled()) {
                    scheduler.cancelSchedule()
                    return
                }
                Log.i(TAG, "Daily schedule advice alarm fired, rolling next alarm and enqueuing worker")
                scheduler.syncSchedule(forceTomorrow = true, checkCatchUp = false)
                DailyScheduleAdviceWorker.enqueueScheduledWork(context.applicationContext)
            }

            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                Log.d(TAG, "System time/package event ($action), re-syncing daily advice alarm")
                scheduler.syncSchedule(forceTomorrow = false, checkCatchUp = true)
            }
        }
    }

    companion object {
        private const val TAG = "DailyAdviceReceiver"
        const val ACTION_DAILY_ADVICE_TRIGGER = "com.litetask.app.action.DAILY_SCHEDULE_ADVICE_TRIGGER"
    }
}
