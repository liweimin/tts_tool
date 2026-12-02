package com.liweimin.ttsreader.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.os.Build
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import com.liweimin.ttsreader.core.AppLogger

/**
 * 轻量无障碍截屏服务（Android 11+）：
 * - 仅在用户主动长按悬浮球或点击「框选识字」磁贴时，调用官方 takeScreenshot() 获取一帧内存画面；
 * - 全程不写入手机相册、不弹系统录屏确认窗、不上传任何内容。
 */
class ScreenCaptureAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        AppLogger.i(TAG, "ScreenCaptureAccessibilityService connected.")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 仅按需截屏，不监听或收集任何界面内容
    }

    override fun onInterrupt() {
        // No-op
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        AppLogger.i(TAG, "ScreenCaptureAccessibilityService disconnected.")
        super.onDestroy()
    }

    fun captureScreenToMemory(onComplete: (Bitmap?) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            AppLogger.w(TAG, "takeScreenshot requires Android 11 (API 30+).")
            onComplete(null)
            return
        }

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

        @Volatile
        var instance: ScreenCaptureAccessibilityService? = null
            private set

        fun isRunning(): Boolean = instance != null
    }
}
