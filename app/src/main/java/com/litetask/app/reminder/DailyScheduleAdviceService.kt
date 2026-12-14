package com.litetask.app.reminder

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.litetask.app.data.ai.BackgroundAdviceRunResult
import com.litetask.app.data.ai.DailyScheduleAdviceCoordinator
import com.litetask.app.data.local.PreferenceManager
import com.litetask.app.util.AppLocaleManager
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * 每日定时后台日程规划短时前台服务（Android 14+ `shortService`）。
 *
 * 由 `AlarmManager.setAlarmClock` 直接以 `PendingIntent.getForegroundService` 唤醒：
 * - 在小米 HyperOS / MIUI 等国产 ROM 清后台场景下保持进程与网络活跃，防止被冻结；
 * - 严格控制在 155 秒内结束（远低于 Android 14 `shortService` 的 3 分钟上限），并覆写 `onTimeout` 兜底；
 * - 若当前断网或临时失败，自动无缝转交 WorkManager 联网后重试。
 */
class DailyScheduleAdviceService : Service() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface ServiceEntryPoint {
        fun coordinator(): DailyScheduleAdviceCoordinator
        fun preferenceManager(): PreferenceManager
        fun scheduler(): DailyAdviceScheduler
    }

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLocaleManager.wrapContext(newBase))
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 必须在进入服务后立即调用 startForeground，避免 Android 8+ 抛出超时异常
        promoteToForeground()

        val entryPoint = runCatching {
            EntryPointAccessors.fromApplication(applicationContext, ServiceEntryPoint::class.java)
        }.getOrNull()

        if (entryPoint == null) {
            finishAndStop()
            return START_NOT_STICKY
        }

        val preferenceManager = entryPoint.preferenceManager()
        val scheduler = entryPoint.scheduler()

        if (!preferenceManager.isDailyAdviceAutoEnabled()) {
            scheduler.cancelSchedule()
            finishAndStop()
            return START_NOT_STICKY
        }

        // 闹钟直达触发时立即滚动预约明天的闹钟，避免运行期间进程异常导致次日漏排
        val alreadyRolled = intent?.getBooleanExtra(EXTRA_ALREADY_ROLLED, false) == true
        if (intent?.action == ACTION_RUN_SCHEDULED_ADVICE && !alreadyRolled) {
            scheduler.syncSchedule(forceTomorrow = true, checkCatchUp = false)
        }

        if (activeJob?.isActive == true) {
            Log.d(TAG, "Scheduled advice service already running, ignoring duplicate start")
            return START_NOT_STICKY
        }

        // 若此刻断网，交由带 NetworkType.CONNECTED 约束的 WorkManager 等待联网后补跑
        if (!hasActiveNetwork()) {
            Log.i(TAG, "No active network at scheduled time, handing off to WorkManager")
            DailyScheduleAdviceWorker.enqueueScheduledWork(applicationContext)
            finishAndStop()
            return START_NOT_STICKY
        }

        acquireWakeLock()
        activeJob = serviceScope.launch {
            try {
                Log.i(TAG, "Starting scheduled background daily schedule analysis in shortService")
                when (val outcome = entryPoint.coordinator().runBackgroundScheduledAnalysis(timeoutMs = SHORT_SERVICE_AI_TIMEOUT_MS)) {
                    is BackgroundAdviceRunResult.Generated -> {
                        val shouldNotify = preferenceManager.isDailyAdviceNotifyEnabled()
                        if (shouldNotify) {
                            NotificationHelper.showDailyScheduleAdviceNotification(
                                context = applicationContext,
                                advice = outcome.advice
                            )
                        }
                        Log.i(TAG, "Scheduled advice generated via shortService (notified=$shouldNotify)")
                    }

                    is BackgroundAdviceRunResult.Skipped -> {
                        Log.d(TAG, "Scheduled advice skipped in shortService: ${outcome.reason}")
                    }

                    is BackgroundAdviceRunResult.Failed -> {
                        Log.w(TAG, "Scheduled advice failed in shortService: ${outcome.errorMessage}")
                        if (outcome.retryable) {
                            DailyScheduleAdviceWorker.enqueueScheduledWork(applicationContext)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Unexpected error in DailyScheduleAdviceService: ${e.message}", e)
            } finally {
                finishAndStop()
            }
        }

        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int) {
        Log.w(TAG, "shortService reached system timeout limit, stopping cleanly")
        activeJob?.cancel()
        finishAndStop()
    }

    override fun onDestroy() {
        activeJob?.cancel()
        releaseWakeLock()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground() {
        val notification = NotificationHelper.buildDailyAdviceProgressNotification(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NotificationHelper.DAILY_ADVICE_PROGRESS_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE
            )
        } else {
            startForeground(NotificationHelper.DAILY_ADVICE_PROGRESS_NOTIFICATION_ID, notification)
        }
    }

    private fun acquireWakeLock() {
        releaseWakeLock()
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                setReferenceCounted(false)
                acquire(WAKELOCK_TIMEOUT_MS)
            }
        }.onFailure { e ->
            Log.w(TAG, "Unable to acquire wake lock: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
        wakeLock = null
    }

    private fun finishAndStop() {
        releaseWakeLock()
        runCatching {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }

    private fun hasActiveNetwork(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val network = cm.activeNetwork ?: return false
        val capabilities = cm.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    companion object {
        private const val TAG = "DailyAdviceService"
        private const val WAKELOCK_TAG = "LiteTask:DailyAdviceWakeLock"
        private const val SHORT_SERVICE_AI_TIMEOUT_MS = 155_000L
        private const val WAKELOCK_TIMEOUT_MS = 165_000L
        const val ACTION_RUN_SCHEDULED_ADVICE = "com.litetask.app.action.RUN_SCHEDULED_DAILY_ADVICE"
        const val EXTRA_ALREADY_ROLLED = "extra_already_rolled"

        fun createTriggerIntent(context: Context, alreadyRolled: Boolean = false): Intent {
            return Intent(context, DailyScheduleAdviceService::class.java).apply {
                action = ACTION_RUN_SCHEDULED_ADVICE
                putExtra(EXTRA_ALREADY_ROLLED, alreadyRolled)
            }
        }
    }
}
