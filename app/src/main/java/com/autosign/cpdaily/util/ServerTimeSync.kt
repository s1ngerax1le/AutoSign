package com.autosign.cpdaily.util

import android.util.Log
import com.autosign.cpdaily.service.SignAccessibilityService
import java.net.HttpURLConnection
import java.net.URL

/**
 * 校园服务端毫秒级时钟校准器
 * 通过 HEAD 请求目标教务/签到域名 HTTP Date 响应头，修正本地时钟与服务端时钟的毫秒偏差
 */
object ServerTimeSync {
    private const val TAG = "ServerTimeSync"
    private const val TARGET_URL = "https://fdm.lzjtu.edu.cn/wec-counselor-sign-apps/stu/mobile/index.html"

    @Volatile
    var serverOffsetMs: Long = 0L
        private set

    fun currentServerTimeMs(): Long = System.currentTimeMillis() + serverOffsetMs

    fun syncOffset(): Long {
        var bestRtt = Long.MAX_VALUE
        var bestOffset = 0L
        var sampled = false

        for (i in 1..3) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL(TARGET_URL)
                val t0 = System.currentTimeMillis()
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "HEAD"
                    instanceFollowRedirects = false
                    connectTimeout = 1500
                    readTimeout = 1500
                    useCaches = false
                }
                conn.connect()
                val serverDate = conn.date
                val t1 = System.currentTimeMillis()
                val rtt = (t1 - t0).coerceAtLeast(0L)

                if (serverDate > 0L) {
                    val estimatedOffset = serverDate + (rtt / 2L) - t1
                    if (rtt < bestRtt) {
                        bestRtt = rtt
                        bestOffset = estimatedOffset
                        sampled = true
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "HEAD sync attempt $i failed: ${e.message}")
            } finally {
                try {
                    conn?.disconnect()
                } catch (_: Exception) {}
            }
        }

        if (sampled) {
            val clamped = bestOffset.coerceIn(-5000L, 5000L)
            serverOffsetMs = clamped
            SignAccessibilityService.log("📡 [服务器对时] 校准偏移: ${clamped}ms, RTT: ${bestRtt}ms")
            return clamped
        } else {
            SignAccessibilityService.log("⚠️ [服务器对时] 获取校方时钟失败，沿用本地时钟 (偏移 0ms)")
            return serverOffsetMs
        }
    }
}
