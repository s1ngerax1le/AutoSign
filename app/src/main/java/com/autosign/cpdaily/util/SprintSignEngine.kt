package com.autosign.cpdaily.util

import android.content.Context
import android.content.res.Resources
import android.graphics.Rect
import android.os.Build
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import com.autosign.cpdaily.service.SignAccessibilityService
import kotlinx.coroutines.*
import java.util.Calendar

/**
 * 极速冲榜核心引擎 V2 (SprintSignEngine)
 * 专为争夺今日校园排行榜第 1 名打造！
 *
 * V2 架构核心提速与避坑机制：
 * 1. T-25s 前置热身：常驻 Root Shell 管道预热 + PIN 解锁 + GPS/Fused 定位锁定 + 相机 HAL 预热 + 校园服务端对时。
 * 2. WebView 预驻留：提前打开 stu/mobile/index.html 并预热 IAP 单点登录态，甚至提前点入今日详情页就位。
 * 3. 06:30:00.020 准点双通道竞速：活跃 WebView 刷新/直入 + 40ms 合并式 PushSniffer 雷达并行抓链，淘汰 6 秒个推冷等。
 * 4. 相机状态机防误触：解除无障碍包名限制后精准识别相机与预览态，取消音量键快门，一旦回到详情页立即熔断确认循环，杜绝误点“为何不能签到？”。
 */
object SprintSignEngine {
    private const val TAG = "SprintSignEngine"

