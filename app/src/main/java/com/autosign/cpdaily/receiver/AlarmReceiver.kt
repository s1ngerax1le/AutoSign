package com.autosign.cpdaily.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.autosign.cpdaily.service.SignForegroundService
import com.autosign.cpdaily.util.AlarmScheduler

class AlarmReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "s1nger_AlarmReceiver"
    }

    override fun onReceive(context: Context, intent: Intent?) {
        val pendingResult = goAsync()
        try {
            Log.d(TAG, "⏰ 定时打卡闹钟触发！注册次日闹钟并拉起前台调度服务...")
            AlarmScheduler.scheduleDailyAlarm(context)
            val serviceIntent = Intent(context, SignForegroundService::class.java)
            ContextCompat.startForegroundService(context, serviceIntent)
        } catch (e: Exception) {
            Log.e(TAG, "启动前台打卡服务异常: ${e.message}", e)
        } finally {
            pendingResult.finish()
        }
    }
}
