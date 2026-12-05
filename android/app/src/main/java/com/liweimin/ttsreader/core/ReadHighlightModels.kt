package com.liweimin.ttsreader.core

/**
 * 纯 Kotlin 坐标矩形（全屏截屏 Bitmap 像素坐标系），避免 core 算法直接依赖 Android Framework，
 * 便于在 JVM 上直接做完整单元测试。
 */
data class TextBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)

    fun offset(dx: Float, dy: Float): TextBox = TextBox(
        left = left + dx,
        top = top + dy,
        right = right + dx,
        bottom = bottom + dy,
    )

    fun union(other: TextBox): TextBox = TextBox(
        left = minOf(left, other.left),
        top = minOf(top, other.top),
        right = maxOf(right, other.right),
        bottom = maxOf(bottom, other.bottom),
    )
}

/** 带有逐字符屏幕坐标映射的 OCR 文档。 */
data class OcrDocument(
    val text: String,
    val charBoxes: List<TextBox?>,
    val lineIndices: List<Int>,
) {
    /** 将 [start, end) 字符区间按视觉行合并为每行 1 个紧凑矩形（跨行自动输出多段矩形）。 */
    fun boxesForRange(start: Int, end: Int): List<TextBox> {
        val safeStart = start.coerceIn(0, text.length)
        val safeEnd = end.coerceIn(safeStart, text.length)
        if (safeStart >= safeEnd) return emptyList()

        val perLine = LinkedHashMap<Int, TextBox>()
        for (i in safeStart until safeEnd) {
            val box = charBoxes.getOrNull(i) ?: continue
            val lineId = lineIndices.getOrNull(i) ?: -1
            val key = if (lineId >= 0) lineId else i
            val existing = perLine[key]
            perLine[key] = if (existing == null) box else existing.union(box)
        }
        return perLine.values.toList()
    }
}

/** Edge-TTS 返回的单个词/句时间边界（毫秒）。 */
data class WordTiming(
    val text: String,
    val offsetMs: Long,
    val durationMs: Long,
) {
    val endMs: Long get() = offsetMs + durationMs.coerceAtLeast(0L)
}

/** 单个可高亮短句（按逗号/句号等标点自然切分）。 */
data class HighlightClause(
    val startInChunk: Int,
    val endInChunk: Int,
    val text: String,
    val boxes: List<TextBox>,
)

/** 供静止画面「指哪读哪」点选命中的全局短句索引。 */
data class InteractiveClause(
    val globalIndex: Int,
    val chunkIndex: Int,
    val clauseIndexInChunk: Int,
    val text: String,
    val boxes: List<TextBox>,
)

/** 带精确起止时间点的高亮帧（支持顺序跟读与单句点读自动停住）。 */
data class TimedHighlightCue(
    val startMs: Long,
    val endMs: Long,
    val boxes: List<TextBox>,
    val globalClauseIndex: Int = -1,
)