    private fun getRealDisplaySize(context: Context): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val bounds = wm?.maximumWindowMetrics?.bounds
            if (bounds != null && bounds.width() > 0 && bounds.height() > 0) {
                Pair(bounds.width(), bounds.height())
            } else {
                val dm = Resources.getSystem().displayMetrics
                Pair(dm.widthPixels, dm.heightPixels)
            }
        } else {
            val dm = DisplayMetrics()
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            @Suppress("DEPRECATION")
            wm?.defaultDisplay?.getRealMetrics(dm)
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    /**
     * 超短脉冲物理触控 (优先走无障碍 25ms 手势直注，降级走常驻 su 管道)
     */
    private suspend fun fastTap(x: Int, y: Int, durationMs: Long = 25L): Boolean {
        val service = SignAccessibilityService.instance
        if (service != null) {
            val ok = NonRootUtil.dispatchClickAsync(service, x.toFloat(), y.toFloat(), durationMs = durationMs)
            if (ok) return true
        }
        RootUtil.tap(x, y)
        return true
    }

    private fun findWebViewNode(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (root == null) return null
        if (root.className?.toString()?.contains("WebView", ignoreCase = true) == true) {
            return root
        }
        for (i in 0 until root.childCount) {
            val found = findWebViewNode(root.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private suspend fun getHydratedRoot(): AccessibilityNodeInfo? {
        val root = SignAccessibilityService.safeRootInActiveWindow()
        if (root != null && root.packageName == "com.wisedu.cpdaily") {
            val webView = findWebViewNode(root)
            if (webView != null && webView.childCount == 0) {
                withContext(Dispatchers.Main.immediate) {
                    webView.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                    webView.performAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
                }
                delay(80)
                return SignAccessibilityService.safeRootInActiveWindow() ?: root
            }
        }
        return root
    }

    private fun hasVisibleText(root: AccessibilityNodeInfo?, text: String): Boolean {
        if (root == null) return false
        if (root.findAccessibilityNodeInfosByText(text).any { it.isVisibleToUser }) return true
        return findFirstNodeByKeywords(root, listOf(text)) != null
    }

    private fun hasAnyVisibleText(root: AccessibilityNodeInfo?, texts: List<String>): Boolean {
        if (root == null) return false
        return texts.any { hasVisibleText(root, it) }
    }

    private fun findFirstNodeByKeywords(root: AccessibilityNodeInfo?, keywords: List<String>): AccessibilityNodeInfo? {
        if (root == null) return null
        val text = root.text?.toString() ?: ""
        val desc = root.contentDescription?.toString() ?: ""
        val viewId = root.viewIdResourceName ?: ""
        if (root.isVisibleToUser) {
            for (kw in keywords) {
                if (text.contains(kw, ignoreCase = true) ||
                    desc.contains(kw, ignoreCase = true) ||
                    viewId.contains(kw, ignoreCase = true)
                ) {
                    return root
                }
            }
        }
        for (i in 0 until root.childCount) {
            val child = root.getChild(i) ?: continue
            val found = findFirstNodeByKeywords(child, keywords)
            if (found != null) return found
        }
        return null
    }

    private fun isOnSignDetailPage(root: AccessibilityNodeInfo?): Boolean {
        if (root == null || root.packageName != "com.wisedu.cpdaily") return false
        if (hasAnyVisibleText(root, listOf("很遗憾", "页面找不到"))) return false
        val hasBrowseBar = root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/browse_title_bar").isNotEmpty()
        val hasDetailTitle = root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/tv_title").any {
            val t = it.text?.toString() ?: ""
            (t.contains("学生") || t.contains("每日签到") || t.contains("打卡")) && !t.contains("签到任务")
        }
        val hasDetailMarkers = hasAnyVisibleText(
            root,
            listOf("本专科学生每日签到打卡", "拍照签到", "定位中", "非签到时间", "已签到", "签到信息", "动态防伪条", "签到成功", "为何不能签到")
        )
        return hasDetailMarkers || (hasBrowseBar && hasDetailTitle)
    }

    private fun isOnSignListPage(root: AccessibilityNodeInfo?): Boolean {
        if (root == null || root.packageName != "com.wisedu.cpdaily") return false
        val hasListTitle = root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/tv_title").any {
            it.text?.toString()?.contains("签到任务") == true
        }
        val hasTabs = hasAnyVisibleText(root, listOf("历史签到任务", "签到统计"))
        return (hasListTitle || hasTabs) && !isOnSignDetailPage(root)
    }

    private fun isOnProblemPage(root: AccessibilityNodeInfo?): Boolean {
        if (root == null || root.packageName != "com.wisedu.cpdaily") return false
        val titleProblem = root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/tv_title").any {
            it.text?.toString()?.contains("有问题") == true
        }
        return titleProblem || hasAnyVisibleText(root, listOf("签到遇到问题", "为什么会定位不准"))
    }

    private fun isThemeDialogPresent(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        return hasAnyVisibleText(root, listOf("去拍照", "拍照主题"))
    }

    private fun isInCameraScreen(root: AccessibilityNodeInfo?): Boolean {
        if (root == null) return false
        val pkg = root.packageName?.toString() ?: ""
        if (pkg.contains("camera", ignoreCase = true)) return true

        if (pkg == "com.wisedu.cpdaily") {
            if (root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/browse_title_bar").isNotEmpty() ||
                root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/common_tab_layout").isNotEmpty() ||
                findWebViewNode(root) != null ||
                isOnSignDetailPage(root) ||
                isOnSignListPage(root) ||
                isOnProblemPage(root) ||
                isThemeDialogPresent(root) ||
                hasAnyVisibleText(root, listOf("很遗憾", "页面找不到", "智能客服"))
            ) {
                return false
            }

            if (SignAccessibilityService.lastWindowPackage == pkg) {
                val cls = SignAccessibilityService.lastWindowClass
                if (cls.contains("camera", ignoreCase = true) ||
                    cls.contains("picture", ignoreCase = true) ||
                    cls.contains("capture", ignoreCase = true)
                ) {
                    return true
                }
            }
            return true
        }
        return false
    }

    /**
     * 执行极速冲榜 V2 全流程
     * @param isSimulation 是否为平时演练（不等待 06:30）
     * @param manageRecording 是否由本方法负责启停录屏（由 ForegroundService 调用时传 false 避免与兜底录屏冲突）
     */
    suspend fun executeSprint(
        context: Context,
        isSimulation: Boolean = false,
        manageRecording: Boolean = true
    ): Boolean = withContext(Dispatchers.IO) {
        val (width, height) = getRealDisplaySize(context)
        val tagPrefix = if (isSimulation) "⚡ [极速演练]" else "👑 [极速冲榜 V2]"
        SignAccessibilityService.log("$tagPrefix 引擎启动！屏幕物理标定: ${width}x${height}")

        val pin = PrefsUtil.getPin(context)
        val sprintStartTime = System.currentTimeMillis()

        try {
            SignAccessibilityService.isTaskRunning = true

            // 默认由 ForegroundService 统一控制录屏生命周期；若直接演练，则本地管理
            if (manageRecording && PrefsUtil.isRecordScreenEnabled(context)) {
                ScreenRecorder.startRecording(context)
            }

            // ==========================================
            // 阶段 1: 常驻 su 预热 + 解锁 + GPS/相机 HAL/服务器对时并行预热
            // ==========================================
            RootUtil.warmupShell()

            if (!isSimulation) {
                SignAccessibilityService.log("🔓 [阶段 1/5] 硬件开屏与 PIN 极速解锁...")
                RootUtil.wakeAndUnlock(context, pin)
            }

            val timeSyncJob = async { ServerTimeSync.syncOffset() }
            GpsPrewarmer.startPrewarm(context)

            SignAccessibilityService.log("📷 [阶段 1/5] 预热相机 HAL 与今日校园主进程...")
            RootUtil.prewarmCameraHal(context)
            delay(700)
            RootUtil.launchCpdaily(context)
            delay(1000)

            // 激活无障碍服务
            if (SignAccessibilityService.instance == null) {
                SignAccessibilityService.log("⚠️ 激活无障碍辅助驱动...")
                RootUtil.enableAccessibilityService()
                val a11yStart = System.currentTimeMillis()
                while (SignAccessibilityService.instance == null && System.currentTimeMillis() - a11yStart < 1500L) {
                    delay(100)
                }
            }

            // ==========================================
            // 阶段 2: 提前打开签到微应用预驻留，完成 IAP 单点登录态与 WebView 初始化
            // ==========================================
            SignAccessibilityService.log("🔥 [阶段 2/5] 预驻留签到微应用容器，提前完成 IAP 登录鉴权与 WebView 暖机...")
            var warmedDetailEarly = false
            if (!isSimulation) {
                RootUtil.launchBrowsePage(PushSniffer.DEFAULT_BASE_SIGN_URL)
                val listReady = waitForSignListOrDetailReady(timeoutMs = 6000L)
                if (listReady) {
                    val curRoot = SignAccessibilityService.safeRootInActiveWindow()
                    if (isOnSignDetailPage(curRoot)) {
                        warmedDetailEarly = true
                        SignAccessibilityService.log("⚡ 已提前直达签到详情页驻留等待归零！")
                    } else if (isOnSignListPage(curRoot)) {
                        SignAccessibilityService.log("👉 检测到今日签到任务卡片，提前点入详情页预热路由与定位...")
                        if (tapFirstSignTaskCard(curRoot, width, height)) {
                            warmedDetailEarly = waitForSignDetailPage(timeoutMs = 2500L)
                        }
                    }
                }
            }
            timeSyncJob.await()

            // ==========================================
            // 阶段 3: 演练直达 vs 06:30:00.020 服务器校准准点发车
            // ==========================================
            var enteredDetail = false
            val zeroHourActionStart: Long

            if (isSimulation) {
                zeroHourActionStart = System.currentTimeMillis()
                SignAccessibilityService.log("⚡ [演练模式] 优先检索活跃任务或历史最新有效签到 URL...")
                val cachedOrPushUrl = PushSniffer.extractLatestSignUrl(context, minTimestampMs = 0L, isSimulation = true)
                if (!cachedOrPushUrl.isNullOrBlank()) {
                    RootUtil.launchBrowsePage(cachedOrPushUrl)
                    enteredDetail = waitForSignDetailPage(timeoutMs = 5000L)
                }
                if (!enteredDetail) {
                    RootUtil.launchBrowsePage(PushSniffer.DEFAULT_BASE_SIGN_URL)
                    if (waitForSignListOrDetailReady(timeoutMs = 4500L)) {
                        val rootNow = SignAccessibilityService.safeRootInActiveWindow()
                        if (isOnSignDetailPage(rootNow)) {
                            enteredDetail = true
                        } else if (isOnSignListPage(rootNow) && !hasVisibleText(rootNow, "未开始")) {
                            tapFirstSignTaskCard(rootNow, width, height)
                            enteredDetail = waitForSignDetailPage(timeoutMs = 3000L)
                        }
                    }
                }
            } else {
                val targetCalendar = Calendar.getInstance().apply {
                    set(Calendar.HOUR_OF_DAY, PrefsUtil.getSignStartHour(context))
                    set(Calendar.MINUTE, PrefsUtil.getSignStartMinute(context))
                    set(Calendar.SECOND, 0)
                    set(Calendar.MILLISECOND, 20)
                }
                val targetServerMs = targetCalendar.timeInMillis

                val waitMs = targetServerMs - ServerTimeSync.currentServerTimeMs()
                if (waitMs > 200L) {
                    val waitSecStr = String.format("%.2f", waitMs / 1000.0)
                    SignAccessibilityService.log(
                        "⏳ 暖机就绪 (${if (warmedDetailEarly) "已驻留详情页" else "已驻留微应用"})！距离服务端 ${
                            String.format("%02d:%02d:00", PrefsUtil.getSignStartHour(context), PrefsUtil.getSignStartMinute(context))
                        } 发车还有 ${waitSecStr}s..."
                    )
                    delay(waitMs - 150L)
                }
                while (isActive && ServerTimeSync.currentServerTimeMs() < targetServerMs) {
                    delay(15)
                }

                zeroHourActionStart = System.currentTimeMillis()
                val minTimestampMs = targetCalendar.timeInMillis - 60_000L
                SignAccessibilityService.log("🚀 [阶段 3/5 准点发车] 双通道同步抢入真实签到详情页！")

                // 通道 B 并行启动：40ms 合并查库 PushSniffer
                val pushUrlDeferred = async {
                    PushSniffer.pollSignUrl(
                        context = context,
                        timeoutMs = 7500L,
                        intervalMs = 40L,
                        minTimestampMs = minTimestampMs,
                        isSimulation = false
                    )
                }

                // 通道 A：利用已经热态驻留的 WebView 直接切入/刷新当日状态
                val rootAtZero = SignAccessibilityService.safeRootInActiveWindow()
                if (warmedDetailEarly && isOnSignDetailPage(rootAtZero)) {
                    // 先等待 550ms 看页面倒计时归零是否自动解锁“非签到时间”
                    val autoUnlockDeadline = System.currentTimeMillis() + 550L
                    var stillLocked = hasVisibleText(rootAtZero, "非签到时间")
                    while (isActive && stillLocked && System.currentTimeMillis() < autoUnlockDeadline) {
                        SignAccessibilityService.awaitUiChange(60L)
                        val r = SignAccessibilityService.safeRootInActiveWindow()
                        stillLocked = hasVisibleText(r, "非签到时间")
                        if (!stillLocked && isOnSignDetailPage(r)) {
                            enteredDetail = true
                            break
                        }
                    }

                    if (!enteredDetail) {
                        // 返回卡片列表重进（SPA 秒级切换）或下拉刷新列表
                        val rCheck = SignAccessibilityService.safeRootInActiveWindow()
                        if (hasVisibleText(rCheck, "非签到时间")) {
                            SignAccessibilityService.log("🔄 [通道 A] 刷新详情态：退回任务列表并重新点入...")
                            fastTap((width * 0.07f).toInt(), (height * 0.089f).toInt())
                            delay(250)
                            val listRoot = SignAccessibilityService.safeRootInActiveWindow()
                            if (isOnSignListPage(listRoot)) {
                                RootUtil.execCommand("input swipe ${(width * 0.50f).toInt()} ${(height * 0.35f).toInt()} ${(width * 0.50f).toInt()} ${(height * 0.72f).toInt()} 180")
                                delay(350)
                                tapFirstSignTaskCard(SignAccessibilityService.safeRootInActiveWindow(), width, height)
                            } else {
                                RootUtil.launchBrowsePage("${PushSniffer.DEFAULT_BASE_SIGN_URL}?_t=${System.currentTimeMillis()}")
                            }
                        }
                    }
                } else {
                    SignAccessibilityService.log("⚡ [通道 A] 热态刷新签到微应用列表...")
                    RootUtil.launchBrowsePage("${PushSniffer.DEFAULT_BASE_SIGN_URL}?_t=${System.currentTimeMillis()}")
                }

                // 竞速等待通道 A 与通道 B 任一率先打通非“非签到时间”详情页
                val raceDeadline = System.currentTimeMillis() + 7500L
                var launchedPushUrl = false
                while (isActive && System.currentTimeMillis() < raceDeadline) {
                    val cur = SignAccessibilityService.safeRootInActiveWindow()
                    if (isOnSignDetailPage(cur) && !hasVisibleText(cur, "非签到时间")) {
                        enteredDetail = true
                        SignAccessibilityService.log("⚡ 成功激活真实可签详情页！耗时: ${System.currentTimeMillis() - zeroHourActionStart}ms")
                        break
                    }
                    if (!launchedPushUrl && pushUrlDeferred.isCompleted) {
                        val capturedUrl = pushUrlDeferred.getCompleted()
                        if (!capturedUrl.isNullOrBlank()) {
                            launchedPushUrl = true
                            SignAccessibilityService.log("⚡ [通道 B 推送直达] 捕获当日专属 URL，秒切详情页！")
                            RootUtil.launchBrowsePage(capturedUrl)
                        }
                    }
                    if (isOnSignListPage(cur) && !hasVisibleText(cur, "加载中")) {
                        if (tapFirstSignTaskCard(cur, width, height)) {
                            delay(250)
                            continue
                        }
                    }
                    SignAccessibilityService.awaitUiChange(70L)
                }
                pushUrlDeferred.cancel()
            }

            // 通道 C: 备用【辅导员通知】下拉刷新兜底
            if (!enteredDetail) {
                SignAccessibilityService.log("⚠️ [双通道未即刻入页] 启用【辅导员通知】下拉刷新通道...")
                val stationSuccess = stationAtCounselorNoticePage(width, height)
                if (stationSuccess) {
                    RootUtil.execCommand("input swipe ${(width * 0.5f).toInt()} ${(height * 0.35f).toInt()} ${(width * 0.5f).toInt()} ${(height * 0.75f).toInt()} 250")
                    delay(700)

                    val retryUrl = PushSniffer.extractLatestSignUrl(
                        context,
                        minTimestampMs = if (isSimulation) 0L else System.currentTimeMillis() - 120_000L,
                        isSimulation = isSimulation
                    )
                    if (!retryUrl.isNullOrBlank()) {
                        RootUtil.launchBrowsePage(retryUrl)
                        enteredDetail = waitForSignDetailPage(timeoutMs = 3500L)
                    }
                    if (!enteredDetail) {
                        enteredDetail = clickLatestSignItemAndEnterDetail(width, height)
                    }
                }
            }

            if (!enteredDetail) {
                SignAccessibilityService.log("⚠️ 极速引擎未能进入可签详情页，交由上层服务执行普通模式降级兜底...")
                return@withContext false
            }

            // ==========================================
            // 阶段 4: 真实详情页状态机驱动极速击发 (带防误触熔断)
            // ==========================================
            SignAccessibilityService.log("🎯 [阶段 4/5] 已进入可签详情页，启动状态机驱动击发...")

            // 若页面短暂出现“加载中...”或 WebView DOM 尚未水合，最多等 2.5s 让按钮真实状态落定
            val initialSettleEnd = System.currentTimeMillis() + 2500L
            while (isActive && System.currentTimeMillis() < initialSettleEnd) {
                val r = getHydratedRoot()
                val hasContent = hasAnyVisibleText(
                    r,
                    listOf("已签到", "签到信息", "拍照签到", "去签到", "立即签到", "定位中", "非签到时间")
                )
                if (hasContent && !hasVisibleText(r, "加载中")) break
                SignAccessibilityService.awaitUiChange(80L)
            }

            val initialRoot = getHydratedRoot()
            val alreadySigned = hasVisibleText(initialRoot, "已签到") || hasVisibleText(initialRoot, "签到信息")
            if (alreadySigned) {
                SignAccessibilityService.log("🎉 详情页核验：当前已处于【已签到】状态，无需重复打卡！")
                finishSprintSuccess(context, sprintStartTime, zeroHourActionStart, isSimulation = isSimulation)
                delay(800)
                if (!isSimulation) RootUtil.lockScreen()
                return@withContext true
            }

            // 5.2 关闭【切换签到范围】弹出框
            dismissRangePickerIfPresent(width, height)

            // 5.3 击发【拍照签到】大蓝圈 (50%, 48.5%) —— 定位中绝对不盲点
            val centerPhotoX = (width * 0.50f).toInt()
            val centerPhotoY = (height * 0.485f).toInt()
            var photoSignClicked = false
            val waitSignButtonStart = System.currentTimeMillis()
            var lastPulseTapAt = 0L

            while (isActive && (System.currentTimeMillis() - waitSignButtonStart < 6000L)) {
                dismissRangePickerIfPresent(width, height)
                val curRoot = SignAccessibilityService.safeRootInActiveWindow()

                if (isThemeDialogPresent(curRoot) || isInCameraScreen(curRoot)) {
                    photoSignClicked = true
                    SignAccessibilityService.log("⚡ 探测到拍照弹窗或相机已调起，切入拍照确认！")
                    break
                }

                // 明确检测到“定位中”时只等位置回传，避免无效点击干扰
                if (hasVisibleText(curRoot, "定位中")) {
                    SignAccessibilityService.awaitUiChange(100L)
                    continue
                }

                val validButton = findFirstNodeByKeywords(curRoot, listOf("拍照签到", "去签到", "立即签到"))
                if (validButton != null) {
                    val r = Rect()
                    validButton.getBoundsInScreen(r)
                    val clickedByAction = validButton.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    val tapX = if (r.centerX() > 0) r.centerX() else centerPhotoX
                    val tapY = if (r.centerY() > 0 && r.centerY() < height * 0.82f) r.centerY() else centerPhotoY
                    if (!clickedByAction) {
                        fastTap(tapX, tapY)
                    } else {
                        delay(150)
                        val afterRoot = SignAccessibilityService.safeRootInActiveWindow()
                        if (!isThemeDialogPresent(afterRoot) && !isInCameraScreen(afterRoot)) {
                            fastTap(tapX, tapY)
                        }
                    }
                    photoSignClicked = true
                    SignAccessibilityService.log("👉 [拍照签到已触发] ($tapX, $tapY)")
                    break
                }

                // 仅当既没出现“定位中”又未露出文本节点且已等过 1200ms 时，才以 400ms 间隔轻触中央蓝圈
                val now = System.currentTimeMillis()
                if (isOnSignDetailPage(curRoot) &&
                    !hasVisibleText(curRoot, "非签到时间") &&
                    (now - waitSignButtonStart > 1200L) &&
                    (now - lastPulseTapAt >= 400L)
                ) {
                    fastTap(centerPhotoX, centerPhotoY)
                    lastPulseTapAt = now
                }
                SignAccessibilityService.awaitUiChange(100L)
            }

            if (!photoSignClicked) {
                fastTap(centerPhotoX, centerPhotoY)
                SignAccessibilityService.log("👉 [拍照签到保底触控] ($centerPhotoX, $centerPhotoY)")
            }

            // 5.4 击发【拍照主题】弹窗 -> 【去拍照】(严格带相机态熔断，绝不在相机取景器中继续盲点!)
            val goCameraX = (width * 0.705f).toInt()
            val goCameraY = (height * 0.603f).toInt()
            var goCameraClicked = false
            val waitDialogStart = System.currentTimeMillis()
            var dialogFallbackTaps = 0
            var lastDialogTapAt = 0L

            while (isActive && (System.currentTimeMillis() - waitDialogStart < 3500L)) {
                val dialogRoot = SignAccessibilityService.safeRootInActiveWindow()
                if (isInCameraScreen(dialogRoot)) {
                    goCameraClicked = true
                    SignAccessibilityService.log("⚡ 探测到相机界面已拉起！")
                    break
                }

                val goBtn = findFirstNodeByKeywords(dialogRoot, listOf("去拍照"))
                if (goBtn != null) {
                    val r = Rect()
                    goBtn.getBoundsInScreen(r)
                    val tapX = if (r.centerX() > 0) r.centerX() else goCameraX
                    val tapY = if (r.centerY() > 0) r.centerY() else goCameraY
                    val ok = goBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                    if (!ok) {
                        fastTap(tapX, tapY)
                    } else {
                        delay(180)
                        val after = SignAccessibilityService.safeRootInActiveWindow()
                        if (!isInCameraScreen(after) && isThemeDialogPresent(after)) {
                            fastTap(tapX, tapY)
                        }
                    }
                    goCameraClicked = true
                    SignAccessibilityService.log("👉 [去拍照已击发] ($tapX, $tapY)")
                    break
                }

                val now = System.currentTimeMillis()
                if ((isThemeDialogPresent(dialogRoot) || (isOnSignDetailPage(dialogRoot) && now - waitDialogStart > 350L)) &&
                    dialogFallbackTaps < 2 &&
                    (now - lastDialogTapAt >= 500L)
                ) {
                    fastTap(goCameraX, goCameraY)
                    dialogFallbackTaps++
                    lastDialogTapAt = now
                }
                SignAccessibilityService.awaitUiChange(80L)
            }

            // 5.5 捕捉相机取景器 -> 状态就绪立即单次击发快门 (严禁发 keyevent 25 避免弹出音量条)
            var cameraReady = false
            val waitCamStart = System.currentTimeMillis()
            while (isActive && System.currentTimeMillis() - waitCamStart < 3000L) {
                if (isInCameraScreen(SignAccessibilityService.safeRootInActiveWindow())) {
                    cameraReady = true
                    break
                }
                SignAccessibilityService.awaitUiChange(60L)
            }
            if (cameraReady) {
                delay(120)
            }

            val camRoot = SignAccessibilityService.safeRootInActiveWindow()
            val shutterNode = findFirstNodeByKeywords(
                camRoot,
                listOf("快门", "拍摄", "拍照", "shutter", "capture", "take photo", "v9_shutter_button")
            )
            val shutterX = (width * 0.4956f).toInt()
            val shutterY = (height * 0.8566f).toInt()
            if (shutterNode != null && shutterNode.isClickable) {
                shutterNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            } else if (shutterNode != null) {
                val r = Rect()
                shutterNode.getBoundsInScreen(r)
                fastTap(if (r.centerX() > 0) r.centerX() else shutterX, if (r.centerY() > 0) r.centerY() else shutterY)
            } else {
                fastTap(shutterX, shutterY)
            }
            SignAccessibilityService.log("📸 [快门击发] 距发车耗时: ${System.currentTimeMillis() - zeroHourActionStart}ms")

            // 5.6 捕捉照片确认 [✓] (严守顶部详情页熔断护栏，彻底杜绝回到详情页后误点“为何不能签到？”!)
            delay(320)
            val waitConfirmStart = System.currentTimeMillis()
            var confirmClicked = false
            var confirmTapCount = 0
            var lastConfirmTapAt = 0L

            while (isActive && (System.currentTimeMillis() - waitConfirmStart < 3500L)) {
                val confirmRoot = SignAccessibilityService.safeRootInActiveWindow()

                // 误触护栏 1：若意外跳入“有问题”页，立刻按返回键自救
                if (isOnProblemPage(confirmRoot)) {
                    SignAccessibilityService.log("↩️ [状态护栏] 检测到偏离至问题页，立即返回签到详情页...")
                    RootUtil.execCommand("input keyevent 4")
                    delay(300)
                    continue
                }

                // 核心护栏 2：一旦检测到已回到签到详情页 (含加载中/已签到/提交中)，立刻跳出循环！
                if (isOnSignDetailPage(confirmRoot)) {
                    confirmClicked = true
                    SignAccessibilityService.log("⚡ 检测到已离开相机回到详情页，立即停止确认点击并进入核验！")
                    break
                }

                val cBtn = findFirstNodeByKeywords(
                    confirmRoot,
                    listOf("确定", "完成", "使用", "✓", "√", "confirm", "done", "apply", "check", "commit")
                )
                if (cBtn != null) {
                    val r = Rect()
                    cBtn.getBoundsInScreen(r)
                    val tapX = if (r.centerX() > 0) r.centerX() else (width * 0.6906f).toInt()
                    val tapY = if (r.centerY() > 0) r.centerY() else (height * 0.9116f).toInt()
                    if (!cBtn.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                        fastTap(tapX, tapY)
                    }
                    confirmTapCount++
                    lastConfirmTapAt = System.currentTimeMillis()
                    SignAccessibilityService.log("👉 [照片确认勾选] 命中节点 ($tapX, $tapY)")
                    SignAccessibilityService.awaitUiChange(550L)
                    continue
                }

                val now = System.currentTimeMillis()
                if (isInCameraScreen(confirmRoot) && confirmTapCount < 3 && (now - lastConfirmTapAt >= 550L)) {
                    val confirmX = (width * 0.6906f).toInt()
                    val confirmY = (height * 0.9116f).toInt()
                    fastTap(confirmX, confirmY)
                    confirmTapCount++
                    lastConfirmTapAt = now
                    SignAccessibilityService.log("👉 [照片确认坐标触控 #$confirmTapCount] ($confirmX, $confirmY)")
                    SignAccessibilityService.awaitUiChange(550L)
                } else {
                    SignAccessibilityService.awaitUiChange(100L)
                }
            }

            // 5.7 捕捉签到成功凭据 ("动态防伪条 / 签到成功") —— 给蜂窝网络上传留足 10s
            val waitSuccessStart = System.currentTimeMillis()
            var successDetected = false

            while (isActive && (System.currentTimeMillis() - waitSuccessStart < 10000L)) {
                val resultRoot = getHydratedRoot()
                if (isOnProblemPage(resultRoot)) {
                    RootUtil.execCommand("input keyevent 4")
                    delay(300)
                    continue
                }
                val hasSuccessPopup = resultRoot?.packageName == "com.wisedu.cpdaily" &&
                    hasAnyVisibleText(resultRoot, listOf("签到成功", "动态防伪条", "已签到", "返回APP首页", "签到信息"))

                if (hasSuccessPopup) {
                    successDetected = true
                    break
                }
                SignAccessibilityService.awaitUiChange(150L)
            }

            if (successDetected) {
                SignAccessibilityService.log("🎉 [阶段 5/5 捕获成功凭据！]")
                val finalRoot = SignAccessibilityService.safeRootInActiveWindow()
                findFirstNodeByKeywords(finalRoot, listOf("返回APP首页"))?.let { btn ->
                    val r = Rect()
                    btn.getBoundsInScreen(r)
                    if (!btn.performAction(AccessibilityNodeInfo.ACTION_CLICK) && r.centerX() > 0) {
                        fastTap(r.centerX(), r.centerY())
                    }
                }

                finishSprintSuccess(context, sprintStartTime, zeroHourActionStart, isSimulation = isSimulation)
                delay(1000)
                if (!isSimulation) {
                    RootUtil.lockScreen()
                } else {
                    RootUtil.launchAutoSign(context)
                }
                return@withContext true
            } else {
                SignAccessibilityService.log("⚠️ [核验失败] 10 秒内未能捕获签到成功凭据，交由外层降级处理！")
                if (isSimulation) {
                    RootUtil.launchAutoSign(context)
                }
                return@withContext false
            }
        } catch (e: CancellationException) {
            SignAccessibilityService.log("ℹ️ 极速冲榜任务已取消")
            return@withContext false
        } catch (e: Exception) {
            Log.e(TAG, "极速冲榜引擎异常: ${e.message}", e)
            SignAccessibilityService.log("❌ 冲榜引擎异常: ${e.message}")
            return@withContext false
        } finally {
            if (manageRecording && PrefsUtil.isRecordScreenEnabled(context)) {
                ScreenRecorder.stopRecording(context)
            }
            GpsPrewarmer.stopPrewarm()
            SignAccessibilityService.isTaskRunning = false
        }
    }

    private suspend fun waitForSignListOrDetailReady(timeoutMs: Long): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            val root = SignAccessibilityService.safeRootInActiveWindow()
            if (root != null && root.packageName == "com.wisedu.cpdaily") {
                if (isOnSignDetailPage(root)) return true
                if (isOnSignListPage(root) &&
                    !hasVisibleText(root, "加载中") &&
                    hasAnyVisibleText(root, listOf("每日签到", "未开始", "未签到", "已签到", "没有更多了", "打卡"))
                ) {
                    return true
                }
            }
            SignAccessibilityService.awaitUiChange(80L)
        }
        return false
    }

    private suspend fun tapFirstSignTaskCard(root: AccessibilityNodeInfo?, width: Int, height: Int): Boolean {
        if (root == null) return false
        val cardNode = findFirstNodeByKeywords(root, listOf("每日签到", "签到打卡", "未签到", "未开始"))
        if (cardNode != null) {
            val r = Rect()
            cardNode.getBoundsInScreen(r)
            if (r.centerY() in (height * 0.14f).toInt()..(height * 0.70f).toInt()) {
                if (!cardNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                    fastTap(r.centerX().coerceIn(100, width - 100), r.centerY())
                }
                return true
            }
        }
        // 实机标定 stu/mobile/index.html 首张卡片中心区 (50%, 23%)
        fastTap((width * 0.50f).toInt(), (height * 0.23f).toInt())
        return true
    }

    /**
     * 自适应检测并关闭【切换签到范围】底部选择框
     */
    suspend fun dismissRangePickerIfPresent(width: Int, height: Int): Boolean {
        val root = SignAccessibilityService.safeRootInActiveWindow() ?: return false

        if (isThemeDialogPresent(root)) return false

        val cancelNodes = root.findAccessibilityNodeInfosByText("取消")
        val hasRangeKeywords = hasAnyVisibleText(root, listOf("确认", "东方公寓", "兰州交通大学", "切换签到范围"))

        val cancelNode = cancelNodes.firstOrNull { it.isVisibleToUser }
        if (cancelNode != null && (hasRangeKeywords || !hasVisibleText(root, "拍照签到"))) {
            val r = Rect()
            cancelNode.getBoundsInScreen(r)
            val tapX = if (r.centerX() > 0) r.centerX() else (width * 0.087f).toInt()
            val tapY = if (r.centerY() > 0) r.centerY() else (height * 0.690f).toInt()
            if (!cancelNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                fastTap(tapX, tapY)
            }
            SignAccessibilityService.log("👉 [自适应关闭] 探测到【切换签到范围】弹窗，已点击【取消】($tapX, $tapY)")
            delay(350)
            return true
        } else if (hasRangeKeywords && !hasVisibleText(root, "拍照签到")) {
            val cancelX = (width * 0.087f).toInt()
            val cancelY = (height * 0.690f).toInt()
            fastTap(cancelX, cancelY)
            SignAccessibilityService.log("👉 [保底坐标关闭] 派发【切换签到范围】取消触控 ($cancelX, $cancelY)")
            delay(350)
            return true
        }
        return false
    }

    private suspend fun waitForSignDetailPage(timeoutMs: Long = 4000L): Boolean {
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() - start < timeoutMs) {
            val root = getHydratedRoot()
            if (root != null && root.packageName == "com.wisedu.cpdaily") {
                if (hasAnyVisibleText(root, listOf("For input string", "undefined ~ undefined"))) {
                    SignAccessibilityService.log("⚠️ 检测到详情页参数异常，转备用通道...")
                    return false
                }
                if (isOnSignDetailPage(root) && !hasVisibleText(root, "加载中")) {
                    val arrivedMs = System.currentTimeMillis() - start
                    SignAccessibilityService.log("⚡ 成功切入【真实签到详情页】！耗时: ${arrivedMs}ms")
                    return true
                }
            }
            SignAccessibilityService.awaitUiChange(60L)
        }
        return false
    }

    private suspend fun stationAtCounselorNoticePage(width: Int, height: Int): Boolean {
        val startTime = System.currentTimeMillis()
        var lastActionTime = 0L

        while (System.currentTimeMillis() - startTime < 9000L) {
            val root = SignAccessibilityService.safeRootInActiveWindow()
            if (root != null && root.packageName == "com.wisedu.cpdaily") {
                val inCounselorPage = root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/rv_app_msg").isNotEmpty() ||
                    root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/title_name").any { it.text?.toString()?.contains("辅导员通知") == true }

                if (inCounselorPage) {
                    SignAccessibilityService.log("📍 已进入【辅导员通知】页面！")
                    return true
                }

                val now = System.currentTimeMillis()
                val inMessageList = root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/rv_con_list").isNotEmpty()
                if (inMessageList) {
                    if (now - lastActionTime > 600L) {
                        val targetItem = root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/rc_title")
                            .firstOrNull { it.text?.toString()?.contains("辅导员通知") == true && it.isVisibleToUser }
                        if (targetItem != null) {
                            val rect = Rect()
                            targetItem.getBoundsInScreen(rect)
                            if (!targetItem.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                                fastTap(rect.centerX(), rect.centerY())
                            }
                        } else {
                            fastTap((width * 0.50f).toInt(), (height * 0.209f).toInt())
                        }
                        lastActionTime = now
                        delay(500)
                        continue
                    }
                    SignAccessibilityService.awaitUiChange(60L)
                    continue
                }

                val inBottomNav = root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/common_tab_layout").isNotEmpty()
                if (inBottomNav) {
                    if (now - lastActionTime > 600L) {
                        val msgTab = root.findAccessibilityNodeInfosByText("讯息")
                            .ifEmpty { root.findAccessibilityNodeInfosByText("消息") }
                            .firstOrNull { it.isVisibleToUser }
                        if (msgTab != null) {
                            val rect = Rect()
                            msgTab.getBoundsInScreen(rect)
                            if (!msgTab.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                                fastTap(rect.centerX(), rect.centerY())
                            }
                        } else {
                            fastTap((width * 0.38f).toInt(), (height * 0.92f).toInt())
                        }
                        lastActionTime = now
                        delay(450)
                        continue
                    }
                    SignAccessibilityService.awaitUiChange(60L)
                    continue
                }

                if (now - lastActionTime > 1200L) {
                    RootUtil.execCommand("input keyevent 4")
                    lastActionTime = now
                    delay(500)
                    continue
                }
            } else {
                val ctx = SignAccessibilityService.instance?.applicationContext ?: return false
                RootUtil.launchCpdaily(ctx)
                delay(500)
            }
            SignAccessibilityService.awaitUiChange(60L)
        }
        return false
    }

    private suspend fun clickLatestSignItemAndEnterDetail(width: Int, height: Int): Boolean {
        val startTime = System.currentTimeMillis()
        var clicked = false
        var clickTimestamp = 0L

        while (System.currentTimeMillis() - startTime < 7500L) {
            val root = SignAccessibilityService.safeRootInActiveWindow()
            if (root != null && root.packageName == "com.wisedu.cpdaily") {
                if (isOnSignDetailPage(root) && !hasVisibleText(root, "非签到时间")) {
                    val arrivedMs = System.currentTimeMillis() - startTime
                    SignAccessibilityService.log("⚡ 备用通道切入【真实签到详情页】！耗时: ${arrivedMs}ms")
                    return true
                }

                val inCounselorPage = root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/rv_app_msg").isNotEmpty() ||
                    root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/title_name").any { it.text?.toString()?.contains("辅导员通知") == true }

                if (inCounselorPage) {
                    if (!clicked || (System.currentTimeMillis() - clickTimestamp > 1200L)) {
                        val messageItems = root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/message_item")
                            .filter { it.isVisibleToUser }
                        val tvContents = root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/tv_content")
                            .filter { it.text?.toString()?.contains("签到") == true && it.isVisibleToUser }

                        val targetNode = tvContents.maxByOrNull {
                            val r = Rect()
                            it.getBoundsInScreen(r)
                            r.bottom
                        } ?: messageItems.maxByOrNull {
                            val r = Rect()
                            it.getBoundsInScreen(r)
                            r.bottom
                        }

                        if (targetNode != null) {
                            val rect = Rect()
                            targetNode.getBoundsInScreen(rect)
                            val ok = targetNode.performAction(AccessibilityNodeInfo.ACTION_CLICK) ||
                                (targetNode.parent?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
                            if (!ok) {
                                fastTap(rect.centerX().coerceIn(100, width - 100), rect.centerY().coerceIn(350, height - 150))
                            }
                            clicked = true
                            clickTimestamp = System.currentTimeMillis()
                            delay(450)
                            continue
                        } else {
                            fastTap((width * 0.50f).toInt(), (height * 0.88f).toInt())
                            clicked = true
                            clickTimestamp = System.currentTimeMillis()
                            delay(450)
                            continue
                        }
                    }
                } else {
                    val inMessageList = root.findAccessibilityNodeInfosByViewId("com.wisedu.cpdaily:id/rv_con_list").isNotEmpty()
                    if (inMessageList) {
                        fastTap((width * 0.50f).toInt(), (height * 0.209f).toInt())
                        delay(500)
                        continue
                    }
                }
            } else {
                val ctx = SignAccessibilityService.instance?.applicationContext ?: return false
                RootUtil.launchCpdaily(ctx)
                delay(500)
            }
            SignAccessibilityService.awaitUiChange(50L)
        }
        return false
    }

    private fun finishSprintSuccess(context: Context, startTime: Long, actionStartTime: Long, isSimulation: Boolean) {
        val sprintCostMs = System.currentTimeMillis() - actionStartTime
        val secondsStr = String.format("%.2f", sprintCostMs / 1000.0)

        if (isSimulation) {
            SignAccessibilityService.log("🏁 [演练完成] 极速直达详情页与状态核验耗时: $secondsStr 秒 (${sprintCostMs}ms)！")
            NotificationHelper.sendSignSuccessNotification(context, "极速演练成功！直达详情页耗时: $secondsStr 秒")
        } else {
            SignAccessibilityService.log("🏆 [冲榜成功！] 06:30 准点签到彻底完成！准点耗时: $secondsStr 秒 (${sprintCostMs}ms)！")
            PrefsUtil.recordSignSuccess(context)
            NotificationHelper.sendSignSuccessNotification(context, "🏆 极速冲榜成功！准点打卡耗时 $secondsStr 秒")
        }
    }
}
