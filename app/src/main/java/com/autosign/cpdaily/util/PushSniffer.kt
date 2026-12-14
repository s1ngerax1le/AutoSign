package com.autosign.cpdaily.util

import android.content.Context
import android.util.Log
import com.autosign.cpdaily.service.SignAccessibilityService
import kotlinx.coroutines.*
import org.json.JSONObject

/**
 * 今日校园个推推送雷达嗅探器
 * 监控 /data/data/com.wisedu.cpdaily/databases/pushsdk.db
 * 毫秒级提取 06:30:00 服务端下发给今日校园的专属签到 linkUrl (含 signWid 与 signInstanceWid)
 */
object PushSniffer {
    private const val TAG = "PushSniffer"
    const val DEFAULT_BASE_SIGN_URL = "https://fdm.lzjtu.edu.cn/wec-counselor-sign-apps/stu/mobile/index.html"

    /**
     * 单次极速提取最新推送中的签到 URL
     * @param minTimestampMs 最早有效时间戳。正式冲榜时设为当天发车前 60 秒，防止误取往期旧链接；演练模式下为 0L 允许提取最新可用链接。
     * @param isSimulation 是否为演练/测试模式
     */
    fun extractLatestSignUrl(
        context: Context? = null,
        minTimestampMs: Long = 0L,
        isSimulation: Boolean = false
    ): String? {
        val sqliteBin = if (java.io.File("/system/bin/sqlite3").exists()) "/system/bin/sqlite3" else "sqlite3"

        // 单次合并查询 pushsdk.db (个推长连接库) 与 cache (应用消息缓存库)，配合常驻 su 管道实现 <15ms 轮询
        try {
            val combinedCmd = "$sqliteBin /data/data/com.wisedu.cpdaily/databases/pushsdk.db \"SELECT 'P|' || createtime || '|' || CAST(msgextra AS TEXT) FROM message ORDER BY id DESC LIMIT 3;\" 2>/dev/null; " +
                "$sqliteBin /data/data/com.wisedu.cpdaily/databases/cache \"SELECT 'C|' || time || '|' || value FROM cache WHERE key = 'app_message' ORDER BY _id DESC LIMIT 3;\" 2>/dev/null"
            val result = RootUtil.execCommandWithOutput(combinedCmd)
            if (result.isNotBlank()) {
                val lines = result.trim().split("\n")
                val pushLines = StringBuilder()
                val cacheLines = StringBuilder()
                for (rawLine in lines) {
                    val trimmed = rawLine.trim()
                    if (trimmed.startsWith("P|")) {
                        pushLines.append(trimmed.removePrefix("P|")).append("\n")
                    } else if (trimmed.startsWith("C|")) {
                        cacheLines.append(trimmed.removePrefix("C|")).append("\n")
                    }
                }
                val pushUrl = parsePushsdkOutput(pushLines.toString(), minTimestampMs, isSimulation)
                if (!pushUrl.isNullOrBlank()) {
                    context?.let { PrefsUtil.saveLastSignUrl(it, pushUrl) }
                    return pushUrl
                }
                val cacheUrl = parseCacheOutput(cacheLines.toString(), minTimestampMs, isSimulation)
                if (!cacheUrl.isNullOrBlank()) {
                    context?.let { PrefsUtil.saveLastSignUrl(it, cacheUrl) }
                    return cacheUrl
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "合并查询 pushsdk/cache 异常: ${e.message}")
        }

        // 通道 3: 若为演练模式且数据库暂时没读到，兜底使用上次持久化成功的链接
        if (isSimulation && context != null) {
            val cachedUrl = PrefsUtil.getLastSignUrl(context)
            if (!cachedUrl.isNullOrBlank()) {
                Log.d(TAG, "演练模式使用持久化缓存链接: $cachedUrl")
                SignAccessibilityService.log("⚡ [演练模式] 使用持久化历史有效 URL 直达: $cachedUrl")
                return cachedUrl
            }
        }

        return null
    }

    private val SIGN_URL_REGEX = Regex("""https?://[^\s"'\\}]+(?:wec-counselor-sign-apps|signInstanceWid|signWid|signBody)[^\s"'\\}]+""")

    private fun parsePushsdkOutput(output: String?, minTimestampMs: Long, isSimulation: Boolean): String? {
        if (output.isNullOrBlank()) return null
        val lines = output.trim().split("\n")
        for (line in lines) {
            val parts = line.trim().split("|", limit = 2)
            if (parts.size < 2) continue

            val createTime = parts[0].toLongOrNull() ?: 0L
            if (!isSimulation && minTimestampMs > 0L && createTime > 0L) {
                if (createTime < minTimestampMs) {
                    continue // 历史旧推送，跳过
                }
            }

            val payload = parts[1].trim()
            val match = SIGN_URL_REGEX.find(payload)
            if (match != null) {
                val url = match.value.trimEnd('"', '\'', '}', '\\', ';')
                Log.d(TAG, "🎯 [PushSDK] 正则秒级提取签到 URL: $url (时间戳: $createTime)")
                SignAccessibilityService.log("🎯 [推送雷达] 毫秒级捕获签到 URL: $url")
                return url
            }
        }
        return null
    }

    private fun parseCacheOutput(output: String?, minTimestampMs: Long, isSimulation: Boolean): String? {
        if (output.isNullOrBlank()) return null
        val lines = output.trim().split("\n")
        for (line in lines) {
            val parts = line.trim().split("|", limit = 2)
            if (parts.size < 2) continue

            val time = parts[0].toLongOrNull() ?: 0L
            if (!isSimulation && minTimestampMs > 0L && time > 0L) {
                if (time < minTimestampMs) {
                    continue
                }
            }

            val payload = parts[1].trim()
            val match = SIGN_URL_REGEX.find(payload)
            if (match != null) {
                val url = match.value.trimEnd('"', '\'', '}', '\\', ';')
                Log.d(TAG, "🎯 [Cache] 正则秒级提取签到 URL: $url (时间戳: $time)")
                SignAccessibilityService.log("🎯 [消息缓存] 毫秒级捕获签到 URL: $url")
                return url
            }
        }
        return null
    }

    /**
     * 高频毫秒级轮询监听器
     */
    suspend fun pollSignUrl(
        context: Context? = null,
        timeoutMs: Long = 12000L,
        intervalMs: Long = 60L,
        minTimestampMs: Long = 0L,
        isSimulation: Boolean = false
    ): String? = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        SignAccessibilityService.log("📡 [推送雷达] 启动毫秒级嗅探 (轮询间隔 ${intervalMs}ms, 超时 ${timeoutMs}ms)...")

        while (isActive && System.currentTimeMillis() - startTime < timeoutMs) {
            val url = extractLatestSignUrl(context, minTimestampMs, isSimulation)
            if (!url.isNullOrBlank()) {
                val elapsed = System.currentTimeMillis() - startTime
                SignAccessibilityService.log("⚡ [推送雷达命中] 耗时 ${elapsed}ms 捕获签到直达链接！")
                return@withContext url
            }
            delay(intervalMs)
        }
        Log.w(TAG, "推送雷达嗅探超时 (${timeoutMs}ms)")
        null
    }
}
