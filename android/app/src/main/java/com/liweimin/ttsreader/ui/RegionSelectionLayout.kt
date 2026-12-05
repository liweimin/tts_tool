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
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.liweimin.ttsreader.core.AppLogger
import com.liweimin.ttsreader.core.HighlightColorTheme
import com.liweimin.ttsreader.core.InteractiveClause
import com.liweimin.ttsreader.core.TextBox
import com.liweimin.ttsreader.service.PlaybackPhase
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * 全屏截屏框选与静止高亮跟读视图：
 * - 像素级 1:1 锁定底层真实画面，进入与退出零缩放、零抖动；
 * - 朗读态彻底清屏（零提示字、零常驻按钮），仅保留细边框与当前句柔和圆角高亮；
 * - 暂停态在顶部居中安静浮现极简小齿轮图标，点开展开「0.9x / 1.2x / 1.5x 语速 + 框选」；
 * - 点高亮句暂停/原位继续，点其他句跳读连播，屏幕内轻往上滑立刻停止留在原软件。
 */
internal class RegionSelectionLayout(
    context: Context,
    screenBitmap: Bitmap,
    private val highlightTheme: HighlightColorTheme,
    initialSpeechRate: Float = 1.05f,
    private val initialActiveRectInBitmap: Rect? = null,
    onSelection: (cropped: Bitmap, cropLeft: Int, cropTop: Int) -> Unit,
    onCancel: () -> Unit,
    onTogglePause: () -> Unit,
    onTapClause: (Int) -> Unit,
    onSelectSpeechRate: (Float) -> Unit,
    onSwitchToManualSelect: () -> Unit,
    onStopReading: () -> Unit,
) : FrameLayout(context) {

    private val selectionView: SelectionView
    private val hintView: TextView
    private val cancelView: TextView
    private val gearButton: GearIconView
    private val gearPanel: LinearLayout
    private val speedOptionViews = mutableListOf<Pair<Float, TextView>>()
    private var readingMode: Boolean = false
    private var gearExpanded: Boolean = false
    private var currentSpeechRate: Float = initialSpeechRate
    private var lastPhase: PlaybackPhase = PlaybackPhase.PREPARING
    private var lastStatusText: String = ""

    private val themeAccentColor: Int
        get() = when (highlightTheme) {
            HighlightColorTheme.CYAN -> Color.parseColor("#4FC3F7")
            HighlightColorTheme.AMBER -> Color.parseColor("#FFD54F")
        }

    private val themeStrokeColor: Int
        get() = when (highlightTheme) {
            HighlightColorTheme.CYAN -> Color.parseColor("#884FC3F7")
            HighlightColorTheme.AMBER -> Color.parseColor("#88FFD54F")
        }

    private val themeActiveChipFill: Int
        get() = when (highlightTheme) {
            HighlightColorTheme.CYAN -> Color.parseColor("#3838BDF8")
            HighlightColorTheme.AMBER -> Color.parseColor("#38FFD54F")
        }

    init {
        setBackgroundColor(Color.BLACK)
        isMotionEventSplittingEnabled = false
        selectionView = SelectionView(
            context = context,
            screenBitmap = screenBitmap,
            highlightTheme = highlightTheme,
            onSelection = onSelection,
            onCancel = onCancel,
            onTogglePause = {
                performLightHaptic()
                onTogglePause()
            },
            onTapClause = { idx ->
                performLightHaptic()
                onTapClause(idx)
            },
            onStopReading = {
                performLightHaptic()
                onStopReading()
            },
            onPendingTapStateChanged = { waiting ->
                if (waiting) {
                    hintView.visibility = View.VISIBLE
                    hintView.text = "正在定位该句…"
                    hintView.alpha = 0.88f
                } else {
                    updateReadingStatus(lastPhase, lastStatusText)
                }
            },
        )
        addView(
            selectionView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT),
        )

        hintView = TextView(context).apply {
            text = "拖动框选文字，松手自动朗读"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            background = buildPillDrawable(
                fillColor = Color.parseColor("#CC101822"),
                strokeColor = Color.parseColor("#554FC3F7"),
            )
        }
        addView(
            hintView,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                .apply { topMargin = dp(46) },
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

        // 暂停态顶部极简小齿轮（仅暂停时静静出现，朗读时完全隐藏不打扰阅读）
        gearButton = GearIconView(context, themeStrokeColor).apply {
            contentDescription = "朗读设置"
            visibility = View.GONE
            setOnClickListener {
                if (readingMode && lastPhase == PlaybackPhase.PAUSED) {
                    performLightHaptic()
                    gearExpanded = true
                    gearButton.visibility = View.GONE
                    gearPanel.visibility = View.VISIBLE
                    refreshSpeedChipStyles()
                }
            }
        }
        addView(
            gearButton,
            LayoutParams(dp(40), dp(40), Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(44)
            },
        )

        // 点开齿轮后原地横向展开的极简控制条：[ 0.9x | 1.2x | 1.5x | 框选 ]
        gearPanel = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(5), dp(8), dp(5))
            background = buildPillDrawable(
                fillColor = Color.parseColor("#E0101822"),
                strokeColor = themeStrokeColor,
                radiusDp = 22f,
            )
            visibility = View.GONE
            // 消费面板区域点击，避免误穿透到底层视图
            isClickable = true
        }

        val speedPresets = listOf(0.9f to "0.9x", 1.2f to "1.2x", 1.5f to "1.5x")
        for ((rate, label) in speedPresets) {
            val chip = TextView(context).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(dp(12), dp(6), dp(12), dp(6))
                setOnClickListener {
                    performLightHaptic()
                    currentSpeechRate = rate
                    gearExpanded = false
                    gearPanel.visibility = View.GONE
                    gearButton.visibility = View.GONE
                    refreshSpeedChipStyles()
                    onSelectSpeechRate(rate)
                }
            }
            speedOptionViews.add(rate to chip)
            gearPanel.addView(
                chip,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { marginEnd = dp(4) },
            )
        }

        // 细竖线分隔语速与框选
        val divider = View(context).apply {
            setBackgroundColor(Color.parseColor("#38FFFFFF"))
        }
        gearPanel.addView(
            divider,
            LinearLayout.LayoutParams(dp(1), dp(16)).apply {
                marginStart = dp(4)
                marginEnd = dp(6)
            },
        )

        val cropChip = TextView(context).apply {
            text = "框选"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setOnClickListener {
                performLightHaptic()
                gearExpanded = false
                gearPanel.visibility = View.GONE
                gearButton.visibility = View.GONE
                onSwitchToManualSelect()
            }
        }
        gearPanel.addView(
            cropChip,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        refreshSpeedChipStyles()

        addView(
            gearPanel,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                .apply { topMargin = dp(42) },
        )

        if (initialActiveRectInBitmap != null) {
            enterDirectReadingMode(initialActiveRectInBitmap)
        }
    }

    fun enterReadingMode() {
        if (readingMode) return
        readingMode = true
        gearExpanded = false
        cancelView.visibility = View.GONE
        gearButton.visibility = View.GONE
        gearPanel.visibility = View.GONE
        hintView.visibility = View.VISIBLE
        hintView.text = "正在识别…"
        hintView.alpha = 0.86f
        selectionView.enterReadingMode()
    }

    fun enterDirectReadingMode(activeRectInBitmap: Rect) {
        readingMode = true
        gearExpanded = false
        cancelView.visibility = View.GONE
        gearButton.visibility = View.GONE
        gearPanel.visibility = View.GONE
        hintView.visibility = View.VISIBLE
        hintView.text = "正在识别…"
        hintView.alpha = 0.86f
        selectionView.enterDirectReadingMode(activeRectInBitmap)
    }

    /** 原地切回当前静止截屏的手动拖框模式（无需重新截屏，随时自由框选任意区域）。 */
    fun switchToManualSelectionMode() {
        readingMode = false
        gearExpanded = false
        gearButton.visibility = View.GONE
        gearPanel.visibility = View.GONE
        cancelView.visibility = View.VISIBLE
        hintView.visibility = View.VISIBLE
        hintView.text = "拖动框选文字，松手自动朗读"
        hintView.alpha = 0.94f
        hintView.background = buildPillDrawable(
            fillColor = Color.parseColor("#CC101822"),
            strokeColor = Color.parseColor("#554FC3F7"),
        )
        selectionView.exitReadingModeToManualSelect()
    }

    fun updateSpeechRate(rate: Float) {
        currentSpeechRate = rate
        refreshSpeedChipStyles()
    }

    fun updateReadingStatus(phase: PlaybackPhase, statusText: String) {
        lastPhase = phase
        lastStatusText = statusText
        if (!readingMode) return
        if (selectionView.isWaitingForPendingTap()) return
        when (phase) {
            PlaybackPhase.PREPARING -> {
                gearExpanded = false
                gearButton.visibility = View.GONE
                gearPanel.visibility = View.GONE
                hintView.visibility = View.VISIBLE
                hintView.text = statusText.ifBlank { "正在准备…" }
                hintView.alpha = 0.86f
            }

            PlaybackPhase.SPEAKING -> {
                // 朗读时彻底清屏：不显示顶部提示文字，不显示任何常驻按钮
                gearExpanded = false
                hintView.visibility = View.GONE
                gearButton.visibility = View.GONE
                gearPanel.visibility = View.GONE
            }

            PlaybackPhase.PAUSED -> {
                // 暂停时也不显示啰嗦提示文字，仅顶部安静浮现极简小齿轮（点开展开语速与框选）
                hintView.visibility = View.GONE
                if (gearExpanded) {
                    gearButton.visibility = View.GONE
                    gearPanel.visibility = View.VISIBLE
                    refreshSpeedChipStyles()
                } else {
                    gearPanel.visibility = View.GONE
                    gearButton.visibility = View.VISIBLE
                }
            }

            PlaybackPhase.IDLE -> Unit
        }
    }

    private fun refreshSpeedChipStyles() {
        for ((preset, tv) in speedOptionViews) {
            val isActive = abs(currentSpeechRate - preset) <= 0.08f
            if (isActive) {
                tv.setTextColor(themeAccentColor)
                tv.background = GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    setColor(themeActiveChipFill)
                }
            } else {
                tv.setTextColor(Color.parseColor("#D8FFFFFF"))
                tv.background = null
            }
        }
    }

    private fun performLightHaptic() {
        try {
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        } catch (_: Exception) {
        }
    }

    fun updateHighlightBoxes(boxes: List<TextBox>) {
        if (!readingMode) return
        selectionView.setHighlightBoxes(boxes)
    }

    fun updateInteractiveClauses(clauses: List<InteractiveClause>) {
        selectionView.setInteractiveClauses(clauses)
    }

    fun updateOcrMorePending(pending: Boolean) {
        selectionView.setOcrMorePending(pending)
    }

    private fun buildPillDrawable(fillColor: Int, strokeColor: Int, radiusDp: Float = 20f): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(radiusDp)
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }

    /** 自绘极简圆形小齿轮图标（矢量抗锯齿，无 Emoji 字体差异，克制精致）。 */
    private class GearIconView(
        context: Context,
        strokeColor: Int,
    ) : View(context) {
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#CC101822")
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = strokeColor
            strokeWidth = dp(1.1f)
        }
        private val gearRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#EEFFFFFF")
            strokeWidth = dp(2.0f)
        }
        private val toothPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.parseColor("#EEFFFFFF")
            strokeWidth = dp(2.6f)
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val outerR = min(width, height) * 0.5f - dp(1.5f)
            canvas.drawCircle(cx, cy, outerR, bgPaint)
            canvas.drawCircle(cx, cy, outerR, borderPaint)

            // 绘制 8 齿极简齿轮轮廓
            val ringR = dp(5.2f)
            val toothInner = ringR + dp(1.1f)
            val toothOuter = ringR + dp(3.1f)
            canvas.drawCircle(cx, cy, ringR, gearRingPaint)
            for (k in 0 until 8) {
                val angle = Math.toRadians(k * 45.0)
                val cosA = cos(angle).toFloat()
                val sinA = sin(angle).toFloat()
                canvas.drawLine(
                    cx + cosA * toothInner,
                    cy + sinA * toothInner,
                    cx + cosA * toothOuter,
                    cy + sinA * toothOuter,
                    toothPaint,
                )
            }
        }
    }

    private class SelectionView(
        context: Context,
        private val screenBitmap: Bitmap,
        private val highlightTheme: HighlightColorTheme,
        private val onSelection: (Bitmap, Int, Int) -> Unit,
        private val onCancel: () -> Unit,
        private val onTogglePause: () -> Unit,
        private val onTapClause: (Int) -> Unit,
        private val onStopReading: () -> Unit,
        private val onPendingTapStateChanged: (Boolean) -> Unit,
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

        private val windowLoc = IntArray(2)
        private val bitmapDestRect = Rect()
        private val selection = RectF()
        private val frozenSelection = RectF()
        private val drawRects = mutableListOf<RectF>()
        private val clickableClauses = mutableListOf<Pair<Int, List<RectF>>>()

        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
        private val minWidth = dp(36f)
        private val minHeight = dp(24f)
        private val highlightRadius = dp(6f)
        private val highlightPadX = dp(4f)
        private val highlightPadY = dp(1.5f)
        private val clauseHitSlopX = dp(6f)
        private val clauseHitSlopY = dp(8f)
        private val bottomGestureZonePx = dp(44f)
        private val bottomSwipeUpExitPx = dp(36f)
        private val readingSwipeUpStopPx = dp(56f)

        private var dragging = false
        private var startX = 0f
        private var startY = 0f
        private var readingMode = false
        private var directFullScreenMode = false
        private var directBitmapRect: Rect? = null
        private var readingTapDownX = 0f
        private var readingTapDownY = 0f
        private var readingTapValid = false
        private var downInBottomGestureZone = false
        private var swipeUpStopped = false
        private var ocrMorePending = false
        private var hasPendingTap = false
        private var pendingTapX = 0f
        private var pendingTapY = 0f
        private var currentBitmapBoxes: List<TextBox> = emptyList()
        private var currentInteractiveClauses: List<InteractiveClause> = emptyList()

        fun isWaitingForPendingTap(): Boolean = hasPendingTap

        fun enterReadingMode() {
            readingMode = true
            directFullScreenMode = false
            dragging = false
            applyAdaptiveHighlightColors()
            updateBitmapDestRect()
            rebuildDrawRects()
            rebuildClickableClauses()
            invalidate()
        }

        fun enterDirectReadingMode(activeRectInBitmap: Rect) {
            readingMode = true
            directFullScreenMode = true
            directBitmapRect = Rect(activeRectInBitmap)
            dragging = false
            updateBitmapDestRect()
            syncDirectFrozenSelection()
            applyAdaptiveHighlightColors()
            rebuildDrawRects()
            rebuildClickableClauses()
            invalidate()
        }

        fun exitReadingModeToManualSelect() {
            readingMode = false
            directFullScreenMode = false
            directBitmapRect = null
            dragging = false
            ocrMorePending = false
            hasPendingTap = false
            currentBitmapBoxes = emptyList()
            currentInteractiveClauses = emptyList()
            drawRects.clear()
            clickableClauses.clear()
            selection.setEmpty()
            frozenSelection.setEmpty()
            invalidate()
        }

        fun setHighlightBoxes(boxes: List<TextBox>) {
            if (currentBitmapBoxes == boxes) return
            currentBitmapBoxes = boxes
            rebuildDrawRects()
            invalidate()
        }

        fun setInteractiveClauses(clauses: List<InteractiveClause>) {
            currentInteractiveClauses = clauses
            rebuildClickableClauses()
            if (hasPendingTap) {
                val hit = findTappedClauseIndex(pendingTapX, pendingTapY)
                if (hit >= 0) {
                    clearPendingTap()
                    onTapClause(hit)
                }
            }
        }

        fun setOcrMorePending(pending: Boolean) {
            ocrMorePending = pending
            if (!pending && hasPendingTap) {
                val tx = pendingTapX
                val ty = pendingTapY
                clearPendingTap()
                val hit = findTappedClauseIndex(tx, ty)
                if (hit >= 0) {
                    onTapClause(hit)
                }
            }
        }

        private fun clearPendingTap() {
            if (hasPendingTap) {
                hasPendingTap = false
                onPendingTapStateChanged(false)
            }
        }

        private fun syncDirectFrozenSelection() {
            val rect = directBitmapRect ?: return
            if (width <= 0 || height <= 0 || screenBitmap.isRecycled || screenBitmap.width <= 0 || screenBitmap.height <= 0) return
            if (bitmapDestRect.isEmpty) updateBitmapDestRect()
            val scaleX = bitmapDestRect.width().toFloat() / screenBitmap.width.toFloat()
            val scaleY = bitmapDestRect.height().toFloat() / screenBitmap.height.toFloat()
            frozenSelection.set(
                (bitmapDestRect.left + rect.left * scaleX).coerceIn(0f, width.toFloat()),
                (bitmapDestRect.top + rect.top * scaleY).coerceIn(0f, height.toFloat()),
                (bitmapDestRect.left + rect.right * scaleX).coerceIn(0f, width.toFloat()),
                (bitmapDestRect.top + rect.bottom * scaleY).coerceIn(0f, height.toFloat()),
            )
        }

        override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
            super.onLayout(changed, left, top, right, bottom)
            updateBitmapDestRect()
            if (directFullScreenMode) {
                syncDirectFrozenSelection()
                applyAdaptiveHighlightColors()
            }
            if (readingMode) {
                rebuildDrawRects()
                rebuildClickableClauses()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateBitmapDestRect()
            if (directFullScreenMode) {
                syncDirectFrozenSelection()
                applyAdaptiveHighlightColors()
            }
            if (readingMode) {
                rebuildDrawRects()
                rebuildClickableClauses()
            }
        }

        /**
         * 将全屏截屏 Bitmap 1:1 像素对齐到物理屏幕坐标：
         * - 搭配 fitInsetsTypes = 0 时 windowLoc 为 (0, 0) 且宽高完全一致，零压缩零抖动；
         * - 即使少数机型仍给悬浮窗保留顶部/底部 inset，也按物理原点 (-locX, -locY) 精确对齐，杜绝画面错位。
         */
        private fun updateBitmapDestRect() {
            if (width <= 0 || height <= 0 || screenBitmap.isRecycled || screenBitmap.width <= 0 || screenBitmap.height <= 0) {
                bitmapDestRect.set(0, 0, width, height)
                return
            }
            getLocationOnScreen(windowLoc)
            val sameOrientation = (width >= height) == (screenBitmap.width >= screenBitmap.height)
            val widthClose = abs(width - screenBitmap.width) <= (screenBitmap.width * 0.08f)
            if (sameOrientation && widthClose) {
                bitmapDestRect.set(
                    -windowLoc[0],
                    -windowLoc[1],
                    -windowLoc[0] + screenBitmap.width,
                    -windowLoc[1] + screenBitmap.height,
                )
            } else {
                bitmapDestRect.set(0, 0, width, height)
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (screenBitmap.isRecycled) return
            if (bitmapDestRect.isEmpty) updateBitmapDestRect()

            canvas.drawBitmap(screenBitmap, null, bitmapDestRect, null)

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
                        swipeUpStopped = false
                        downInBottomGestureZone = event.y >= height - bottomGestureZonePx
                    }

                    MotionEvent.ACTION_MOVE -> {
                        if (!swipeUpStopped) {
                            val dx = event.x - readingTapDownX
                            val dy = event.y - readingTapDownY
                            val triggeredBottom = downInBottomGestureZone && dy < -bottomSwipeUpExitPx
                            // 静止跟读态下，屏幕任意位置手指轻轻往上滑（准备翻下一屏）即刻停止并收起浮层留在原软件
                            val triggeredSwipeUp = dy < -readingSwipeUpStopPx && abs(dy) > abs(dx) * 1.25f
                            if (triggeredBottom || triggeredSwipeUp) {
                                swipeUpStopped = true
                                downInBottomGestureZone = false
                                readingTapValid = false
                                onStopReading()
                                return true
                            }
                        }
                        if (readingTapValid &&
                            (abs(event.x - readingTapDownX) > touchSlop * 2 || abs(event.y - readingTapDownY) > touchSlop * 2)
                        ) {
                            readingTapValid = false
                        }
                    }

                    MotionEvent.ACTION_UP -> {
                        val wasTap = readingTapValid && !swipeUpStopped
                        readingTapValid = false
                        downInBottomGestureZone = false
                        swipeUpStopped = false
                        if (wasTap) {
                            handleReadingTap(event.x, event.y)
                        }
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        // 系统全面屏底部上滑回桌面/多任务时，SystemUI 会拦截手势并下发 ACTION_CANCEL；
                        // 此时自动停止并关闭静止画面，让用户丝滑回到桌面。
                        val wasBottomHomeSwipe = downInBottomGestureZone && !swipeUpStopped
                        readingTapValid = false
                        downInBottomGestureZone = false
                        swipeUpStopped = false
                        if (wasBottomHomeSwipe) {
                            onStopReading()
                        }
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

        private fun handleReadingTap(tapX: Float, tapY: Float) {
            if (!frozenSelection.isEmpty && !frozenSelection.contains(tapX, tapY)) {
                // 点击选区框外（或全屏模式的顶/底裁切留边）→ 切换总体暂停/继续
                clearPendingTap()
                onTogglePause()
                return
            }

            // 点击阅读区域内部：优先命中带 8dp 舒适热区的文字短句 → 立刻跳到该句连续往后读
            val hitClauseIdx = findTappedClauseIndex(tapX, tapY)
            if (hitClauseIdx >= 0) {
                clearPendingTap()
                onTapClause(hitClauseIdx)
                return
            }

            // 全屏两段式识别期间，若用户手速极快提前点了还在后台识字的下半屏，记住点击坐标待 0.3s 认完自动跳读
            if (ocrMorePending) {
                val maxKnownBottom = clickableClauses.maxOfOrNull { pair ->
                    pair.second.maxOfOrNull { it.bottom } ?: 0f
                } ?: 0f
                if (tapY > maxKnownBottom + clauseHitSlopY) {
                    pendingTapX = tapX
                    pendingTapY = tapY
                    hasPendingTap = true
                    onPendingTapStateChanged(true)
                    return
                }
            }

            // 点击非文字纯空白处 → 切换暂停/继续
            clearPendingTap()
            onTogglePause()
        }

        private fun findTappedClauseIndex(tapX: Float, tapY: Float): Int {
            var bestClauseIdx = -1
            var bestDist = Float.MAX_VALUE
            for ((globalIdx, rects) in clickableClauses) {
                for (r in rects) {
                    if (tapX in (r.left - clauseHitSlopX)..(r.right + clauseHitSlopX) &&
                        tapY in (r.top - clauseHitSlopY)..(r.bottom + clauseHitSlopY)
                    ) {
                        val dy = when {
                            tapY < r.top -> r.top - tapY
                            tapY > r.bottom -> tapY - r.bottom
                            else -> 0f
                        }
                        val dx = when {
                            tapX < r.left -> r.left - tapX
                            tapX > r.right -> tapX - r.right
                            else -> 0f
                        }
                        val dist = dy * 2f + dx
                        if (dist < bestDist) {
                            bestDist = dist
                            bestClauseIdx = globalIdx
                        }
                    }
                }
            }
            return bestClauseIdx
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
            if (bitmapDestRect.isEmpty) updateBitmapDestRect()

            val destW = bitmapDestRect.width().coerceAtLeast(1).toFloat()
            val destH = bitmapDestRect.height().coerceAtLeast(1).toFloat()
            val scaleX = screenBitmap.width.toFloat() / destW
            val scaleY = screenBitmap.height.toFloat() / destH
            val left = ((selection.left - bitmapDestRect.left) * scaleX).toInt().coerceIn(0, screenBitmap.width - 1)
            val top = ((selection.top - bitmapDestRect.top) * scaleY).toInt().coerceIn(0, screenBitmap.height - 1)
            val right = ((selection.right - bitmapDestRect.left) * scaleX).toInt().coerceIn(left + 1, screenBitmap.width)
            val bottom = ((selection.bottom - bitmapDestRect.top) * scaleY).toInt().coerceIn(top + 1, screenBitmap.height)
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

        private fun bitmapBoxToViewRect(box: TextBox, withHighlightPadding: Boolean): RectF? {
            if (screenBitmap.isRecycled || screenBitmap.width <= 0 || screenBitmap.height <= 0) return null
            if (bitmapDestRect.isEmpty) updateBitmapDestRect()
            val scaleX = bitmapDestRect.width().toFloat() / screenBitmap.width.toFloat()
            val scaleY = bitmapDestRect.height().toFloat() / screenBitmap.height.toFloat()
            val padX = if (withHighlightPadding) highlightPadX else 0f
            val padY = if (withHighlightPadding) highlightPadY else 0f
            val minLeft = if (frozenSelection.isEmpty) 0f else frozenSelection.left
            val minTop = if (frozenSelection.isEmpty) 0f else frozenSelection.top
            val maxRight = if (frozenSelection.isEmpty) width.toFloat() else frozenSelection.right
            val maxBottom = if (frozenSelection.isEmpty) height.toFloat() else frozenSelection.bottom

            val l = (bitmapDestRect.left + box.left * scaleX - padX).coerceIn(minLeft, maxRight)
            val t = (bitmapDestRect.top + box.top * scaleY - padY).coerceIn(minTop, maxBottom)
            val r = (bitmapDestRect.left + box.right * scaleX + padX).coerceIn(l + 2f, maxRight)
            val b = (bitmapDestRect.top + box.bottom * scaleY + padY).coerceIn(t + 2f, maxBottom)
            return RectF(l, t, r, b)
        }

        private fun rebuildDrawRects() {
            drawRects.clear()
            if (width <= 0 || height <= 0) return
            for (box in currentBitmapBoxes) {
                bitmapBoxToViewRect(box, withHighlightPadding = true)?.let { drawRects.add(it) }
            }
        }

        private fun rebuildClickableClauses() {
            clickableClauses.clear()
            if (width <= 0 || height <= 0) return
            for (clause in currentInteractiveClauses) {
                val rects = clause.boxes.mapNotNull { bitmapBoxToViewRect(it, withHighlightPadding = false) }
                if (rects.isNotEmpty()) {
                    clickableClauses.add(clause.globalIndex to rects)
                }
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
            if (bitmapDestRect.isEmpty) updateBitmapDestRect()
            val area = if (frozenSelection.isEmpty) RectF(0f, 0f, width.toFloat(), height.toFloat()) else frozenSelection
            val scaleX = screenBitmap.width.toFloat() / bitmapDestRect.width().coerceAtLeast(1).toFloat()
            val scaleY = screenBitmap.height.toFloat() / bitmapDestRect.height().coerceAtLeast(1).toFloat()
            val left = ((area.left - bitmapDestRect.left) * scaleX).toInt().coerceIn(0, screenBitmap.width - 1)
            val top = ((area.top - bitmapDestRect.top) * scaleY).toInt().coerceIn(0, screenBitmap.height - 1)
            val right = ((area.right - bitmapDestRect.left) * scaleX).toInt().coerceIn(left + 1, screenBitmap.width)
            val bottom = ((area.bottom - bitmapDestRect.top) * scaleY).toInt().coerceIn(top + 1, screenBitmap.height)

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
