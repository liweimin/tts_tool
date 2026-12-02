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
import com.liweimin.ttsreader.ui.RegionSelectionLayout

/** 用全屏悬浮窗框选截图，松手后把选区交给 OCR 朗读。 */
class RegionOverlayController(
    private val context: Context,
    private val windowManager: WindowManager,
) {
    private var overlayRoot: FrameLayout? = null
    private var currentBitmap: Bitmap? = null
    private var onDismissCallback: (() -> Unit)? = null

    fun isShowing(): Boolean = overlayRoot != null

    fun show(
        bitmap: Bitmap,
        onConfirmCrop: (Bitmap) -> Unit,
        onDismiss: () -> Unit,
    ) {
        dismiss()
        currentBitmap = bitmap
        onDismissCallback = onDismiss

        val root = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismiss()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            isFocusable = true
            isFocusableInTouchMode = true
            addView(
                RegionSelectionLayout(
                    context = context,
                    screenBitmap = bitmap,
                    onSelection = { cropped ->
                        // A full-screen crop can be the original bitmap. Playback then owns it.
                        dismiss(recycleBitmap = cropped !== bitmap)
                        onConfirmCrop(cropped)
                    },
                    onCancel = { dismiss() },
                ),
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
            root.requestFocus()
            AppLogger.i(TAG, "Full-screen region selection overlay shown.")
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to show region selection overlay", e)
            dismiss()
            Toast.makeText(context, "无法弹出框选蒙层，请检查悬浮窗权限", Toast.LENGTH_SHORT).show()
        }
    }

    fun dismiss(recycleBitmap: Boolean = true) {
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
