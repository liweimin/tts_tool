package com.liweimin.ttsreader.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.core.HighlightColorTheme
import com.liweimin.ttsreader.core.TextBox
import com.liweimin.ttsreader.service.PlaybackPhase
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 全屏截屏框选与静止高亮跟读视图：
 * - 框选态：拖动框选目标文字，松手后自动交给 OCR 朗读；
 * - 跟读态（开启高亮跟读时）：原地保持截屏画面静止，根据朗读进度高亮当前短句，
 *   支持自动检测选区深浅背景并适配清透天青 / 暖琥珀荧光两套配色；轻点屏幕任意处立刻停止并退出。
 */
internal class RegionSelectionLayout(
    context: Context,
    screenBitmap: Bitmap,
    private val highlightTheme: HighlightColorTheme,
    onSelection: (cropped: Bitmap, cropLeft: Int, cropTop: Int) -> Unit,
    onCancel: () -> Unit,
    onTogglePause: () -> Unit,
) : FrameLayout(context) {

    private val selectionView: SelectionView
    private val hintView: TextView
    private val cancelView: TextView
    private var readingMode: Boolean = false

    init {
        setBackgroundColor(Color.BLACK)
        isMotionEventSplittingEnabled = false
        selectionView = SelectionView(
            context = context,
            screenBitmap = screenBitmap,
            highlightTheme = highlightTheme,
            onSelection = onSelection,
            onCancel = onCancel,
            onTogglePause = onTogglePause,
        )
        addView(
            selectionView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        hintView = TextView(context).apply {
            text = "拖动框选文字，松手自动朗读"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = buildPillDrawable(
                fillColor = Color.parseColor("#CC101822"),
                strokeColor = Color.parseColor("#554FC3F7"),
            )
        }
        addView(
            hintView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                .apply { topMargin = dp(48) },
        )

        cancelView = TextView(context).apply {
            text = "取消"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#CC1B2430"))
            }
            setOnClickListener { onCancel() }
        }
        addView(
            cancelView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(96)
                marginEnd = dp(16)
            },
        )
    }

    fun enterReadingMode() {
        if (readingMode) return
        readingMode = true
        cancelView.visibility = View.GONE
        hintView.text = "正在识别框选文字…"
        hintView.alpha = 0.92f
        selectionView.enterReadingMode()
    }

    fun updateReadingStatus(phase: PlaybackPhase, statusText: String) {
        if (!readingMode) return
        when (phase) {
            PlaybackPhase.PREPARING -> {
                hintView.visibility = View.VISIBLE
                hintView.text = statusText.ifBlank { "正在准备朗读…" }
                hintView.alpha = 0.88f
            }

            PlaybackPhase.SPEAKING -> {
                hintView.visibility = View.VISIBLE
                hintView.text = "轻点暂停 · 点耳片停止"
                hintView.alpha = 0.60f
                hintView.background = buildPillDrawable(
                    fillColor = Color.parseColor("#99101822"),
                    strokeColor = Color.parseColor("#33FFFFFF"),
                )
            }

            PlaybackPhase.PAUSED -> {
                hintView.visibility = View.VISIBLE
                hintView.text = "已暂停 · 轻点继续"
                hintView.alpha = 0.90f
                val stroke = when (highlightTheme) {
                    HighlightColorTheme.CYAN -> Color.parseColor("#884FC3F7")
                    HighlightColorTheme.AMBER -> Color.parseColor("#88FFD54F")
                }
                hintView.background = buildPillDrawable(
                    fillColor = Color.parseColor("#CC101822"),
                    strokeColor = stroke,
                )
            }

            PlaybackPhase.IDLE -> Unit
        }
    }

    fun updateHighlightBoxes(boxes: List<TextBox>) {
        if (!readingMode) return
        selectionView.setHighlightBoxes(boxes)
    }

    private fun buildPillDrawable(fillColor: Int, strokeColor: Int): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }

    private class SelectionView(
        context: Context,
        private val screenBitmap: Bitmap,
        private val highlightTheme: HighlightColorTheme,
        private val onSelection: (Bitmap, Int, Int) -> Unit,
        private val onCancel: () -> Unit,
        private val onTogglePause: () -> Unit,
    ) : View(context) {
        private val selectMaskPaint = Paint().apply {
            color = Color.parseColor("#88000000")
        }
        private val readingMaskPaint = Paint().apply {
            color = Color.parseColor("#42000000")
        }
        private val selectBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4FC3F7")
            style = Paint.Style.STROKE
            strokeWidth = dp(2.5f)
        }
        private val readingBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = when (highlightTheme) {
                HighlightColorTheme.CYAN -> Color.parseColor("#664FC3F7")
                HighlightColorTheme.AMBER -> Color.parseColor("#66FFD54F")
            }
            style = Paint.Style.STROKE
            strokeWidth = dp(1.2f)
        }
        private val highlightFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        private val screenBounds = Rect()
        private val selection = RectF()
        private val frozenSelection = RectF()
        private val drawRects = mutableListOf<RectF>()

        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val minWidth = dp(36f)
        private val minHeight = dp(24f)
        private val highlightRadius = dp(6f)
        private val highlightPadX = dp(4f)
        private val highlightPadY = dp(1.5f)

        private var dragging = false
        private var startX = 0f
        private var startY = 0f
        private var readingMode = false
        private var readingTapDownX = 0f
        private var readingTapDownY = 0f
        private var readingTapValid = false
        private var currentBitmapBoxes: List<TextBox> = emptyList()

        fun enterReadingMode() {
            readingMode = true
            dragging = false
            applyAdaptiveHighlightColors()
            rebuildDrawRects()
            invalidate()
        }

        fun setHighlightBoxes(boxes: List<TextBox>) {
            if (currentBitmapBoxes == boxes) return
            currentBitmapBoxes = boxes
            rebuildDrawRects()
            invalidate()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (readingMode) {
                rebuildDrawRects()
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (screenBitmap.isRecycled) return

            screenBounds.set(0, 0, width, height)
            canvas.drawBitmap(screenBitmap, null, screenBounds, null)

            if (readingMode) {
                drawMaskAround(canvas, frozenSelection, readingMaskPaint)
                for (rect in drawRects) {
                    canvas.drawRoundRect(rect, highlightRadius, highlightRadius, highlightFillPaint)
                }
                if (!frozenSelection.isEmpty) {
                    canvas.drawRect(frozenSelection, readingBorderPaint)
                }
                return
            }

            if (selection.isEmpty) {
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), selectMaskPaint)
                return
            }

            drawMaskAround(canvas, selection, selectMaskPaint)
            canvas.drawRect(selection, selectBorderPaint)
        }

        private fun drawMaskAround(canvas: Canvas, hole: RectF, paint: Paint) {
            if (hole.isEmpty) {
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
                return
            }
            canvas.drawRect(0f, 0f, width.toFloat(), hole.top, paint)
            canvas.drawRect(0f, hole.bottom, width.toFloat(), height.toFloat(), paint)
            canvas.drawRect(0f, hole.top, hole.left, hole.bottom, paint)
            canvas.drawRect(hole.right, hole.top, width.toFloat(), hole.bottom, paint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (readingMode) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        readingTapDownX = event.x
                        readingTapDownY = event.y
                        readingTapValid = true
                    }

                    MotionEvent.ACTION_MOVE -> {
                        if (readingTapValid &&
                            (abs(event.x - readingTapDownX) > touchSlop * 2 || abs(event.y - readingTapDownY) > touchSlop * 2)
                        ) {
                            readingTapValid = false
                        }
                    }

                    MotionEvent.ACTION_UP -> {
                        if (readingTapValid) {
                            readingTapValid = false
                            onTogglePause()
                        }
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        readingTapValid = false
                    }
                }
                return true
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.x.coerceIn(0f, width.toFloat())
                    startY = event.y.coerceIn(0f, height.toFloat())
                    dragging = true
                    selection.setEmpty()
                    invalidate()
                }

                MotionEvent.ACTION_MOVE -> {
                    if (dragging) updateSelection(event)
                }

                MotionEvent.ACTION_UP -> {
                    if (dragging) {
                        updateSelection(event)
                        dragging = false
                        finishSelection()
                    }
                    if (!readingMode) {
                        resetSelection()
                    }
                }

                MotionEvent.ACTION_CANCEL,
                MotionEvent.ACTION_POINTER_DOWN,
                MotionEvent.ACTION_POINTER_UP -> resetSelection()
            }
            return true
        }

        private fun updateSelection(event: MotionEvent) {
            val x = event.x.coerceIn(0f, width.toFloat())
            val y = event.y.coerceIn(0f, height.toFloat())
            selection.set(min(startX, x), min(startY, y), max(startX, x), max(startY, y))
            invalidate()
        }

        private fun resetSelection() {
            dragging = false
            selection.setEmpty()
            invalidate()
        }

        private fun finishSelection() {
            if (selection.width() < minWidth || selection.height() < minHeight) {
                if (max(selection.width(), selection.height()) >= touchSlop) showSmallSelectionHint()
                return
            }
            if (screenBitmap.isRecycled) {
                Toast.makeText(context, "未获取到屏幕画面，请重试", Toast.LENGTH_SHORT).show()
                onCancel()
                return
            }

            val scaleX = screenBitmap.width.toFloat() / width
            val scaleY = screenBitmap.height.toFloat() / height
            val left = (selection.left * scaleX).toInt().coerceIn(0, screenBitmap.width - 1)
            val top = (selection.top * scaleY).toInt().coerceIn(0, screenBitmap.height - 1)
            val right = (selection.right * scaleX).toInt().coerceIn(left + 1, screenBitmap.width)
            val bottom = (selection.bottom * scaleY).toInt().coerceIn(top + 1, screenBitmap.height)
            val cropWidth = right - left
            val cropHeight = bottom - top
            if (cropWidth < 16 || cropHeight < 16) {
                showSmallSelectionHint()
                return
            }

            frozenSelection.set(selection)
            val cropped = try {
                Bitmap.createBitmap(screenBitmap, left, top, cropWidth, cropHeight)
            } catch (e: IllegalArgumentException) {
                AppLogger.e("RegionSelection", "Failed cropping region bitmap", e)
                Toast.makeText(context, "裁剪选区失败", Toast.LENGTH_SHORT).show()
                return
            }
            onSelection(cropped, left, top)
        }

        private fun rebuildDrawRects() {
            drawRects.clear()
            if (width <= 0 || height <= 0 || screenBitmap.isRecycled || screenBitmap.width <= 0 || screenBitmap.height <= 0) {
                return
            }
            val scaleX = width.toFloat() / screenBitmap.width.toFloat()
            val scaleY = height.toFloat() / screenBitmap.height.toFloat()
            val minLeft = if (frozenSelection.isEmpty) 0f else frozenSelection.left
            val minTop = if (frozenSelection.isEmpty) 0f else frozenSelection.top
            val maxRight = if (frozenSelection.isEmpty) width.toFloat() else frozenSelection.right
            val maxBottom = if (frozenSelection.isEmpty) height.toFloat() else frozenSelection.bottom

            for (box in currentBitmapBoxes) {
                val l = (box.left * scaleX - highlightPadX).coerceIn(minLeft, maxRight)
                val t = (box.top * scaleY - highlightPadY).coerceIn(minTop, maxBottom)
                val r = (box.right * scaleX + highlightPadX).coerceIn(l + 2f, maxRight)
                val b = (box.bottom * scaleY + highlightPadY).coerceIn(t + 2f, maxBottom)
                drawRects.add(RectF(l, t, r, b))
            }
        }

        /** 对选区背景做 5x5 极速亮度采样（<0.1ms），自动适配浅色（微信等）与深色（ChatGPT 暗黑模式等）。 */
        private fun applyAdaptiveHighlightColors() {
            val isDarkBg = detectDarkSelectionBackground()
            when (highlightTheme) {
                HighlightColorTheme.CYAN -> {
                    highlightFillPaint.color = if (isDarkBg) {
                        Color.parseColor("#4438BDF8")
                    } else {
                        Color.parseColor("#4238BDF8")
                    }
                }

                HighlightColorTheme.AMBER -> {
                    highlightFillPaint.color = if (isDarkBg) {
                        Color.parseColor("#45FFB300")
                    } else {
                        Color.parseColor("#58FFCA28")
                    }
                }
            }
        }

        private fun detectDarkSelectionBackground(): Boolean {
            if (screenBitmap.isRecycled || width <= 0 || height <= 0) return false
            val area = if (frozenSelection.isEmpty) RectF(0f, 0f, width.toFloat(), height.toFloat()) else frozenSelection
            val scaleX = screenBitmap.width.toFloat() / width
            val scaleY = screenBitmap.height.toFloat() / height
            val left = (area.left * scaleX).toInt().coerceIn(0, screenBitmap.width - 1)
            val top = (area.top * scaleY).toInt().coerceIn(0, screenBitmap.height - 1)
            val right = (area.right * scaleX).toInt().coerceIn(left + 1, screenBitmap.width)
            val bottom = (area.bottom * scaleY).toInt().coerceIn(top + 1, screenBitmap.height)

            var lumSum = 0.0
            var count = 0
            val steps = 5
            for (gy in 1..steps) {
                val py = (top + (bottom - top) * gy / (steps + 1)).coerceIn(0, screenBitmap.height - 1)
                for (gx in 1..steps) {
                    val px = (left + (right - left) * gx / (steps + 1)).coerceIn(0, screenBitmap.width - 1)
                    val pixel = screenBitmap.getPixel(px, py)
                    val r = (pixel shr 16) and 0xFF
                    val g = (pixel shr 8) and 0xFF
                    val b = pixel and 0xFF
                    lumSum += 0.299 * r + 0.587 * g + 0.114 * b
                    count++
                }
            }
            return count > 0 && (lumSum / count) < 132.0
        }

        private fun showSmallSelectionHint() {
            Toast.makeText(context, "选区太小了，请重新框选", Toast.LENGTH_SHORT).show()
        }
    }
}

private fun View.dp(value: Float): Float = TypedValue.applyDimension(
    TypedValue.COMPLEX_UNIT_DIP,
    value,
    resources.displayMetrics,
)

private fun View.dp(value: Int): Int = dp(value.toFloat()).toInt()
