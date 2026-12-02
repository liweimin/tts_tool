package com.liweimin.ttsreader.service

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.liweimin.ttsreader.core.AppLogger
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 基于 WindowManager 全屏悬浮窗的局部框选微调控制器：
 * - 彻底不调用 startActivity()，100% 免疫小米 HyperOS/MIUI「后台弹出界面」静默拦截！
 * - 只要悬浮窗权限已开，在微信/ChatGPT/Gemini/小红书任意页面长按悬浮球都能 0 毫秒直接弹出框选蒙层；
 * - 支持新建拉框、拖拽四角微调、整体拖动、点「读」纯内存裁剪交给离线 OCR 朗读，绝不污染相册。
 */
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
        dismiss(recycleBitmap = true)
        currentBitmap = bitmap
        onDismissCallback = onDismiss

        val root = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                    dismiss(recycleBitmap = true)
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setBackgroundColor(Color.BLACK)
            isFocusable = true
            isFocusableInTouchMode = true
        }

        lateinit var selectionView: OverlaySelectionView
        lateinit var actionBar: LinearLayout

        selectionView = OverlaySelectionView(context, bitmap).apply {
            onSelectionChanged = { rect ->
                updateActionBarPosition(selectionView, actionBar, rect)
            }
        }
        root.addView(
            selectionView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        val hintBanner = TextView(context).apply {
            text = "拖动框选想朗读的文字 · 可微调四角后点「读」"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#CC101822"))
                setStroke(dp(1), Color.parseColor("#554FC3F7"))
            }
        }
        root.addView(
            hintBanner,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply {
                topMargin = dp(48)
            },
        )

        val closeBtn = TextView(context).apply {
            text = "取消"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#CC1B2430"))
            }
            setOnClickListener {
                dismiss(recycleBitmap = true)
            }
        }
        root.addView(
            closeBtn,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply {
                topMargin = dp(96)
                marginEnd = dp(16)
            },
        )

        actionBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(28).toFloat()
                setColor(Color.parseColor("#EE151E2A"))
                setStroke(dp(1), Color.parseColor("#884FC3F7"))
            }
        }

        val resetBtn = TextView(context).apply {
            text = "重选"
            setTextColor(Color.parseColor("#D0DCE8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            setOnClickListener {
                selectionView.clearSelection()
                actionBar.visibility = View.GONE
            }
        }

        val readBtn = TextView(context).apply {
            text = "读"
            setTextColor(Color.parseColor("#002233"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            paint.isFakeBoldText = true
            setPadding(dp(26), dp(10), dp(26), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(Color.parseColor("#4FC3F7"))
            }
            setOnClickListener {
                val cropped = cropSelection(bitmap, selectionView)
                if (cropped != null) {
                    dismiss(recycleBitmap = true)
                    onConfirmCrop(cropped)
                }
            }
        }

        actionBar.addView(resetBtn)
        actionBar.addView(readBtn)
        root.addView(
            actionBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ),
        )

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
            root.requestFocus()
            overlayRoot = root
            AppLogger.i(TAG, "Full-screen region selection overlay shown.")
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to show region selection overlay", e)
            dismiss(recycleBitmap = true)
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
        val bmp = currentBitmap
        currentBitmap = null
        if (recycleBitmap && bmp != null && !bmp.isRecycled) {
            bmp.recycle()
        }
        val cb = onDismissCallback
        onDismissCallback = null
        cb?.invoke()
    }

    private fun cropSelection(bitmap: Bitmap, selectionView: OverlaySelectionView): Bitmap? {
        val rect = selectionView.getSelectedRect() ?: return null
        val viewW = selectionView.width.coerceAtLeast(1).toFloat()
        val viewH = selectionView.height.coerceAtLeast(1).toFloat()
        val scaleX = bitmap.width.toFloat() / viewW
        val scaleY = bitmap.height.toFloat() / viewH

        val left = (rect.left * scaleX).toInt().coerceIn(0, bitmap.width - 1)
        val top = (rect.top * scaleY).toInt().coerceIn(0, bitmap.height - 1)
        val right = (rect.right * scaleX).toInt().coerceIn(left + 1, bitmap.width)
        val bottom = (rect.bottom * scaleY).toInt().coerceIn(top + 1, bitmap.height)

        val cropW = right - left
        val cropH = bottom - top
        if (cropW < 16 || cropH < 16) {
            Toast.makeText(context, "选区太小了，请重新框选", Toast.LENGTH_SHORT).show()
            return null
        }
        return try {
            val cropped = Bitmap.createBitmap(bitmap, left, top, cropW, cropH)
            AppLogger.i(TAG, "Cropped ${cropW}x${cropH} region for offline OCR.")
            cropped
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed cropping region bitmap", e)
            Toast.makeText(context, "裁剪选区失败", Toast.LENGTH_SHORT).show()
            null
        }
    }

    private fun updateActionBarPosition(
        selectionView: OverlaySelectionView,
        actionBar: LinearLayout,
        selection: RectF?,
    ) {
        if (selection == null || selection.width() < dp(32) || selection.height() < dp(24)) {
            actionBar.visibility = View.GONE
            return
        }
        actionBar.visibility = View.VISIBLE
        actionBar.measure(
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val barW = actionBar.measuredWidth
        val barH = actionBar.measuredHeight
        val screenW = selectionView.width.coerceAtLeast(1)
        val screenH = selectionView.height.coerceAtLeast(1)

        val x = (selection.centerX() - barW / 2f).toInt()
            .coerceIn(dp(12), (screenW - barW - dp(12)).coerceAtLeast(dp(12)))
        val belowY = selection.bottom.toInt() + dp(14)
        val aboveY = selection.top.toInt() - barH - dp(14)
        val y = when {
            belowY + barH < screenH - dp(48) -> belowY
            aboveY > dp(90) -> aboveY
            else -> (screenH - barH - dp(64)).coerceAtLeast(dp(90))
        }

        val lp = actionBar.layoutParams as FrameLayout.LayoutParams
        lp.leftMargin = x
        lp.topMargin = y
        actionBar.layoutParams = lp
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            context.resources.displayMetrics,
        ).toInt()
    }

    private class OverlaySelectionView(
        context: Context,
        private val screenBitmap: Bitmap,
    ) : View(context) {

        private enum class DragMode {
            NONE, NEW_BOX, MOVE_BOX, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT
        }

        var onSelectionChanged: ((RectF?) -> Unit)? = null

        private val maskPaint = Paint().apply {
            color = Color.parseColor("#88000000")
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4FC3F7")
            style = Paint.Style.STROKE
            strokeWidth = dpF(2.5f)
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4FC3F7")
            style = Paint.Style.FILL
        }
        private val handleStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = dpF(2f)
        }

        private val srcRect = Rect()
        private val dstRect = Rect()
        private var selection: RectF? = null

        private var dragMode = DragMode.NONE
        private var startX = 0f
        private var startY = 0f
        private var lastX = 0f
        private var lastY = 0f
        private val handleHitRadius = dpF(28f)
        private val minBoxSize = dpF(36f)

        fun getSelectedRect(): RectF? = selection?.let { RectF(it) }

        fun clearSelection() {
            selection = null
            invalidate()
            onSelectionChanged?.invoke(null)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (screenBitmap.isRecycled) return

            srcRect.set(0, 0, screenBitmap.width, screenBitmap.height)
            dstRect.set(0, 0, width, height)
            canvas.drawBitmap(screenBitmap, srcRect, dstRect, null)

            val sel = selection
            if (sel == null) {
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), maskPaint)
                return
            }

            canvas.drawRect(0f, 0f, width.toFloat(), sel.top, maskPaint)
            canvas.drawRect(0f, sel.bottom, width.toFloat(), height.toFloat(), maskPaint)
            canvas.drawRect(0f, sel.top, sel.left, sel.bottom, maskPaint)
            canvas.drawRect(sel.right, sel.top, width.toFloat(), sel.bottom, maskPaint)

            canvas.drawRect(sel, borderPaint)

            val r = dpF(7f)
            val corners = listOf(
                sel.left to sel.top,
                sel.right to sel.top,
                sel.left to sel.bottom,
                sel.right to sel.bottom,
            )
            for ((cx, cy) in corners) {
                canvas.drawCircle(cx, cy, r, handlePaint)
                canvas.drawCircle(cx, cy, r, handleStrokePaint)
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val x = event.x.coerceIn(0f, width.toFloat())
            val y = event.y.coerceIn(0f, height.toFloat())

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = x
                    startY = y
                    lastX = x
                    lastY = y
                    dragMode = detectDragMode(x, y)
                    if (dragMode == DragMode.NEW_BOX) {
                        selection = RectF(x, y, x, y)
                    }
                    onSelectionChanged?.invoke(null)
                    invalidate()
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val sel = selection ?: return true
                    when (dragMode) {
                        DragMode.NEW_BOX -> {
                            sel.set(min(startX, x), min(startY, y), max(startX, x), max(startY, y))
                        }

                        DragMode.MOVE_BOX -> {
                            val dx = x - lastX
                            val dy = y - lastY
                            val w = sel.width()
                            val h = sel.height()
                            val newLeft = (sel.left + dx).coerceIn(0f, (width - w).coerceAtLeast(0f))
                            val newTop = (sel.top + dy).coerceIn(0f, (height - h).coerceAtLeast(0f))
                            sel.set(newLeft, newTop, newLeft + w, newTop + h)
                        }

                        DragMode.TOP_LEFT -> {
                            sel.left = x.coerceIn(0f, sel.right - minBoxSize)
                            sel.top = y.coerceIn(0f, sel.bottom - minBoxSize)
                        }

                        DragMode.TOP_RIGHT -> {
                            sel.right = x.coerceIn(sel.left + minBoxSize, width.toFloat())
                            sel.top = y.coerceIn(0f, sel.bottom - minBoxSize)
                        }

                        DragMode.BOTTOM_LEFT -> {
                            sel.left = x.coerceIn(0f, sel.right - minBoxSize)
                            sel.bottom = y.coerceIn(sel.top + minBoxSize, height.toFloat())
                        }

                        DragMode.BOTTOM_RIGHT -> {
                            sel.right = x.coerceIn(sel.left + minBoxSize, width.toFloat())
                            sel.bottom = y.coerceIn(sel.top + minBoxSize, height.toFloat())
                        }

                        DragMode.NONE -> Unit
                    }
                    lastX = x
                    lastY = y
                    invalidate()
                    return true
                }

                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val sel = selection
                    if (sel != null && (sel.width() < minBoxSize || sel.height() < dpF(24f))) {
                        selection = null
                        onSelectionChanged?.invoke(null)
                    } else {
                        onSelectionChanged?.invoke(sel)
                    }
                    dragMode = DragMode.NONE
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun detectDragMode(x: Float, y: Float): DragMode {
            val sel = selection ?: return DragMode.NEW_BOX
            if (isNear(x, y, sel.left, sel.top)) return DragMode.TOP_LEFT
            if (isNear(x, y, sel.right, sel.top)) return DragMode.TOP_RIGHT
            if (isNear(x, y, sel.left, sel.bottom)) return DragMode.BOTTOM_LEFT
            if (isNear(x, y, sel.right, sel.bottom)) return DragMode.BOTTOM_RIGHT
            if (sel.contains(x, y)) return DragMode.MOVE_BOX
            return DragMode.NEW_BOX
        }

        private fun isNear(x: Float, y: Float, tx: Float, ty: Float): Boolean {
            return abs(x - tx) <= handleHitRadius && abs(y - ty) <= handleHitRadius
        }

        private fun dpF(value: Float): Float {
            return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                value,
                resources.displayMetrics,
            )
        }
    }

    companion object {
        private const val TAG = "RegionOverlay"
    }
}
