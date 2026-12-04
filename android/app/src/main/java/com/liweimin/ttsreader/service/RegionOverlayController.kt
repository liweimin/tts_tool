package com.liweimin.ttsreader.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.os.Build
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.core.HighlightColorTheme
import com.liweimin.ttsreader.core.TextBox
import com.liweimin.ttsreader.ui.RegionSelectionLayout

/**
 * 全屏截屏悬浮层控制器：
 * - 框选阶段展示截屏画面供用户拖动选区；
 * - 若开启「朗读时静止画面并高亮跟读」，松手后保持画面静止并实时绘制当前朗读短句高亮；
 * - 轻点屏幕任意位置、返回手势或朗读结束时自动关闭并释放截屏 Bitmap。
 */
class RegionOverlayController(
    private val context: Context,
    private val windowManager: WindowManager,
) {
    private var overlayRoot: FrameLayout? = null
    private var selectionLayout: RegionSelectionLayout? = null
    private var currentBitmap: Bitmap? = null
    private var onDismissCallback: (() -> Unit)? = null
    private var onStopReadingCallback: (() -> Unit)? = null
    private var readingMode: Boolean = false

    fun isShowing(): Boolean = overlayRoot != null

    fun isInReadingMode(): Boolean = overlayRoot != null && readingMode

    fun show(
        bitmap: Bitmap,
        keepFrozenAfterSelection: Boolean,
        highlightTheme: HighlightColorTheme,
        onConfirmCrop: (cropped: Bitmap, cropLeft: Int, cropTop: Int) -> Unit,
        onEnterReadingMode: () -> Unit,
        onTogglePause: () -> Unit,
        onStopReading: () -> Unit,
        onDismiss: () -> Unit,
    ) {
        dismiss()
        currentBitmap = bitmap
        onDismissCallback = onDismiss
        onStopReadingCallback = onStopReading
        readingMode = false

        lateinit var layout: RegionSelectionLayout
        layout = RegionSelectionLayout(
            context = context,
            screenBitmap = bitmap,
            highlightTheme = highlightTheme,
            onSelection = { cropped, cropLeft, cropTop ->
                if (keepFrozenAfterSelection) {
                    // 若用户框选了精确全屏，Bitmap.createBitmap 可能直接返回原 screenBitmap；
                    // 此时复制一份独立副本给 OCR，确保 OCR 回收不影响正在显示的静止背景图。
                    val ocrBitmap = if (cropped === bitmap) {
                        cropped.copy(cropped.config ?: Bitmap.Config.ARGB_8888, false)
                    } else {
                        cropped
                    }
                    readingMode = true
                    layout.enterReadingMode()
                    onConfirmCrop(ocrBitmap, cropLeft, cropTop)
                    onEnterReadingMode()
                } else {
                    // 未开启静止高亮：沿用原有行为，松手即关闭遮罩，把选区交给后台朗读
                    dismiss(recycleBitmap = cropped !== bitmap)
                    onConfirmCrop(cropped, cropLeft, cropTop)
                }
            },
            onCancel = { dismiss(recycleBitmap = true) },
            onTogglePause = {
                if (readingMode) {
                    onTogglePause()
                }
            },
        )

        val root = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    if (readingMode) {
                        stopReadingAndDismiss()
                    } else {
                        dismiss(recycleBitmap = true)
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            isFocusable = true
            isFocusableInTouchMode = true
            addView(
                layout,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ),
            )
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_FULLSCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        try {
            windowManager.addView(root, params)
            overlayRoot = root
            selectionLayout = layout
            root.requestFocus()
            AppLogger.i(TAG, "Full-screen region selection overlay shown (frozenHighlight=$keepFrozenAfterSelection).")
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to show region selection overlay", e)
            dismiss()
            Toast.makeText(context, "无法弹出框选蒙层，请检查悬浮窗权限", Toast.LENGTH_SHORT).show()
        }
    }

    fun updateReadingHighlight(boxes: List<TextBox>) {
        if (!readingMode) return
        selectionLayout?.updateHighlightBoxes(boxes)
    }

    fun updateReadingStatus(phase: PlaybackPhase, statusText: String) {
        if (!readingMode) return
        selectionLayout?.updateReadingStatus(phase, statusText)
    }

    private fun stopReadingAndDismiss() {
        val stopCb = onStopReadingCallback
        dismiss(recycleBitmap = true)
        stopCb?.invoke()
    }

    fun dismiss(recycleBitmap: Boolean = true) {
        readingMode = false
        selectionLayout = null
        onStopReadingCallback = null

        val root = overlayRoot
        overlayRoot = null
        if (root != null) {
            try {
                windowManager.removeView(root)
            } catch (_: Exception) {
            }
        }
        val bitmap = currentBitmap
        currentBitmap = null
        if (recycleBitmap && bitmap != null && !bitmap.isRecycled) {
            bitmap.recycle()
        }
        val callback = onDismissCallback
        onDismissCallback = null
        callback?.invoke()
    }

    companion object {
        private const val TAG = "RegionOverlay"
    }
}
