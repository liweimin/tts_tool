package com.liweimin.ttsreader.service

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.widget.Toast
import com.liweimin.ttsreader.BuildConfig
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.trigger.ProcessTextActivity
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 无障碍服务：
 * - 仅在用户主动长按悬浮球或点击「框选识字」磁贴时，调用官方 takeScreenshot() 获取一帧内存画面；
 * - Paddle 版根据当前选区显示「读选区」，用户点击后交给朗读服务。
 */
class ScreenCaptureAccessibilityService : AccessibilityService() {
    private var selectionOverlay: SelectionReadOverlay? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        if (BuildConfig.PADDLE_OCR) {
            selectionOverlay?.dismiss()
            selectionOverlay = SelectionReadOverlay(this, ::speakSelectedText)
        }
        activeService.value = this
        AppLogger.i(TAG, "ScreenCaptureAccessibilityService connected.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null) selectionOverlay?.onEvent(event)
    }

    override fun onInterrupt() {
        selectionOverlay?.dismiss()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        selectionOverlay?.dismiss()
        markDisconnected()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        selectionOverlay?.dismiss()
        selectionOverlay = null
        markDisconnected()
        super.onDestroy()
    }

    private fun markDisconnected() {
        if (activeService.compareAndSet(this, null)) {
            AppLogger.i(TAG, "ScreenCaptureAccessibilityService disconnected.")
        }
    }

    private fun speakSelectedText(text: String) {
        try {
            TtsPlaybackService.speak(this, text, source = "划词朗读")
        } catch (e: RuntimeException) {
            AppLogger.w(TAG, "Direct selection playback start failed", e)
            // Reuse the existing translucent text-action activity on Android builds
            // that require a visible activity to start the playback service.
            val intent = Intent(this, ProcessTextActivity::class.java).apply {
                action = Intent.ACTION_PROCESS_TEXT
                putExtra(Intent.EXTRA_PROCESS_TEXT, text)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
            try {
                startActivity(intent)
            } catch (launchError: RuntimeException) {
                AppLogger.w(TAG, "Could not launch selection playback", launchError)
                Toast.makeText(this, "无法启动划词朗读", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun captureScreenToMemory(onComplete: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            AppLogger.w(TAG, "takeScreenshot requires Android 11 (API 30+).")
            onComplete(null)
            return
        }

        selectionOverlay?.dismiss()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        try {
                            val hwBitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            if (hwBitmap == null) {
                                AppLogger.w(TAG, "wrapHardwareBuffer returned null.")
                                onComplete(null)
                                return
                            }
                            // 拷贝为软件 ARGB_8888 Bitmap 以便裁剪与 ML Kit 离线识别，随即释放硬件缓冲
                            val softBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                            hwBitmap.recycle()
                            AppLogger.i(TAG, "Captured screen in memory: ${softBitmap.width}x${softBitmap.height}")
                            onComplete(softBitmap)
                        } catch (e: Exception) {
                            AppLogger.e(TAG, "Failed converting screenshot hardware buffer", e)
                            onComplete(null)
                        } finally {
                            buffer.close()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        AppLogger.w(TAG, "takeScreenshot failed with errorCode=$errorCode")
                        onComplete(null)
                    }
                },
            )
        } catch (e: Exception) {
            AppLogger.e(TAG, "takeScreenshot threw exception", e)
            onComplete(null)
        }
    }

    companion object {
        private const val TAG = "ScreenCaptureA11y"

        private val activeService = MutableStateFlow<ScreenCaptureAccessibilityService?>(null)
        val instance: ScreenCaptureAccessibilityService? get() = activeService.value

        suspend fun awaitConnection(): ScreenCaptureAccessibilityService? = withTimeoutOrNull(2_000L) {
            activeService.filterNotNull().first()
        }
    }
}
