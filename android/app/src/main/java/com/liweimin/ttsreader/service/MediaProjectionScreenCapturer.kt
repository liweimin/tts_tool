package com.liweimin.ttsreader.service

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import com.liweimin.ttsreader.core.AppLogger

/**
 * 基于 MediaProjection 的按需单帧截屏管理器（彻底替代无障碍服务，免 10 秒安全倒计时）：
 * - 在整个光彩球开启会话期间保持同一个 MediaProjection，连续截屏 50 次 0 弹窗；
 * - 平时待机断开 VirtualDisplay 的 Surface（setSurface(null)），GPU 0 帧渲染，几乎 0 额外耗电；
 * - 仅在用户轻点光彩球的一瞬间临时接通 ImageReader 抓取唯一 1 帧，抓完立即断开并释放 Image 缓冲。
 */
class MediaProjectionScreenCapturer(
    private val context: Context,
    private val onSessionStopped: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val captureThread = HandlerThread("tts-screen-capture").apply { start() }
    private val captureHandler = Handler(captureThread.looper)

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var pulseView: View? = null

    private var width = 0
    private var height = 0
    private var densityDpi = 0

    @Volatile
    private var released = false

    @Volatile
    private var capturing = false

    @Volatile
    private var pendingCallback: ((Bitmap?) -> Unit)? = null

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            AppLogger.i(TAG, "MediaProjection session stopped by system or user.")
            mainHandler.post {
                release()
                onSessionStopped()
            }
        }
    }

    fun start(resultCode: Int, data: Intent): Boolean {
        if (released) return false
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
            ?: return false

        val projection = try {
            manager.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            AppLogger.e(TAG, "getMediaProjection failed", e)
            null
        } ?: return false

        mediaProjection = projection
        projection.registerCallback(projectionCallback, mainHandler)

        val (w, h, dpi) = readRealDisplayMetrics()
        width = w
        height = h
        densityDpi = dpi

        try {
            imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
            // 待机初始不挂载 Surface，做到平时 0 帧渲染、0 额外 GPU 耗电
            virtualDisplay = projection.createVirtualDisplay(
                "TTSReaderCapture",
                width,
                height,
                densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                null,
                null,
                captureHandler,
            )
            AppLogger.i(TAG, "MediaProjection session ready (${width}x${height} @${densityDpi}dpi, idle surface detached).")
            return true
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to create VirtualDisplay", e)
            release()
            return false
        }
    }

    fun isActive(): Boolean = !released && mediaProjection != null && virtualDisplay != null

    /**
     * 按需抓取当前屏幕的一帧画面。必须在悬浮球已隐藏后再调用，确保画面干净无球。
     */
    fun captureSingleFrame(onComplete: (Bitmap?) -> Unit) {
        if (!isActive() || capturing) {
            mainHandler.post { onComplete(null) }
            return
        }
        capturing = true
        pendingCallback = onComplete

        captureHandler.post {
            val vd = virtualDisplay
            if (released || vd == null) {
                finishCapture(null, onComplete)
                return@post
            }

            // 如果发生横竖屏切换，自动同步调整 VirtualDisplay 与 ImageReader 尺寸
            val (curW, curH, curDpi) = readRealDisplayMetrics()
            if (curW != width || curH != height || imageReader == null) {
                width = curW
                height = curH
                densityDpi = curDpi
                try {
                    vd.surface = null
                    imageReader?.close()
                    imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 2)
                    vd.resize(width, height, densityDpi)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Failed resizing capture surface", e)
                    finishCapture(null, onComplete)
                    return@post
                }
            }

            val reader = imageReader
            if (reader == null) {
                finishCapture(null, onComplete)
                return@post
            }

            // 清理可能残留的旧缓冲帧
            drainOldImages(reader)

            var handled = false
            val retryPulseRunnable = Runnable {
                if (handled || released) return@Runnable
                val latest = try {
                    reader.acquireLatestImage()
                } catch (_: Exception) {
                    null
                }
                if (latest != null) {
                    handled = true
                    val bmp = imageToBitmapAndClose(latest)
                    detachSurface(vd, reader)
                    if (bmp != null) {
                        AppLogger.i(TAG, "Captured frame via MediaProjection (retry check): ${bmp.width}x${bmp.height}")
                    }
                    finishCapture(bmp, onComplete)
                    return@Runnable
                }
                // 静止屏幕 / LTPO 1Hz 兜底二次唤醒：触发一次 resize + 像素位微调，强制 SurfaceFlinger 立刻合成提交一帧
                try {
                    vd.resize(width, height, densityDpi)
                } catch (_: Exception) {
                }
                triggerSurfaceFlingerPulse(togglePixel = true)
            }
            val timeoutRunnable = Runnable {
                if (handled) return@Runnable
                captureHandler.removeCallbacks(retryPulseRunnable)
                val fallbackImage = try {
                    reader.acquireLatestImage()
                } catch (_: Exception) {
                    null
                }
                if (fallbackImage != null) {
                    handled = true
                    val bmp = imageToBitmapAndClose(fallbackImage)
                    detachSurface(vd, reader)
                    finishCapture(bmp, onComplete)
                } else {
                    handled = true
                    AppLogger.w(TAG, "MediaProjection single-frame capture timed out.")
                    detachSurface(vd, reader)
                    finishCapture(null, onComplete)
                }
            }

            reader.setOnImageAvailableListener({ r ->
                if (handled || released) {
                    drainOldImages(r)
                    return@setOnImageAvailableListener
                }
                val image = try {
                    r.acquireLatestImage()
                } catch (_: Exception) {
                    null
                } ?: return@setOnImageAvailableListener

                handled = true
                captureHandler.removeCallbacks(retryPulseRunnable)
                captureHandler.removeCallbacks(timeoutRunnable)
                val bitmap = imageToBitmapAndClose(image)
                detachSurface(vd, r)
                if (bitmap != null) {
                    AppLogger.i(TAG, "Captured frame via MediaProjection: ${bitmap.width}x${bitmap.height}")
                }
                finishCapture(bitmap, onComplete)
            }, captureHandler)

            captureHandler.postDelayed(retryPulseRunnable, 350L)
            captureHandler.postDelayed(timeoutRunnable, 1500L)

            try {
                // 瞬间接通 Surface 接收最新一帧，并主动发起 1x1 极微透明合成脉冲，
                // 彻底避免静止阅读页 / LTPO 低刷新率屏幕下 SurfaceFlinger 不出帧导致超时。
                vd.surface = reader.surface
                triggerSurfaceFlingerPulse(togglePixel = false)
            } catch (e: Exception) {
                handled = true
                captureHandler.removeCallbacks(retryPulseRunnable)
                captureHandler.removeCallbacks(timeoutRunnable)
                reader.setOnImageAvailableListener(null, null)
                AppLogger.e(TAG, "Failed attaching ImageReader surface to VirtualDisplay", e)
                finishCapture(null, onComplete)
            }
        }
    }

    private fun detachSurface(vd: VirtualDisplay, reader: ImageReader) {
        try {
            reader.setOnImageAvailableListener(null, null)
        } catch (_: Exception) {
        }
        try {
            vd.surface = null
        } catch (_: Exception) {
        }
        drainOldImages(reader)
    }

    private fun drainOldImages(reader: ImageReader) {
        while (true) {
            val img = try {
                reader.acquireNextImage()
            } catch (_: Exception) {
                null
            } ?: break
            try {
                img.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun imageToBitmapAndClose(image: Image): Bitmap? {
        return try {
            val plane = image.planes.firstOrNull() ?: return null
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val imgW = image.width
            val imgH = image.height
            val rowPadding = rowStride - pixelStride * imgW
            val paddedWidth = imgW + rowPadding / pixelStride

            val fullBitmap = Bitmap.createBitmap(paddedWidth, imgH, Bitmap.Config.ARGB_8888)
            fullBitmap.copyPixelsFromBuffer(buffer)

            if (paddedWidth == imgW) {
                fullBitmap
            } else {
                val cropped = Bitmap.createBitmap(fullBitmap, 0, 0, imgW, imgH)
                fullBitmap.recycle()
                cropped
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed converting Image to Bitmap", e)
            null
        } finally {
            try {
                image.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun finishCapture(bitmap: Bitmap?, onComplete: (Bitmap?) -> Unit) {
        capturing = false
        val cb = if (pendingCallback === onComplete) {
            pendingCallback = null
            onComplete
        } else {
            null
        }
        mainHandler.post {
            removeSurfaceFlingerPulseOnMain()
            if (cb != null) {
                cb(bitmap)
            } else if (bitmap != null && !bitmap.isRecycled) {
                bitmap.recycle()
            }
        }
    }

    /**
     * 在屏幕左上角瞬时挂一个 1x1 极微不可见像素层（alpha=1/255，肉眼完全不可见），
     * 强制 SurfaceFlinger 在静止画面 / LTPO 1Hz 省电态下立刻完成一次真实合成提交，
     * 截到帧后立即移除，彻底消除静止阅读页点击耳片后 VirtualDisplay 等帧超时的问题。
     */
    private fun triggerSurfaceFlingerPulse(togglePixel: Boolean) {
        mainHandler.post {
            if (released || !capturing) {
                removeSurfaceFlingerPulseOnMain()
                return@post
            }
            if (!Settings.canDrawOverlays(context)) return@post
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return@post
            try {
                val existing = pulseView
                if (existing == null) {
                    val v = View(context).apply {
                        setBackgroundColor(Color.argb(1, 0, 0, 0))
                    }
                    val lp = WindowManager.LayoutParams(
                        1,
                        1,
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                        PixelFormat.TRANSLUCENT,
                    ).apply {
                        gravity = Gravity.TOP or Gravity.START
                        x = 0
                        y = 0
                    }
                    wm.addView(v, lp)
                    pulseView = v
                } else {
                    existing.setBackgroundColor(
                        if (togglePixel) Color.argb(2, 1, 1, 1) else Color.argb(1, 0, 0, 0),
                    )
                    existing.invalidate()
                    val lp = existing.layoutParams as? WindowManager.LayoutParams
                    if (lp != null) {
                        lp.x = if (togglePixel) 1 else 0
                        wm.updateViewLayout(existing, lp)
                    }
                }
            } catch (e: Exception) {
                AppLogger.w(TAG, "SurfaceFlinger pulse skipped: ${e.message}")
            }
        }
    }

    private fun removeSurfaceFlingerPulseOnMain() {
        val v = pulseView ?: return
        pulseView = null
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager ?: return
        try {
            wm.removeViewImmediate(v)
        } catch (_: Exception) {
            try {
                wm.removeView(v)
            } catch (_: Exception) {
            }
        }
    }

    private fun readRealDisplayMetrics(): Triple<Int, Int, Int> {
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val dpi = context.resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.maximumWindowMetrics.bounds
            Triple(bounds.width().coerceAtLeast(1), bounds.height().coerceAtLeast(1), dpi)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(metrics)
            Triple(metrics.widthPixels.coerceAtLeast(1), metrics.heightPixels.coerceAtLeast(1), metrics.densityDpi)
        }
    }

    fun release() {
        if (released) return
        released = true
        capturing = false
        val orphanedCallback = pendingCallback
        pendingCallback = null
        mainHandler.post {
            removeSurfaceFlingerPulseOnMain()
            orphanedCallback?.invoke(null)
        }

        val vd = virtualDisplay
        virtualDisplay = null
        val reader = imageReader
        imageReader = null
        val mp = mediaProjection
        mediaProjection = null

        captureHandler.post {
            try {
                reader?.setOnImageAvailableListener(null, null)
            } catch (_: Exception) {
            }
            try {
                vd?.surface = null
            } catch (_: Exception) {
            }
            try {
                vd?.release()
            } catch (_: Exception) {
            }
            try {
                reader?.close()
            } catch (_: Exception) {
            }
            try {
                mp?.unregisterCallback(projectionCallback)
            } catch (_: Exception) {
            }
            try {
                mp?.stop()
            } catch (_: Exception) {
            }
            try {
                captureThread.quitSafely()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "ScreenCaptureMP"
    }
}
