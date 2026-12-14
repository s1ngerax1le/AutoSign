package com.autosign.cpdaily.util

import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.util.Log
import android.widget.Toast
import androidx.core.content.FileProvider
import com.autosign.cpdaily.service.SignAccessibilityService
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 自动打卡高清录屏引擎 (ScreenRecorder)
 * 支持 Root 与 Shizuku (SKZ) 双权限调用 /system/bin/screenrecord
 */
object ScreenRecorder {
    private const val TAG = "ScreenRecorder"
    private const val MAX_SAVED_VIDEOS = 10
    private val RECORD_DIR = File(Environment.getExternalStorageDirectory(), "Movies/AutoSign")
    private val fileDateFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault())

    private var currentRecordingFile: File? = null

    @Volatile
    var isRecording: Boolean = false
        private set

    private fun execRecorderShell(context: Context, cmd: String): String {
        val mode = PrefsUtil.getWorkMode(context)
        return if (mode.isSkz && AdbUtil.isShizukuPermissionGranted()) {
            AdbUtil.execCommand(cmd)
        } else {
            RootUtil.execCommand(cmd, context)
        }
    }

    /**
     * 启动后台高清录屏 (720x1560, 2.5Mbps 轻量化低负载, 限制最长 3 分钟防死锁)
     */
    @Synchronized
    fun startRecording(context: Context): Boolean {
        if (isRecording) {
            Log.w(TAG, "Screen recording is already running.")
            return true
        }

        try {
            execRecorderShell(context, "mkdir -p ${RECORD_DIR.absolutePath}")
            cleanOldRecordings(context)

            val fileName = "sign_${fileDateFormat.format(Date())}.mp4"
            val targetFile = File(RECORD_DIR, fileName)
            currentRecordingFile = targetFile

            SignAccessibilityService.log("🎥 [自动录屏] 启动后台高清录制 -> Movies/AutoSign/$fileName")

            // 重定向 stdin/stdout/stderr，防止常驻 su 管道等待子进程输出阻塞
            val cmd = "nohup screenrecord --size 720x1560 --bit-rate 2500000 --time-limit 180 ${targetFile.absolutePath} </dev/null >/dev/null 2>&1 &"
            execRecorderShell(context, cmd)

            isRecording = true
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start screenrecord: ${e.message}", e)
            SignAccessibilityService.log("⚠️ 自动录屏启动失败: ${e.message}")
            isRecording = false
            return false
        }
    }

    /**
     * 停止后台录屏并优雅封装 MP4 容器
     */
    @Synchronized
    fun stopRecording(context: Context): File? {
        if (!isRecording && currentRecordingFile == null) return null

        try {
            SignAccessibilityService.log("⏹️ [自动录屏] 正在停止录屏并封装 MP4 视频...")
            execRecorderShell(context, "kill -2 \$(pidof screenrecord) 2>/dev/null || pkill -2 -f screenrecord 2>/dev/null")

            Thread.sleep(1000)

            val recordedFile = currentRecordingFile
            if (recordedFile != null) {
                var sizeBytes = if (recordedFile.exists()) recordedFile.length() else 0L
                if (sizeBytes <= 0L) {
                    val statOut = execRecorderShell(context, "stat -c %s ${recordedFile.absolutePath} 2>/dev/null").trim()
                    sizeBytes = statOut.toLongOrNull() ?: 0L
                }

                if (sizeBytes > 1024L) {
                    MediaScannerConnection.scanFile(
                        context,
                        arrayOf(recordedFile.absolutePath),
                        arrayOf("video/mp4"),
                        null
                    )
                    SignAccessibilityService.log("🎬 [录屏已保存] 文件大小: ${sizeBytes / 1024} KB (${recordedFile.name})")
                    return recordedFile
                } else {
                    SignAccessibilityService.log("⚠️ 录屏文件过小或未成功生成 (${sizeBytes}B)")
                    execRecorderShell(context, "rm -f ${recordedFile.absolutePath} 2>/dev/null")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to stop screenrecord: ${e.message}", e)
        } finally {
            isRecording = false
        }
        return currentRecordingFile
    }

    fun getLatestRecording(): File? {
        if (!RECORD_DIR.exists()) return null
        return RECORD_DIR.listFiles { file -> file.isFile && file.name.endsWith(".mp4") && file.length() > 0L }
            ?.maxByOrNull { it.lastModified() }
    }

    fun getAllRecordings(): List<File> {
        if (!RECORD_DIR.exists()) return emptyList()
        return RECORD_DIR.listFiles { file -> file.isFile && file.name.endsWith(".mp4") && file.length() > 0L }
            ?.sortedByDescending { it.lastModified() }
            ?: emptyList()
    }

    fun openLatestRecording(context: Context) {
        val latest = getLatestRecording()
        if (latest == null || !latest.exists() || latest.length() == 0L) {
            Toast.makeText(context, "暂无录屏文件，打卡任务启动后将自动生成", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            val uri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                latest
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "video/mp4")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(intent)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot open video: ${e.message}", e)
            Toast.makeText(context, "无法启动播放器: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    fun shareLatestRecording(context: Context) {
        val latest = getLatestRecording()
        if (latest == null || !latest.exists() || latest.length() == 0L) {
            Toast.makeText(context, "暂无录屏文件", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            val uri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                latest
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "video/mp4"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            val chooser = Intent.createChooser(intent, "分享打卡录屏视频").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            context.startActivity(chooser)
        } catch (e: Exception) {
            Log.e(TAG, "Cannot share video: ${e.message}", e)
            Toast.makeText(context, "分享失败: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 清理 0 字节损坏录像并仅保留最新的 10 份
     */
    private fun cleanOldRecordings(context: Context) {
        try {
            val dir = RECORD_DIR.absolutePath
            val trimFrom = MAX_SAVED_VIDEOS
            execRecorderShell(
                context,
                "find $dir -maxdepth 1 -name '*.mp4' -size 0c -delete 2>/dev/null; " +
                    "ls -t $dir/*.mp4 2>/dev/null | tail -n +$trimFrom | xargs -r rm -f"
            )
        } catch (e: Exception) {
            Log.w(TAG, "cleanOldRecordings shell warning: ${e.message}")
        }
        try {
            val files = RECORD_DIR.listFiles { file -> file.isFile && file.name.endsWith(".mp4") }
                ?.sortedByDescending { it.lastModified() } ?: return
            for (f in files) {
                if (f.length() == 0L) f.delete()
            }
            val validFiles = files.filter { it.exists() && it.length() > 0L }
            if (validFiles.size >= MAX_SAVED_VIDEOS) {
                for (i in MAX_SAVED_VIDEOS - 1 until validFiles.size) {
                    validFiles[i].delete()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "cleanOldRecordings error: ${e.message}")
        }
    }
}
