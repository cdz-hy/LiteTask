package com.litetask.app.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import dagger.hilt.android.EntryPointAccessors

/**
 * 每日定时后台日程规划广播接收器：
 * 1. 作为无精确闹钟权限时的降级触发入口，优先尝试拉起短时前台服务，受限时回落 WorkManager；
 * 2. 收到系统时间/时区变化或应用覆盖升级广播时，自动校准下一次触发时间。
 */
class DailyAdviceAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val appContext = context.applicationContext
        val entryPoint = runCatching {
            EntryPointAccessors.fromApplication(
                appContext,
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
                Log.i(TAG, "Daily schedule advice broadcast fired, rolling next alarm and starting executor")
                scheduler.syncSchedule(forceTomorrow = true, checkCatchUp = false)
                runCatching {
                    ContextCompat.startForegroundService(
                        appContext,
                        DailyScheduleAdviceService.createTriggerIntent(appContext, alreadyRolled = true)
                    )
                }.onFailure { error ->
                    Log.w(TAG, "Foreground service start restricted, falling back to WorkManager: ${error.message}")
                    DailyScheduleAdviceWorker.enqueueScheduledWork(appContext)
                }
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
