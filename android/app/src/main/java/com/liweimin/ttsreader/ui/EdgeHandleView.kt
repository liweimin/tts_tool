package com.liweimin.ttsreader.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.util.TypedValue
import android.view.View

enum class EdgeHandleState {
    IDLE,
    PREPARING,
    SPEAKING,
    PAUSED,
}

/**
 * 极简贴边小耳片（零发光、零呼吸动画、零 CPU 轮询，全程缩边不挡字）：
 * - 视觉本体仅向屏幕内探出 12dp × 高 52dp，外围保留 24dp × 60dp 隐形触控热区，盲点与上下拖动都稳；
 * - IDLE（待机未播）：低饱和雾灰蓝（约 62% 不透明度）+ 极细握把竖线，微微可见方便一眼定位；
 * - PREPARING（识别过渡）：平滑降淡为静谧灰蓝，无旋转无闪烁；
 * - SPEAKING（朗读中）：自动褪色为极淡中性雾灰（约 21% 不透明度）+ 极小淡雾方点，几乎隐身不打扰看字。
 */
class EdgeHandleView(context: Context) : View(context) {

    private var state: EdgeHandleState = EdgeHandleState.IDLE
    private var pressedVisual: Boolean = false
    private var dockedOnRight: Boolean = true
    private var elevatedOverReadingOverlay: Boolean = false

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1f)
    }
    private val cuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val tabPath = Path()
    private val tabRect = RectF()
    private val cueRect = RectF()
    private val exclusionRect = Rect()

    val hitboxWidthPx: Int = dp(24f).toInt()
    val hitboxHeightPx: Int = dp(60f).toInt()

    private val visibleWidthPx: Float = dp(12f)
    private val visibleHeightPx: Float = dp(52f)
    private val cornerRadiusPx: Float = dp(10f)

    init {
        isClickable = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(hitboxWidthPx, hitboxHeightPx)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            exclusionRect.set(0, 0, width, height)
            // 声明边缘手势豁免（60dp 远低于系统 200dp 上限），避免小米全面屏右滑返回劫持轻点与上下拖动
            systemGestureExclusionRects = listOf(exclusionRect)
        }
    }

    fun setHandleState(newState: EdgeHandleState) {
        if (state == newState) return
        state = newState
        invalidate()
    }

    fun setHandlePressed(pressed: Boolean) {
        if (pressedVisual == pressed) return
        pressedVisual = pressed
        invalidate()
    }

    fun setDockedOnRight(onRight: Boolean) {
        if (dockedOnRight == onRight) return
        dockedOnRight = onRight
        invalidate()
    }

    fun setElevatedOverReadingOverlay(elevated: Boolean) {
        if (elevatedOverReadingOverlay == elevated) return
        elevatedOverReadingOverlay = elevated
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        val top = (h - visibleHeightPx) * 0.5f
        val bottom = top + visibleHeightPx

        val tabLeft = if (dockedOnRight) w - visibleWidthPx else 0f
        val tabRight = if (dockedOnRight) w else visibleWidthPx

        // 1. 仅内侧圆角、外侧平齐贴死屏幕边缘
        val r = cornerRadiusPx
        val radii = if (dockedOnRight) {
            floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
        } else {
            floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f)
        }

        tabRect.set(tabLeft, top, tabRight, bottom)
        tabPath.reset()
        tabPath.addRoundRect(tabRect, radii, Path.Direction.CW)

        // 2. 反向存在感配色：待机雾灰蓝微微可见；朗读时褪为极淡中性雾灰退居幕后
        when (state) {
            EdgeHandleState.IDLE -> {
                val alphaFill = if (pressedVisual) 224 else 158
                val alphaBorder = if (pressedVisual) 180 else 112
                fillPaint.color = Color.argb(alphaFill, 78, 126, 154)
                borderPaint.color = Color.argb(alphaBorder, 224, 240, 250)
            }

            EdgeHandleState.PREPARING -> {
                val alphaFill = when {
                    pressedVisual -> 185
                    elevatedOverReadingOverlay -> 122
                    else -> 92
                }
                val alphaBorder = when {
                    pressedVisual -> 140
                    elevatedOverReadingOverlay -> 116
                    else -> 68
                }
                fillPaint.color = Color.argb(alphaFill, 108, 130, 148)
                borderPaint.color = Color.argb(alphaBorder, 220, 232, 242)
            }

            EdgeHandleState.SPEAKING, EdgeHandleState.PAUSED -> {
                val alphaFill = when {
                    pressedVisual -> 182
                    elevatedOverReadingOverlay -> 124
                    else -> 54
                }
                val alphaBorder = when {
                    pressedVisual -> 146
                    elevatedOverReadingOverlay -> 120
                    else -> 54
                }
                fillPaint.color = Color.argb(alphaFill, 120, 134, 150)
                borderPaint.color = Color.argb(alphaBorder, 225, 232, 240)
            }
        }

        canvas.drawPath(tabPath, fillPaint)

        // 描边稍微向内缩半像素，外缘贴边不溢出
        val inset = dp(0.5f)
        tabRect.set(
            if (dockedOnRight) tabLeft + inset else tabLeft - inset,
            top + inset,
            if (dockedOnRight) tabRight + inset else tabRight - inset,
            bottom - inset,
        )
        tabPath.reset()
        tabPath.addRoundRect(tabRect, radii, Path.Direction.CW)
        canvas.drawPath(tabPath, borderPaint)

        // 3. 居中极简微标（待机：极细握把竖线；准备：静谧微点；朗读中：极小淡雾方点）
        val cx = (tabLeft + tabRight) * 0.5f
        val cy = h * 0.5f

        when (state) {
            EdgeHandleState.IDLE -> {
                val halfW = dp(1.15f)
                val halfH = dp(7.0f)
                cuePaint.color = Color.argb(if (pressedVisual) 245 else 200, 240, 248, 255)
                cueRect.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
                canvas.drawRoundRect(cueRect, halfW, halfW, cuePaint)
            }

            EdgeHandleState.PREPARING -> {
                val alpha = when {
                    pressedVisual -> 235
                    elevatedOverReadingOverlay -> 196
                    else -> 130
                }
                cuePaint.color = Color.argb(alpha, 235, 242, 248)
                canvas.drawCircle(cx, cy, dp(1.9f), cuePaint)
            }

            EdgeHandleState.SPEAKING, EdgeHandleState.PAUSED -> {
                val half = dp(2.2f)
                val alpha = when {
                    pressedVisual -> 240
                    elevatedOverReadingOverlay -> 208
                    else -> 108
                }
                cuePaint.color = Color.argb(alpha, 232, 238, 246)
                cueRect.set(cx - half, cy - half, cx + half, cy + half)
                canvas.drawRoundRect(cueRect, dp(1.1f), dp(1.1f), cuePaint)
            }
        }
    }

    private fun dp(value: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP,
        value,
        resources.displayMetrics,
    )
}
