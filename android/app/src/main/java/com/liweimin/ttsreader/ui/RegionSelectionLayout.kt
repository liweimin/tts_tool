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
import kotlin.math.max
import kotlin.math.min

internal class RegionSelectionLayout(
    context: Context,
    screenBitmap: Bitmap,
    onSelection: (Bitmap) -> Unit,
    onCancel: () -> Unit,
) : FrameLayout(context) {
    init {
        setBackgroundColor(Color.BLACK)
        isMotionEventSplittingEnabled = false
        addView(
            SelectionView(context, screenBitmap, onSelection, onCancel),
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        val hint = TextView(context).apply {
            text = "拖动框选文字，松手自动朗读"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(Color.parseColor("#CC101822"))
                setStroke(dp(1), Color.parseColor("#554FC3F7"))
            }
        }
        addView(
            hint,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                .apply { topMargin = dp(48) },
        )

        val cancel = TextView(context).apply {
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
            cancel,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(96)
                marginEnd = dp(16)
            },
        )
    }

    private class SelectionView(
        context: Context,
        private val screenBitmap: Bitmap,
        private val onSelection: (Bitmap) -> Unit,
        private val onCancel: () -> Unit,
    ) : View(context) {
        private val maskPaint = Paint().apply {
            color = Color.parseColor("#88000000")
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#4FC3F7")
            style = Paint.Style.STROKE
            strokeWidth = dp(2.5f)
        }
        private val screenBounds = Rect()
        private val selection = RectF()
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val minWidth = dp(36f)
        private val minHeight = dp(24f)
        private var dragging = false
        private var startX = 0f
        private var startY = 0f

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (screenBitmap.isRecycled) return

            screenBounds.set(0, 0, width, height)
            canvas.drawBitmap(screenBitmap, null, screenBounds, null)
            if (selection.isEmpty) {
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), maskPaint)
                return
            }

            canvas.drawRect(0f, 0f, width.toFloat(), selection.top, maskPaint)
            canvas.drawRect(0f, selection.bottom, width.toFloat(), height.toFloat(), maskPaint)
            canvas.drawRect(0f, selection.top, selection.left, selection.bottom, maskPaint)
            canvas.drawRect(selection.right, selection.top, width.toFloat(), selection.bottom, maskPaint)
            canvas.drawRect(selection, borderPaint)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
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
                    resetSelection()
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
            val left = (selection.left * scaleX).toInt()
            val top = (selection.top * scaleY).toInt()
            val right = (selection.right * scaleX).toInt().coerceAtMost(screenBitmap.width)
            val bottom = (selection.bottom * scaleY).toInt().coerceAtMost(screenBitmap.height)
            val cropWidth = right - left
            val cropHeight = bottom - top
            if (cropWidth < 16 || cropHeight < 16) {
                showSmallSelectionHint()
                return
            }

            val cropped = try {
                Bitmap.createBitmap(screenBitmap, left, top, cropWidth, cropHeight)
            } catch (e: IllegalArgumentException) {
                AppLogger.e("RegionSelection", "Failed cropping region bitmap", e)
                Toast.makeText(context, "裁剪选区失败", Toast.LENGTH_SHORT).show()
                return
            }
            onSelection(cropped)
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
