package com.liweimin.ttsreader.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.liweimin.ttsreader.BuildConfig
import com.liweimin.ttsreader.R
import com.liweimin.ttsreader.TtsReaderApp
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.core.SettingsRepository
import com.liweimin.ttsreader.trigger.ClipboardReadActivity
import com.liweimin.ttsreader.ui.MainActivity
import com.liweimin.ttsreader.ui.XiaomiPermissionHelper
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
 * 贴边悬浮朗读球：
 * - 轻点一下：读取剪贴板开播（朗读中轻点即停）；
 * - 原地长按 0.36 秒（微震动）：自动藏球静默截屏 → 框选文字 → 松手后离线 OCR 朗读；
 * - 按住直接拖动：上下移位并自动吸边；
 * - 支持「待机半隐身贴边」，平时缩进边缘降低存在感，系统截屏时不突兀。
 */
class FloatingTriggerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private lateinit var settingsRepository: SettingsRepository
    private lateinit var regionOverlayController: RegionOverlayController

    private var rootContainer: FocusAwareLinearLayout? = null
    private var mainBubble: TextView? = null
    private var readNewButton: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    private var waitingForClipboardFocus = false
    private var fallbackRunnable: Runnable? = null
    private var captureStartJob: Job? = null

    private var screenWidth = 1080
    private var screenHeight = 2400
    private var isOnRightEdge = true
    private var halfHideEnabled = true
    private var tapToSelect = false

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        settingsRepository = SettingsRepository(applicationContext)
        regionOverlayController = RegionOverlayController(this, windowManager)
        updateDisplayMetrics()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }

        if (!Settings.canDrawOverlays(this)) {
            AppLogger.w(TAG, "Overlay permission missing, cannot start floating button.")
            PlaybackStateStore.setFloatingRunning(false)
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundSafely()

        if (rootContainer == null) {
            scope.launch {
                val settings = settingsRepository.getCurrent()
                isOnRightEdge = settings.floatingButtonOnRight
                halfHideEnabled = settings.floatingHalfHide
                tapToSelect = BuildConfig.PADDLE_OCR && settings.floatingTapToSelect
                createFloatingOverlay(settings.floatingButtonYFraction, settings.floatingButtonOnRight)
                PlaybackStateStore.setFloatingRunning(true)
                observeStates()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        cancelPendingFocusRead()
        regionOverlayController.dismiss(recycleBitmap = true)
        mainHandler.removeCallbacksAndMessages(null)
        removeFloatingOverlay()
        PlaybackStateStore.setFloatingRunning(false)
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundSafely() {
        val openAppIntent = PendingIntent.getActivity(
            this,
            200,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            201,
            Intent(this, FloatingTriggerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification: Notification = NotificationCompat.Builder(this, TtsReaderApp.CHANNEL_FLOATING)
            .setSmallIcon(R.drawable.ic_tile_read)
            .setContentTitle("悬浮朗读按钮运行中")
            .setContentText("长按框选屏幕文字")
            .setContentIntent(openAppIntent)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .addAction(0, "关闭悬浮球", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun observeStates() {
        scope.launch {
            PlaybackStateStore.uiState.collectLatest { state ->
                updateBubbleAppearance(state.phase)
            }
        }
        scope.launch {
            settingsRepository.settingsFlow.collectLatest { settings ->
                halfHideEnabled = settings.floatingHalfHide
                tapToSelect = BuildConfig.PADDLE_OCR && settings.floatingTapToSelect
                updateBubbleAppearance(PlaybackStateStore.uiState.value.phase)
            }
        }
    }

    private fun createFloatingOverlay(yFraction: Float, onRight: Boolean) {
        updateDisplayMetrics()
        val bubbleSizePx = dp(46)
        val smallBtnPx = dp(36)

        val container = FocusAwareLinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            onFocusCallback = { hasFocus ->
                if (hasFocus && waitingForClipboardFocus) {
                    handleFocusedClipboardRead()
                }
            }
        }

        val readNew = TextView(this).apply {
            text = "新"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            gravity = Gravity.CENTER
            visibility = View.GONE
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#DD1E3A5F"))
                setStroke(dp(1), Color.parseColor("#884FC3F7"))
            }
            setOnClickListener {
                requestClipboardReadAndSpeak()
            }
        }

        val bubble = TextView(this).apply {
            text = if (tapToSelect) "框" else "读"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            background = buildBubbleBackground(active = false)
            alpha = if (halfHideEnabled) 0.44f else 0.68f
        }

        val smallParams = LinearLayout.LayoutParams(smallBtnPx, smallBtnPx).apply {
            marginEnd = dp(6)
        }
        val bubbleParams = LinearLayout.LayoutParams(bubbleSizePx, bubbleSizePx)

        container.addView(readNew, smallParams)
        container.addView(bubble, bubbleParams)

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = computeEdgeX(bubbleSizePx, onRight, isIdle = true)
            y = (screenHeight * yFraction).toInt().coerceIn(dp(80), screenHeight - dp(160))
        }

        attachGestureTouchListener(bubble, params)

        try {
            windowManager.addView(container, params)
            rootContainer = container
            mainBubble = bubble
            readNewButton = readNew
            layoutParams = params
            AppLogger.i(TAG, "Floating trigger overlay attached (halfHide=$halfHideEnabled).")
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to attach floating overlay", e)
            stopSelf()
        }
    }

    private fun computeEdgeX(viewWidth: Int, onRight: Boolean, isIdle: Boolean): Int {
        return if (isIdle && halfHideEnabled) {
            // 待机半隐身贴边：缩进屏幕边缘约 42%，存在感极低且仍易单指点中
            val hideOffset = (viewWidth * 0.42f).toInt()
            if (onRight) screenWidth - viewWidth + hideOffset else -hideOffset
        } else {
            if (onRight) screenWidth - viewWidth - dp(6) else dp(6)
        }
    }

    private fun attachGestureTouchListener(
        target: View,
        params: WindowManager.LayoutParams,
    ) {
        var initialX = 0
        var initialY = 0
        var touchStartX = 0f
        var touchStartY = 0f
        var moved = false
        var longPressTriggered = false
        val touchSlop = dp(16)

        val longPressRunnable = Runnable {
            if (!moved) {
                longPressTriggered = true
                performHapticTick()
                captureScreenRegion()
            }
        }

        target.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    moved = false
                    longPressTriggered = false
                    mainHandler.removeCallbacks(longPressRunnable)
                    mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                    // 触摸瞬间微微提亮，提供顺手反馈
                    mainBubble?.alpha = 0.92f
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    if (longPressTriggered) return@setOnTouchListener true
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    if (!moved && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        moved = true
                        mainHandler.removeCallbacks(longPressRunnable)
                    }
                    if (moved) {
                        params.x = (initialX + dx).coerceIn(-dp(20), screenWidth - dp(26))
                        params.y = (initialY + dy).coerceIn(dp(48), screenHeight - dp(100))
                        try {
                            windowManager.updateViewLayout(rootContainer, params)
                        } catch (_: Exception) {
                        }
                    }
                    true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    mainHandler.removeCallbacks(longPressRunnable)
                    if (longPressTriggered) {
                        return@setOnTouchListener true
                    }
                    if (!moved && event.actionMasked == MotionEvent.ACTION_UP) {
                        onMainBubbleClicked()
                    } else {
                        snapToNearestEdge(params)
                    }
                    true
                }

                else -> false
            }
        }
    }

    private fun snapToNearestEdge(params: WindowManager.LayoutParams) {
        updateDisplayMetrics()
        val isIdle = PlaybackStateStore.uiState.value.phase == PlaybackPhase.IDLE
        val viewWidth = if (isIdle) dp(46) else dp(36 + 6 + 46)
        val centerX = params.x + viewWidth / 2
        isOnRightEdge = centerX >= screenWidth / 2
        params.x = computeEdgeX(viewWidth, isOnRightEdge, isIdle)
        mainBubble?.alpha = when {
            !isIdle -> 0.94f
            halfHideEnabled -> 0.44f
            else -> 0.65f
        }
        try {
            windowManager.updateViewLayout(rootContainer, params)
        } catch (_: Exception) {
        }
        val yFraction = params.y.toFloat() / screenHeight.coerceAtLeast(1).toFloat()
        scope.launch {
            settingsRepository.updateFloatingPosition(yFraction, isOnRightEdge)
        }
    }

    private fun onMainBubbleClicked() {
        val phase = PlaybackStateStore.uiState.value.phase
        if (phase == PlaybackPhase.SPEAKING || phase == PlaybackPhase.PREPARING || phase == PlaybackPhase.PAUSED) {
            TtsPlaybackService.stop(this)
        } else if (tapToSelect) {
            captureScreenRegion()
        } else {
            requestClipboardReadAndSpeak()
        }
    }

    /**
     * 隐藏悬浮球并静默截屏，在全屏悬浮窗中框选文字，松手后自动朗读。
     */
    private fun captureScreenRegion() {
        if (rootContainer?.visibility != View.VISIBLE || regionOverlayController.isShowing() ||
            captureStartJob?.isActive == true
        ) return

        captureStartJob = scope.launch {
            val a11y = XiaomiPermissionHelper.screenCaptureServiceOrPrompt(this@FloatingTriggerService)
            if (a11y == null) {
                updateBubbleAppearance(PlaybackStateStore.uiState.value.phase)
                return@launch
            }

            AppLogger.i(TAG, "Hiding floating button and capturing screen for region OCR.")
            rootContainer?.visibility = View.INVISIBLE
            delay(90L)
            captureRegion(a11y)
        }
    }

    private fun captureRegion(a11y: ScreenCaptureAccessibilityService) {
        a11y.captureScreenToMemory { bitmap ->
            if (rootContainer == null) {
                bitmap?.recycle()
                return@captureScreenToMemory
            }
            if (bitmap != null) {
                regionOverlayController.show(
                    bitmap = bitmap,
                    onConfirmCrop = { cropped ->
                        TtsPlaybackService.speakBitmap(this, cropped, source = "框选识字")
                    },
                    onDismiss = {
                        rootContainer?.visibility = View.VISIBLE
                        updateBubbleAppearance(PlaybackStateStore.uiState.value.phase)
                    },
                )
            } else {
                rootContainer?.visibility = View.VISIBLE
                updateBubbleAppearance(PlaybackStateStore.uiState.value.phase)
                Toast.makeText(this, "截屏失败，当前页面可能禁止截屏", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun requestClipboardReadAndSpeak() {
        val container = rootContainer
        val params = layoutParams
        if (container == null || params == null) {
            launchFallbackClipboardActivity()
            return
        }

        cancelPendingFocusRead()
        waitingForClipboardFocus = true
        mainBubble?.apply {
            text = "…"
            background = buildBubbleBackground(active = true)
            alpha = 0.94f
        }
        // 立刻完全弹出，不缩边
        val width = container.width.takeIf { it > 0 } ?: dp(46)
        params.x = computeEdgeX(width, isOnRightEdge, isIdle = false)

        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        try {
            windowManager.updateViewLayout(container, params)
            container.requestFocus()
        } catch (e: Exception) {
            AppLogger.w(TAG, "Direct focus update failed, falling back to transparent activity", e)
            waitingForClipboardFocus = false
            launchFallbackClipboardActivity()
            return
        }

        val fallback = Runnable {
            if (waitingForClipboardFocus) {
                waitingForClipboardFocus = false
                restoreNonFocusableFlag()
                AppLogger.i(TAG, "Direct overlay focus timed out, using transparent clipboard activity fallback.")
                launchFallbackClipboardActivity()
            }
        }
        fallbackRunnable = fallback
        mainHandler.postDelayed(fallback, 100L)
    }

    private fun handleFocusedClipboardRead() {
        waitingForClipboardFocus = false
        fallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        fallbackRunnable = null

        val clipText = readClipboardTextSafe()
        restoreNonFocusableFlag()

        if (!clipText.isNullOrBlank()) {
            AppLogger.i(TAG, "Read ${clipText.length} chars directly from clipboard via overlay focus.")
            TtsPlaybackService.speak(this, clipText, source = "悬浮球剪贴板")
        } else {
            updateBubbleAppearance(PlaybackStateStore.uiState.value.phase)
            Toast.makeText(this, "剪贴板里还没有文字，先复制一段话吧", Toast.LENGTH_SHORT).show()
        }
    }

    private fun restoreNonFocusableFlag() {
        val container = rootContainer ?: return
        val params = layoutParams ?: return
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        try {
            windowManager.updateViewLayout(container, params)
        } catch (_: Exception) {
        }
    }

    private fun cancelPendingFocusRead() {
        waitingForClipboardFocus = false
        fallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        fallbackRunnable = null
        restoreNonFocusableFlag()
    }

    private fun readClipboardTextSafe(): String? {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = cm.primaryClip ?: return null
            if (clip.itemCount == 0) return null
            clip.getItemAt(0).coerceToText(this)?.toString()?.trim()
        } catch (e: Exception) {
            AppLogger.w(TAG, "Failed reading clipboard", e)
            null
        }
    }

    private fun launchFallbackClipboardActivity() {
        try {
            val intent = Intent(this, ClipboardReadActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            startActivity(intent)
        } catch (e: Exception) {
            AppLogger.w(TAG, "Fallback ClipboardReadActivity blocked by system", e)
            updateBubbleAppearance(PlaybackStateStore.uiState.value.phase)
            Toast.makeText(this, "读取剪贴板受限，请在小米设置中开启「后台弹出界面」", Toast.LENGTH_LONG).show()
        }
    }

    private fun updateBubbleAppearance(phase: PlaybackPhase) {
        val bubble = mainBubble ?: return
        val readNew = readNewButton ?: return
        val isActive = phase != PlaybackPhase.IDLE

        bubble.text = when (phase) {
            PlaybackPhase.IDLE -> if (tapToSelect) "框" else "读"
            PlaybackPhase.PREPARING -> "…"
            PlaybackPhase.SPEAKING -> "停"
            PlaybackPhase.PAUSED -> "停"
        }
        bubble.background = buildBubbleBackground(active = isActive)
        bubble.alpha = when {
            isActive -> 0.94f
            halfHideEnabled -> 0.44f
            else -> 0.65f
        }
        readNew.visibility = if (isActive) View.VISIBLE else View.GONE

        val params = layoutParams
        if (params != null) {
            val expectedWidth = if (isActive) dp(36 + 6 + 46) else dp(46)
            params.x = computeEdgeX(expectedWidth, isOnRightEdge, isIdle = !isActive)
            try {
                windowManager.updateViewLayout(rootContainer, params)
            } catch (_: Exception) {
            }
        }
    }

    private fun performHapticTick() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(VibrationEffect.createOneShot(35L, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (_: Exception) {
        }
    }

    private fun buildBubbleBackground(active: Boolean): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (active) {
                setColor(Color.parseColor("#EE0288D1"))
                setStroke(dp(2), Color.parseColor("#FFB3E5FC"))
            } else {
                setColor(Color.parseColor("#CC162438"))
                setStroke(dp(1), Color.parseColor("#994FC3F7"))
            }
        }
    }

    private fun removeFloatingOverlay() {
        val container = rootContainer ?: return
        rootContainer = null
        mainBubble = null
        readNewButton = null
        layoutParams = null
        try {
            windowManager.removeView(container)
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

    private class FocusAwareLinearLayout(context: Context) : LinearLayout(context) {
        var onFocusCallback: ((Boolean) -> Unit)? = null

        override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
            super.onWindowFocusChanged(hasWindowFocus)
            onFocusCallback?.invoke(hasWindowFocus)
        }
    }

    companion object {
        private const val TAG = "FloatingTrigger"
        private const val NOTIFICATION_ID = 2002
        private const val LONG_PRESS_MS = 360L
        const val ACTION_START = "com.liweimin.ttsreader.action.FLOATING_START"
        const val ACTION_STOP = "com.liweimin.ttsreader.action.FLOATING_STOP"

        fun start(context: Context) {
            val intent = Intent(context, FloatingTriggerService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, FloatingTriggerService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
