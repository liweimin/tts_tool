package com.liweimin.ttsreader.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Build
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.Toast
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.core.HighlightColorTheme
import com.liweimin.ttsreader.core.InteractiveClause
import com.liweimin.ttsreader.core.TextBox
import com.liweimin.ttsreader.ui.RegionSelectionLayout

/**
 * 全屏截屏悬浮层控制器：
 * - 移除 FLAG_FULLSCREEN 并设置 fitInsetsTypes = 0，使静止画面与底层真实屏幕 1:1 像素重合（退出零抖动、不触发小米全屏手势拦截）；
 * - 框选松手后原地保持画面静止，实时绘制短句高亮并支持分区暂停/「指哪读哪」双模式点读；
 * - 返回手势、底部上滑回桌面、切多任务或息屏时自动彻底停止并释放截屏 Bitmap。
 */
class RegionOverlayController(
    private val context: Context,
    private val windowManager: WindowManager,
) {
    private var overlayRoot: FrameLayout? = null
    private var overlayLayoutParams: WindowManager.LayoutParams? = null
    private var selectionLayout: RegionSelectionLayout? = null
    private var currentBitmap: Bitmap? = null
    private var onDismissCallback: (() -> Unit)? = null
    private var onStopReadingCallback: (() -> Unit)? = null
    private var readingMode: Boolean = false
    private var keepScreenOnApplied: Boolean = false

    fun isShowing(): Boolean = overlayRoot != null

    fun isInReadingMode(): Boolean = overlayRoot != null && readingMode

    fun show(
        bitmap: Bitmap,
        keepFrozenAfterSelection: Boolean,
        highlightTheme: HighlightColorTheme,
        initialSpeechRate: Float = 1.05f,
        initialActiveRectInBitmap: Rect? = null,
        onConfirmCrop: (cropped: Bitmap, cropLeft: Int, cropTop: Int) -> Unit,
        onEnterReadingMode: () -> Unit,
        onTogglePause: () -> Unit,
        onTapClause: (Int) -> Unit,
        onSelectSpeechRate: (Float) -> Unit = {},
        onSwitchToManualSelect: () -> Unit = {},
        onStopReading: () -> Unit,
        onDismiss: () -> Unit,
    ) {
        dismiss()
        currentBitmap = bitmap
        onDismissCallback = onDismiss
        onStopReadingCallback = onStopReading
        readingMode = initialActiveRectInBitmap != null

        lateinit var layout: RegionSelectionLayout
        layout = RegionSelectionLayout(
            context = context,
            screenBitmap = bitmap,
            highlightTheme = highlightTheme,
            initialSpeechRate = initialSpeechRate,
            initialActiveRectInBitmap = initialActiveRectInBitmap,
            onSelection = { cropped, cropLeft, cropTop ->
                if (keepFrozenAfterSelection) {
                    val ocrBitmap = if (cropped === bitmap) {
                        cropped.copy(cropped.config ?: Bitmap.Config.ARGB_8888, false)
                    } else {
                        cropped
                    }
                    readingMode = true
                    layout.enterReadingMode()
                    setKeepScreenOn(true)
                    onConfirmCrop(ocrBitmap, cropLeft, cropTop)
                    onEnterReadingMode()
                } else {
                    dismiss(recycleBitmap = cropped !== bitmap)
                    onConfirmCrop(cropped, cropLeft, cropTop)
                }
            },
            onCancel = { dismiss(recycleBitmap = true) },
            onTogglePause = {
                if (readingMode) onTogglePause()
            },
            onTapClause = { idx ->
                if (readingMode) onTapClause(idx)
            },
            onSelectSpeechRate = { rate ->
                if (readingMode) onSelectSpeechRate(rate)
            },
            onSwitchToManualSelect = {
                if (readingMode) {
                    // 先把 readingMode 切为 false 再通知停止朗读，防止收到 IDLE 状态时误关闭当前静止截屏浮层
                    readingMode = false
                    setKeepScreenOn(false)
                    layout.switchToManualSelectionMode()
                    onSwitchToManualSelect()
                }
            },
            onStopReading = { stopReadingAndDismiss() },
        )

        var gainedFocusOnce = false
        val root = object : FrameLayout(context) {
            private val focusLostCheck = Runnable {
                if (readingMode && !hasWindowFocus()) {
                    AppLogger.i(TAG, "Reading overlay lost window focus (e.g. Home/Recents); stopping and dismissing.")
                    stopReadingAndDismiss()
                }
            }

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

            override fun onWindowFocusChanged(hasWindowFocus: Boolean) {
                super.onWindowFocusChanged(hasWindowFocus)
                removeCallbacks(focusLostCheck)
                if (hasWindowFocus) {
                    gainedFocusOnce = true
                } else if (gainedFocusOnce && readingMode) {
                    postDelayed(focusLostCheck, 180L)
                }
            }

            override fun onDetachedFromWindow() {
                removeCallbacks(focusLostCheck)
                super.onDetachedFromWindow()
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

        val initialKeepScreenOn = initialActiveRectInBitmap != null
        val baseFlags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            if (initialKeepScreenOn) WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON else 0
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            baseFlags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // 清空默认系统栏避让，彻底铺满真实物理屏幕（从状态栏顶到导航条底），消除退出时的纵向抖动与双导航栏
                fitInsetsTypes = 0
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }

        try {
            root.keepScreenOn = initialKeepScreenOn
            windowManager.addView(root, params)
            overlayRoot = root
            overlayLayoutParams = params
            selectionLayout = layout
            keepScreenOnApplied = initialKeepScreenOn
            root.requestFocus()
            AppLogger.i(
                TAG,
                "Full-screen overlay shown (frozenHighlight=$keepFrozenAfterSelection, directFullScreen=${initialActiveRectInBitmap != null}, keepScreenOn=$initialKeepScreenOn).",
            )
            if (initialActiveRectInBitmap != null) {
                onEnterReadingMode()
            }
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

    fun updateInteractiveClauses(clauses: List<InteractiveClause>) {
        selectionLayout?.updateInteractiveClauses(clauses)
    }

    fun updateOcrMorePending(pending: Boolean) {
        selectionLayout?.updateOcrMorePending(pending)
    }

    fun updateSpeechRate(rate: Float) {
        selectionLayout?.updateSpeechRate(rate)
    }

    fun updateReadingStatus(phase: PlaybackPhase, statusText: String) {
        if (!readingMode) return
        val shouldKeepAwake = phase == PlaybackPhase.PREPARING || phase == PlaybackPhase.SPEAKING
        setKeepScreenOn(shouldKeepAwake)
        selectionLayout?.updateReadingStatus(phase, statusText)
    }

    private fun setKeepScreenOn(keepOn: Boolean) {
        val root = overlayRoot ?: return
        val params = overlayLayoutParams ?: return
        if (keepScreenOnApplied == keepOn) return
        keepScreenOnApplied = keepOn
        root.keepScreenOn = keepOn
        if (keepOn) {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        } else {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
        }
        try {
            windowManager.updateViewLayout(root, params)
            AppLogger.i(TAG, "Overlay keepScreenOn=$keepOn")
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to update overlay keepScreenOn=$keepOn", e)
        }
    }

    private fun stopReadingAndDismiss() {
        val stopCb = onStopReadingCallback
        dismiss(recycleBitmap = true)
        stopCb?.invoke()
    }

    fun dismiss(recycleBitmap: Boolean = true) {
        readingMode = false
        keepScreenOnApplied = false
        overlayLayoutParams = null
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
