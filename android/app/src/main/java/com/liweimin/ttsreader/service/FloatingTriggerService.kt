package com.liweimin.ttsreader.service

import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.liweimin.ttsreader.R
import com.liweimin.ttsreader.TtsReaderApp
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.core.ImageOcrHelper
import com.liweimin.ttsreader.core.SettingsRepository
import com.liweimin.ttsreader.ui.EdgeHandleState
import com.liweimin.ttsreader.ui.EdgeHandleView
import com.liweimin.ttsreader.ui.MainActivity
import com.liweimin.ttsreader.ui.ProjectionRenewActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * 极简贴边小耳片服务（内置 MediaProjection 按需单帧截屏会话）：
 * - 待机态（雾灰蓝微显）：轻点一下立刻藏起耳片截屏 → 全屏框选 → 松手即读；按住上下拖动平滑调高度；
 * - 朗读态（极淡中性雾灰隐身）：全程贴边不弹出、零发光零动画，轻点原位立刻关闭朗读，再点重新框选；
 * - 彻底免无障碍服务、免 10 秒倒计时、免通知栏按钮，用完直接关闭或划掉应用即零后台残留。
 */
class FloatingTriggerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var windowManager: WindowManager
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var regionOverlayController: RegionOverlayController

    private var screenCapturer: MediaProjectionScreenCapturer? = null
    private var handleView: EdgeHandleView? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var captureJob: Job? = null

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var isOnRightEdge = false
    private var screenOffReceiverRegistered = false

    private val screenOffReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_OFF) return
            if (regionOverlayController.isShowing()) {
                AppLogger.i(TAG, "Screen turned off while overlay was active; stopping playback and releasing frozen screen.")
                regionOverlayController.dismiss(recycleBitmap = true)
                TtsPlaybackService.stop(this@FloatingTriggerService)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        settingsRepository = SettingsRepository(applicationContext)
        regionOverlayController = RegionOverlayController(this, windowManager)
        updateDisplayMetrics()
        try {
            ContextCompat.registerReceiver(
                this,
                screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            screenOffReceiverRegistered = true
        } catch (_: Exception) {
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            AppLogger.w(TAG, "Overlay permission missing, cannot start edge handle.")
            PlaybackStateStore.setFloatingRunning(false)
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_PROJECTION_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val projectionData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_PROJECTION_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_PROJECTION_DATA)
        }

        if (resultCode != Activity.RESULT_OK || projectionData == null) {
            AppLogger.w(TAG, "Missing MediaProjection grant data, keeping existing handle state.")
            clearRenewInProgress()
            if (handleView == null) {
                PlaybackStateStore.setFloatingRunning(false)
                stopSelf()
            }
            return START_NOT_STICKY
        }

        // Android 14+ 强约束：必须在 getMediaProjection() 之前调用带 MEDIA_PROJECTION 类型的 startForeground
        startForegroundSafely()

        screenCapturer?.release()
        val capturer = MediaProjectionScreenCapturer(
            context = applicationContext,
            onSessionStopped = {
                // Android 15+ 锁屏时系统会自动终止 MediaProjection；此时只释放会话并撤掉录屏前台态，
                // 安静保留贴边耳片不弹窗，等用户解锁后主动轻点耳片再原地 1 秒续期。
                AppLogger.i(TAG, "Projection session ended (e.g. screen lock); keeping edge handle docked for tap-to-renew.")
                screenCapturer = null
                stopProjectionForegroundOnly()
            },
        )
        if (!capturer.start(resultCode, projectionData)) {
            clearRenewInProgress()
            stopProjectionForegroundOnly()
            Toast.makeText(this, "启动截屏会话失败，请重试", Toast.LENGTH_SHORT).show()
            if (handleView == null) {
                PlaybackStateStore.setFloatingRunning(false)
                stopSelf()
            }
            return START_NOT_STICKY
        }
        screenCapturer = capturer
        clearRenewInProgress()

        val shouldAutoCapture = action == ACTION_RENEW_AND_CAPTURE
        // 开启耳片后 1 秒后台静默预热 PP-OCRv5 模型，让首次框选也具备热启动速度
        if (!shouldAutoCapture) {
            scope.launch(Dispatchers.Default) {
                delay(1_000L)
                ImageOcrHelper.prewarm(applicationContext)
            }
        }
        if (handleView == null) {
            scope.launch {
                val settings = settingsRepository.getCurrent()
                isOnRightEdge = settings.floatingButtonOnRight
                createHandleOverlay(settings.floatingButtonYFraction, settings.floatingButtonOnRight)
                PlaybackStateStore.setFloatingRunning(true)
                observeStates()
                if (shouldAutoCapture) {
                    scheduleCaptureAfterRenewal()
                }
            }
        } else {
            PlaybackStateStore.setFloatingRunning(true)
            if (shouldAutoCapture) {
                scheduleCaptureAfterRenewal()
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (screenOffReceiverRegistered) {
            screenOffReceiverRegistered = false
            try {
                unregisterReceiver(screenOffReceiver)
            } catch (_: Exception) {
            }
        }
        captureJob?.cancel()
        regionOverlayController.dismiss(recycleBitmap = true)
        screenCapturer?.release()
        screenCapturer = null
        removeHandleOverlay()
        PlaybackStateStore.setFloatingRunning(false)
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundSafely() {
        val notification = buildForegroundNotification(
            title = "贴边朗读耳片运行中",
            text = "轻点屏幕边缘小耳片框选即读，再点关闭",
        )

        val fgsType = when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE

            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION

            else -> 0
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /**
     * 当锁屏导致 MediaProjection 被系统回收时，撤掉 MEDIA_PROJECTION 前台类型（让系统顶栏黑条立刻消失），
     * 同时降级为极轻量的 SPECIAL_USE 前台服务，防止 Android 在 60 秒后以 app idle 自动回收耳片。
     */
    private fun stopProjectionForegroundOnly() {
        val standbyNotification = buildForegroundNotification(
            title = "贴边朗读耳片待机中",
            text = "轻点屏幕边缘小耳片即可重新开启框选朗读",
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    standbyNotification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(this, NOTIFICATION_ID, standbyNotification, 0)
            } else {
                startForeground(NOTIFICATION_ID, standbyNotification)
            }
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed downgrading foreground service to standby; stopping foreground only: ${e.message}")
            try {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            } catch (_: Exception) {
            }
        }
    }

    private fun buildForegroundNotification(title: String, text: String): Notification {
        val openAppIntent = PendingIntent.getActivity(
            this,
            200,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        return NotificationCompat.Builder(this, TtsReaderApp.CHANNEL_FLOATING)
            .setSmallIcon(R.drawable.ic_tile_read)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .build()
    }

    private fun scheduleCaptureAfterRenewal() {
        captureJob?.cancel()
        captureJob = null
        // 等待系统「开始」确认弹窗淡出，确保抓取的是干净的微信/ChatGPT 页面
        startRegionCapture(initialDelayMs = 280L)
    }

    private fun observeStates() {
        scope.launch {
            PlaybackStateStore.uiState.collectLatest { state ->
                updateHandleAppearance(state.phase)
                if (regionOverlayController.isInReadingMode()) {
                    if (state.phase == PlaybackPhase.IDLE) {
                        regionOverlayController.dismiss(recycleBitmap = true)
                        if (state.statusText == "框选区域未识别到文字" ||
                            state.statusText == "框选识字失败" ||
                            state.statusText == "当前屏幕未识别到文字" ||
                            state.statusText == "截屏识字失败"
                        ) {
                            Toast.makeText(this@FloatingTriggerService, state.statusText, Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        regionOverlayController.updateReadingStatus(state.phase, state.statusText)
                    }
                }
            }
        }
        scope.launch {
            PlaybackStateStore.highlightBoxes.collectLatest { boxes ->
                if (regionOverlayController.isInReadingMode()) {
                    regionOverlayController.updateReadingHighlight(boxes)
                }
            }
        }
        scope.launch {
            PlaybackStateStore.interactiveClauses.collectLatest { clauses ->
                if (regionOverlayController.isInReadingMode()) {
                    regionOverlayController.updateInteractiveClauses(clauses)
                }
            }
        }
        scope.launch {
            PlaybackStateStore.ocrMorePending.collectLatest { pending ->
                if (regionOverlayController.isInReadingMode()) {
                    regionOverlayController.updateOcrMorePending(pending)
                }
            }
        }
        scope.launch {
            settingsRepository.settingsFlow.collectLatest { s ->
                regionOverlayController.updateSpeechRate(s.speechRate)
            }
        }
    }

    private fun createHandleOverlay(yFraction: Float, onRight: Boolean) {
        updateDisplayMetrics()

        val view = EdgeHandleView(this).apply {
            setDockedOnRight(onRight)
        }

        val params = WindowManager.LayoutParams(
            view.hitboxWidthPx,
            view.hitboxHeightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = computeEdgeX(view.hitboxWidthPx, onRight)
            y = (screenHeight * yFraction).toInt().coerceIn(dp(72), screenHeight - dp(160))
        }

        attachTouchListener(view, params)

        try {
            windowManager.addView(view, params)
            handleView = view
            layoutParams = params
            AppLogger.i(TAG, "Minimal edge handle attached (onRight=$onRight).")
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to attach minimal edge handle", e)
            stopSelf()
        }
    }

    private fun computeEdgeX(hitboxWidthPx: Int, onRight: Boolean): Int {
        return if (onRight) screenWidth - hitboxWidthPx else 0
    }

    private fun attachTouchListener(view: EdgeHandleView, params: WindowManager.LayoutParams) {
        var initialX = 0
        var initialY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var moved = false
        val touchSlop = dp(14)
        val crossEdgeThreshold = dp(40)

        view.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    moved = false
                    view.setHandlePressed(true)
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                    }
                    if (moved) {
                        // 垂直调整高度时默认贴边滑轨般平稳移动；明显横向拖离边缘时允许拖到对侧吸边
                        params.x = if (abs(dx) >= crossEdgeThreshold) {
                            (initialX + dx).coerceIn(0, screenWidth - view.hitboxWidthPx)
                        } else {
                            initialX
                        }
                        params.y = (initialY + dy).coerceIn(dp(48), screenHeight - dp(110))
                        try {
                            windowManager.updateViewLayout(view, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    view.setHandlePressed(false)
                    if (!moved && event.actionMasked == MotionEvent.ACTION_UP) {
                        try {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        } catch (_: Exception) {
                        }
                        onHandleTapped()
                    } else {
                        snapToNearestEdge(view, params)
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun snapToNearestEdge(view: EdgeHandleView, params: WindowManager.LayoutParams) {
        updateDisplayMetrics()
        val centerX = params.x + view.hitboxWidthPx / 2
        isOnRightEdge = centerX >= screenWidth / 2
        view.setDockedOnRight(isOnRightEdge)
        params.x = computeEdgeX(view.hitboxWidthPx, isOnRightEdge)
        try {
            windowManager.updateViewLayout(view, params)
        } catch (_: Exception) {
        }
        val yFraction = params.y.toFloat() / screenHeight.coerceAtLeast(1).toFloat()
        scope.launch {
            settingsRepository.updateFloatingPosition(yFraction, isOnRightEdge)
        }
    }

    /**
     * 极简单点交互：
     * - 正在识别或朗读中：轻点一下立刻关闭停止，回到微显待机态；
     * - 待机态：轻点一下立刻藏起耳片截屏 → 全屏框选 → 松手自动识别朗读。
     */
    private fun onHandleTapped() {
        val phase = PlaybackStateStore.uiState.value.phase
        if (phase != PlaybackPhase.IDLE || regionOverlayController.isInReadingMode()) {
            if (regionOverlayController.isInReadingMode()) {
                regionOverlayController.dismiss(recycleBitmap = true)
            }
            TtsPlaybackService.stop(this)
            return
        }
        startRegionCapture()
    }

    private fun startRegionCapture(initialDelayMs: Long = 0L) {
        val view = handleView ?: return
        val capturer = screenCapturer
        if (view.visibility != View.VISIBLE || regionOverlayController.isShowing() || captureJob?.isActive == true) {
            return
        }
        if (capturer == null || !capturer.isActive()) {
            requestInPlaceProjectionRenewal()
            return
        }

        captureJob = scope.launch {
            if (initialDelayMs > 0L) {
                delay(initialDelayMs)
            }
            AppLogger.i(TAG, "Edge handle tapped: hiding handle and capturing single screen frame.")
            val settings = settingsRepository.getCurrent()
            view.visibility = View.INVISIBLE
            delay(50L)
            capturer.captureSingleFrame { bitmap ->
                if (handleView == null) {
                    bitmap?.recycle()
                    return@captureSingleFrame
                }
                if (bitmap != null) {
                    startAutoScreenReading(bitmap, settings)
                } else {
                    handleView?.visibility = View.VISIBLE
                    updateHandleAppearance(PlaybackStateStore.uiState.value.phase)
                    if (screenCapturer == null || screenCapturer?.isActive() != true) {
                        requestInPlaceProjectionRenewal()
                    } else {
                        Toast.makeText(this@FloatingTriggerService, "截屏失败，当前页面可能禁止截屏", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    /**
     * 合并后的极简默认流程：
     * - 轻点耳片直接自动截取屏幕中间 80% 黄金阅读区（上下各自动留白 10%、左右微留 1.5%，避开状态栏、App 顶栏与底部输入框/导航栏）；
     * - 立即进入 1:1 静止跟读态并两段式极速开读；若想手动精框局部，点右上角「框选」即可原地切回当前截屏自由拖框。
     */
    private fun startAutoScreenReading(bitmap: Bitmap, settings: com.liweimin.ttsreader.core.UserSettings) {
        val cropLeft = (bitmap.width * AUTO_TRIM_HORIZONTAL_FRACTION).toInt().coerceIn(0, (bitmap.width / 8).coerceAtLeast(0))
        val cropRight = (bitmap.width - cropLeft).coerceIn((cropLeft + 64).coerceAtMost(bitmap.width), bitmap.width)
        val cropWidth = (cropRight - cropLeft).coerceAtLeast(1)
        val cropTop = (bitmap.height * AUTO_TRIM_TOP_FRACTION).toInt().coerceIn(0, (bitmap.height - 64).coerceAtLeast(0))
        val cropBottom = (bitmap.height * (1f - AUTO_TRIM_BOTTOM_FRACTION)).toInt()
            .coerceIn((cropTop + 64).coerceAtMost(bitmap.height), bitmap.height)
        val cropHeight = (cropBottom - cropTop).coerceAtLeast(1)
        val activeRect = Rect(cropLeft, cropTop, cropRight, cropBottom)

        val ocrCrop = try {
            Bitmap.createBitmap(bitmap, cropLeft, cropTop, cropWidth, cropHeight)
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed cropping auto screen reading region", e)
            bitmap.recycle()
            handleView?.visibility = View.VISIBLE
            updateHandleAppearance(PlaybackStateStore.uiState.value.phase)
            return
        }

        if (!settings.enableReadHighlight) {
            if (ocrCrop !== bitmap && !bitmap.isRecycled) {
                bitmap.recycle()
            }
            handleView?.visibility = View.VISIBLE
            updateHandleAppearance(PlaybackStateStore.uiState.value.phase)
            TtsPlaybackService.speakBitmap(
                context = this,
                bitmap = ocrCrop,
                cropLeft = cropLeft,
                cropTop = cropTop,
                trackHighlight = false,
                source = "自动全屏朗读",
            )
            return
        }

        regionOverlayController.show(
            bitmap = bitmap,
            keepFrozenAfterSelection = true,
            highlightTheme = settings.highlightColorTheme,
            initialSpeechRate = settings.speechRate,
            initialActiveRectInBitmap = activeRect,
            onConfirmCrop = { cropped, manualCropLeft, manualCropTop ->
                TtsPlaybackService.speakBitmap(
                    context = this@FloatingTriggerService,
                    bitmap = cropped,
                    cropLeft = manualCropLeft,
                    cropTop = manualCropTop,
                    trackHighlight = true,
                    source = "框选朗读",
                )
            },
            onEnterReadingMode = {
                bringHandleToFrontOverOverlay()
            },
            onTogglePause = {
                TtsPlaybackService.togglePause(this@FloatingTriggerService)
            },
            onTapClause = { idx ->
                TtsPlaybackService.tapClause(this@FloatingTriggerService, idx)
            },
            onSelectSpeechRate = { rate ->
                TtsPlaybackService.setSpeechRateAndResume(this@FloatingTriggerService, rate)
            },
            onSwitchToManualSelect = {
                handleView?.setElevatedOverReadingOverlay(false)
                handleView?.visibility = View.INVISIBLE
                TtsPlaybackService.stop(this@FloatingTriggerService)
            },
            onStopReading = {
                TtsPlaybackService.stop(this@FloatingTriggerService)
            },
            onDismiss = {
                handleView?.setElevatedOverReadingOverlay(false)
                handleView?.visibility = View.VISIBLE
                updateHandleAppearance(PlaybackStateStore.uiState.value.phase)
            },
        )

        TtsPlaybackService.speakBitmap(
            context = this,
            bitmap = ocrCrop,
            cropLeft = cropLeft,
            cropTop = cropTop,
            trackHighlight = true,
            source = "自动全屏朗读",
        )
    }

    private fun requestInPlaceProjectionRenewal() {
        val now = System.currentTimeMillis()
        if (renewInProgress && now - renewLaunchedAtMs < 3500L) {
            return
        }
        renewInProgress = true
        renewLaunchedAtMs = now
        AppLogger.i(TAG, "MediaProjection inactive (e.g. after screen lock); launching in-place renewal dialog.")
        try {
            startActivity(ProjectionRenewActivity.createIntent(this))
        } catch (e: Exception) {
            clearRenewInProgress()
            AppLogger.e(TAG, "Failed to launch in-place renewal activity", e)
            Toast.makeText(this, "无法弹出授权窗，请在设置开启「后台弹出界面」或打开应用开启", Toast.LENGTH_LONG).show()
        }
    }

    /**
     * 进入静止高亮跟读态时，把贴边耳片重新置顶到全屏静止浮层之上：
     * 画面内轻点负责暂停/继续，边缘耳片始终可点并负责彻底停止退出。
     */
    private fun bringHandleToFrontOverOverlay() {
        val view = handleView ?: return
        val params = layoutParams ?: return
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        }
        view.setElevatedOverReadingOverlay(true)
        view.visibility = View.VISIBLE
        params.x = computeEdgeX(view.hitboxWidthPx, isOnRightEdge)
        try {
            windowManager.addView(view, params)
            updateHandleAppearance(PlaybackStateStore.uiState.value.phase)
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed elevating edge handle over reading overlay: ${e.message}")
        }
    }

    private fun updateHandleAppearance(phase: PlaybackPhase) {
        val view = handleView ?: return
        val handleState = when (phase) {
            PlaybackPhase.IDLE -> EdgeHandleState.IDLE
            PlaybackPhase.PREPARING -> EdgeHandleState.PREPARING
            PlaybackPhase.SPEAKING -> EdgeHandleState.SPEAKING
            PlaybackPhase.PAUSED -> EdgeHandleState.PAUSED
        }
        view.setHandleState(handleState)
        view.setDockedOnRight(isOnRightEdge)

        // 待机与朗读全程安静贴边不弹出，不抢视线
        val params = layoutParams
        if (params != null) {
            params.x = computeEdgeX(view.hitboxWidthPx, isOnRightEdge)
            try {
                windowManager.updateViewLayout(view, params)
            } catch (_: Exception) {
            }
        }
    }

    private fun removeHandleOverlay() {
        val view = handleView ?: return
        handleView = null
        layoutParams = null
        try {
            windowManager.removeView(view)
        } catch (_: Exception) {
        }
    }

    private fun updateDisplayMetrics() {
        val metrics = resources.displayMetrics
        screenWidth = metrics.widthPixels
        screenHeight = metrics.heightPixels
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()
    }

    companion object {
        private const val TAG = "EdgeHandle"
        private const val NOTIFICATION_ID = 2002
        private const val AUTO_TRIM_TOP_FRACTION = 0.10f
        private const val AUTO_TRIM_BOTTOM_FRACTION = 0.10f
        private const val AUTO_TRIM_HORIZONTAL_FRACTION = 0.015f
        const val ACTION_START = "com.liweimin.ttsreader.action.FLOATING_START"
        const val ACTION_RENEW_AND_CAPTURE = "com.liweimin.ttsreader.action.FLOATING_RENEW_AND_CAPTURE"
        const val ACTION_STOP = "com.liweimin.ttsreader.action.FLOATING_STOP"
        const val EXTRA_PROJECTION_RESULT_CODE = "extra_projection_result_code"
        const val EXTRA_PROJECTION_DATA = "extra_projection_data"

        @Volatile
        private var renewInProgress: Boolean = false

        @Volatile
        private var renewLaunchedAtMs: Long = 0L

        fun clearRenewInProgress() {
            renewInProgress = false
        }

        fun start(context: Context, resultCode: Int, projectionData: Intent) {
            val intent = Intent(context, FloatingTriggerService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_PROJECTION_RESULT_CODE, resultCode)
                putExtra(EXTRA_PROJECTION_DATA, projectionData)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun renewAndCapture(context: Context, resultCode: Int, projectionData: Intent) {
            val intent = Intent(context, FloatingTriggerService::class.java).apply {
                action = ACTION_RENEW_AND_CAPTURE
                putExtra(EXTRA_PROJECTION_RESULT_CODE, resultCode)
                putExtra(EXTRA_PROJECTION_DATA, projectionData)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            clearRenewInProgress()
            val intent = Intent(context, FloatingTriggerService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
