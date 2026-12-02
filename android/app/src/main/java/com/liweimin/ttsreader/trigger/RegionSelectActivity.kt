package com.liweimin.ttsreader.trigger

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.service.PlaybackStateStore
import com.liweimin.ttsreader.service.TtsPlaybackService
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 全屏定格框选确认页：
 * - 展示内存中的当前屏幕定格图 + 半透明暗色蒙层；
 * - 单指拖动拉出选区，松手后保留选框并支持拖动四角微调（或在框外重画）；
 * - 选框旁自动浮出「取消」与「读」按钮，点「读」后纯内存裁剪选区交给离线 OCR 朗读，绝不污染相册。
 */
class RegionSelectActivity : Activity() {

    private var fullBitmap: Bitmap? = null
    private lateinit var selectionView: RegionSelectionView
    private lateinit var actionBar: LinearLayout
    private lateinit var hintBanner: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 全屏沉浸覆盖状态栏与导航栏，保证截图坐标 1:1 对齐
        window.addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            )

        val bitmap = PlaybackStateStore.peekCapturedScreenBitmap()
        if (bitmap == null || bitmap.isRecycled) {
            Toast.makeText(this, "未获取到屏幕画面，请重试", Toast.LENGTH_SHORT).show()
            finishQuietly()
            return
        }
        fullBitmap = bitmap

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        selectionView = RegionSelectionView(this, bitmap).apply {
            onSelectionChanged = { rect ->
                updateActionBarPosition(rect)
            }
        }
        root.addView(
            selectionView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // 顶部极简操作提示条
        hintBanner = TextView(this).apply {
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
        val hintParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply {
            topMargin = dp(48)
        }
        root.addView(hintBanner, hintParams)

        // 右上角随时退出按钮
        val closeBtn = TextView(this).apply {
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
                PlaybackStateStore.clearCapturedScreenBitmap()
                finishQuietly()
            }
        }
        val closeParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END,
        ).apply {
            topMargin = dp(96)
            marginEnd = dp(16)
        }
        root.addView(closeBtn, closeParams)

        // 选框确认浮条：[ 取消 ] [ 读 ]
        actionBar = LinearLayout(this).apply {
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

        val cancelCropBtn = TextView(this).apply {
            text = "重选"
            setTextColor(Color.parseColor("#D0DCE8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(18), dp(10), dp(18), dp(10))
            setOnClickListener {
                selectionView.clearSelection()
                actionBar.visibility = View.GONE
            }
        }

        val readCropBtn = TextView(this).apply {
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
                confirmCropAndSpeak()
            }
        }

        actionBar.addView(cancelCropBtn)
        actionBar.addView(readCropBtn)

        val barParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START,
        )
        root.addView(actionBar, barParams)

        setContentView(root)
    }

    override fun onDestroy() {
        if (isFinishing) {
            PlaybackStateStore.clearCapturedScreenBitmap()
        }
        super.onDestroy()
    }

    private fun updateActionBarPosition(selection: RectF?) {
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

        val x = (selection.centerX() - barW / 2f).toInt().coerceIn(dp(12), (screenW - barW - dp(12)).coerceAtLeast(dp(12)))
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

    private fun confirmCropAndSpeak() {
        val bitmap = fullBitmap
        val rect = selectionView.getSelectedRect()
        if (bitmap == null || bitmap.isRecycled || rect == null) {
            PlaybackStateStore.clearCapturedScreenBitmap()
            finishQuietly()
            return
        }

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
            Toast.makeText(this, "选区太小了，请重新框选", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            val cropped = Bitmap.createBitmap(bitmap, left, top, cropW, cropH)
            AppLogger.i("RegionSelect", "Cropped ${cropW}x${cropH} region for offline OCR.")
            PlaybackStateStore.clearCapturedScreenBitmap()
            TtsPlaybackService.speakBitmap(this, cropped, source = "框选识字")
        } catch (e: Exception) {
            AppLogger.e("RegionSelect", "Failed cropping bitmap", e)
            Toast.makeText(this, "裁剪选区失败", Toast.LENGTH_SHORT).show()
            PlaybackStateStore.clearCapturedScreenBitmap()
        }
        finishQuietly()
    }

    private fun finishQuietly() {
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics,
        ).toInt()
    }

    /**
     * 支持新建拉框、拖拽四角微调以及拖动整个选区微移的自绘视图。
     */
    private class RegionSelectionView(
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

            // 在选区四周绘制半透明暗色遮罩，使选区内保持原图高清高亮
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
                        onSelectionChanged?.invoke(null)
                    } else {
                        onSelectionChanged?.invoke(null)
                    }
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
}
