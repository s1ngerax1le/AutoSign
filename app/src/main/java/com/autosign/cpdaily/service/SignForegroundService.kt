package com.autosign.cpdaily.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.autosign.cpdaily.util.AdbUtil
import com.autosign.cpdaily.util.AlarmScheduler
import com.autosign.cpdaily.util.NonRootUtil
import com.autosign.cpdaily.util.PrefsUtil
import com.autosign.cpdaily.util.RootUtil
import com.autosign.cpdaily.util.ScreenRecorder
import com.autosign.cpdaily.util.SprintSignEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 前台打卡调度保活服务 (SignForegroundService)
 * 托管由 AlarmReceiver 触发的定时任务与录屏生命周期，防止 HyperOS/MIUI 休眠机制在 06:29~06:30 挂起后台进程。
 */
class SignForegroundService : Service() {

    companion object {
        private const val TAG = "s1nger_FgService"
        private const val CHANNEL_ID = "s1nger_runner"
        private const val CHANNEL_NAME = "s1nger 自动化调度服务"
        private const val NOTIFY_ID = 3001
    }

    private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundNotification()
        acquireWakeLock()

        serviceScope.launch {
            try {
                val mode = PrefsUtil.getWorkMode(applicationContext)
                val pin = PrefsUtil.getPin(applicationContext)
                val recordEnabled = PrefsUtil.isRecordScreenEnabled(applicationContext)

                if (recordEnabled) {
                    ScreenRecorder.startRecording(applicationContext)
                }

                if (mode.isSprint) {
                    val sprintOk = SprintSignEngine.executeSprint(
                        context = applicationContext,
                        isSimulation = false,
                        manageRecording = false
                    )
                    if (!sprintOk) {
                        Log.w(TAG, "极速冲榜未完成，启动单次普通模式兜底流水线...")
                        SignAccessibilityService.log("🛡️ [自动降级兜底] 极速模式未直接命中，杀后台冷启动普通流水线完成打卡...")
                        RootUtil.forceStopCpdaily()
                        delay(800)
                        RootUtil.launchCpdaily(applicationContext)
                        delay(1500)
                        SignAccessibilityService.executeSignPipelineSuspend(applicationContext, manageRecording = false)
                    }
                } else if (mode.isRoot) {
                    RootUtil.wakeAndUnlock(applicationContext, pin)
                    delay(1000)
                    RootUtil.launchCpdaily(applicationContext)
                    delay(500)
                    SignAccessibilityService.executeSignPipelineSuspend(applicationContext, manageRecording = false)
                } else if (mode.isSkz) {
                    AdbUtil.wakeAndUnlock(applicationContext, pin)
                    delay(1000)
                    AdbUtil.launchCpdaily(applicationContext)
                    delay(500)
                    SignAccessibilityService.executeSignPipelineSuspend(applicationContext, manageRecording = false)
                } else {
                    val a11yService = SignAccessibilityService.instance
                    if (a11yService != null) {
                        NonRootUtil.wakeAndUnlockWithAccessibility(applicationContext, a11yService, pin)
                    } else {
                        RootUtil.wakeAndUnlock(applicationContext, pin)
                    }
                    delay(1000)
                    RootUtil.launchCpdaily(applicationContext)
                    delay(500)
                    SignAccessibilityService.executeSignPipelineSuspend(applicationContext, manageRecording = false)
                }

                AlarmScheduler.scheduleDailyAlarm(applicationContext)
            } catch (e: Exception) {
                Log.e(TAG, "Foreground scheduled sign error: ${e.message}", e)
                SignAccessibilityService.log("❌ 定时打卡服务异常: ${e.message}")
            } finally {
                if (PrefsUtil.isRecordScreenEnabled(applicationContext)) {
                    ScreenRecorder.stopRecording(applicationContext)
                }
                releaseWakeLock()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf(startId)
            }
        }

        return START_NOT_STICKY
    }

    private fun startForegroundNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                CHANNEL_NAME,
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保障每日定时打卡与录屏过程中系统不冻结后台"
            }
            nm.createNotificationChannel(channel)
        }

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
            .setContentTitle("s1ngerAutoSign 正在执行打卡")
            .setContentText("自动化唤醒、预热与签到流程运行中...")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        startForeground(NOTIFY_ID, notification)
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "AutoSign:ForegroundWakeLock"
            ).apply {
                acquire(5 * 60 * 1000L)
            }
        } catch (e: Exception) {
            Log.w(TAG, "acquireWakeLock warning: ${e.message}")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {}
        wakeLock = null
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseWakeLock()
        serviceScope.cancel()
    }
}
