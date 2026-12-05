package com.liweimin.ttsreader.core

import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt

internal object PaddleOcrPostProcessor {
    data class Box(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        val width get() = right - left
        val height get() = bottom - top
        val centerY get() = top + height / 2

        fun overlapsHorizontally(other: Box): Boolean = left < other.right && other.left < right

        fun union(other: Box) = Box(
            minOf(left, other.left), minOf(top, other.top),
            maxOf(right, other.right), maxOf(bottom, other.bottom),
        )
    }

    data class Region(
        val crop: Box,
        val lineBounds: IntRange,
        val inkHorizontalBounds: IntRange = crop.left..crop.right,
    )

    data class DecodedChar(
        val text: String,
        val startStep: Int,
        val endStep: Int,
    )

    data class CtcDecodeResult(
        val text: String,
        val chars: List<DecodedChar>,
        val totalSteps: Int,
    )

    fun textRegions(
        scores: FloatBuffer,
        width: Int,
        height: Int,
        imageWidth: Int,
        imageHeight: Int,
    ): List<Region> {
        require(width > 0 && height > 0 && scores.limit() == width * height)
        val rawBoxes = detectBoxes(scores, width, height)
            .sortedWith(compareBy<Box> { it.centerY }.thenBy { it.left })
        val boxes = filterRaisedSuperscriptBoxes(rawBoxes)
        val lines = mergeSameRow(boxes)
        return lines.map { line ->
            val margin = (line.width.toFloat() * line.height * UNCLIP_RATIO /
                (2 * (line.width + line.height))).roundToInt().coerceAtLeast(1)
            // Keep expanded crops from taking pixels out of the adjacent text line.
            var top = (line.top - margin).coerceAtLeast(0)
            var bottom = (line.bottom + margin).coerceAtMost(height)
            for (other in lines) {
                if (other === line || !line.overlapsHorizontally(other)) continue
                if (other.bottom <= line.top) top = maxOf(top, (other.bottom + line.top) / 2)
                if (other.top >= line.bottom) bottom = minOf(bottom, (line.bottom + other.top) / 2)
            }
            val crop = Box(
                (line.left - margin).coerceAtLeast(0) * imageWidth / width,
                top * imageHeight / height,
                scaleEnd((line.right + margin).coerceAtMost(width), imageWidth, width),
                scaleEnd(bottom, imageHeight, height),
            )
            Region(
                crop = crop,
                lineBounds = (line.top * imageHeight / height)..scaleEnd(line.bottom, imageHeight, height),
                inkHorizontalBounds = (line.left * imageWidth / width)..scaleEnd(line.right, imageWidth, width),
            )
        }.filter { it.crop.width >= 2 && it.crop.height >= 2 }
    }

    private fun detectBoxes(scores: FloatBuffer, width: Int, height: Int): List<Box> {
        val visited = BooleanArray(width * height)
        val pending = IntArray(visited.size)
        val boxes = mutableListOf<Box>()

        for (pixel in visited.indices) {
            if (visited[pixel] || scores[pixel] <= PIXEL_THRESHOLD) continue
            var left = pixel % width
            var right = left
            var top = pixel / width
            var bottom = top
            var score = 0f
            var read = 0
            var count = 1
            pending[0] = pixel
            visited[pixel] = true

            while (read < count) {
                val index = pending[read++]
                val x = index % width
                val y = index / width
                left = minOf(left, x)
                right = maxOf(right, x)
                top = minOf(top, y)
                bottom = maxOf(bottom, y)
                score += scores[index]

                for (row in maxOf(0, y - 1)..minOf(height - 1, y + 1)) {
                    for (column in maxOf(0, x - 1)..minOf(width - 1, x + 1)) {
                        val neighbor = row * width + column
                        if (!visited[neighbor] && scores[neighbor] > PIXEL_THRESHOLD) {
                            visited[neighbor] = true
                            pending[count++] = neighbor
                        }
                    }
                }
            }

            val box = Box(left, top, right + 1, bottom + 1)
            if (minOf(box.width, box.height) >= 3 && score / count >= BOX_THRESHOLD) {
                boxes.add(box)
                if (boxes.size >= MAX_BOXES) break
            }
        }
        return boxes
    }

    /**
     * 过滤 AI 回答中常见的独立极小上角标框（如紧贴句末右上角悬浮的微型引用编号）：
     * 必须同时满足：高度 <= 宿主行高 60%、宽度紧凑、中心明显位于宿主上半部且底边不到主行底部、
     * 紧贴宿主右侧或行内右上角，确保绝不误伤句号/逗号（偏下）或正常短字（如“一”居中）。
     */
    internal fun filterRaisedSuperscriptBoxes(boxes: List<Box>): List<Box> {
        if (boxes.size < 2) return boxes
        return boxes.filter { candidate ->
            val isSuperscript = boxes.any { host ->
                if (host === candidate) return@any false
                if (host.height < 6) return@any false
                val clearlyShorter = candidate.height * 10 <= host.height * 6
                val compactWidth = candidate.width * 10 <= host.height * 16
                val raisedUpperHalf = candidate.centerY < host.top + (host.height * 42) / 100 &&
                    candidate.bottom <= host.top + (host.height * 68) / 100 &&
                    candidate.top >= host.top - host.height / 2
                val horizontallyAdjacent = candidate.left >= host.left &&
                    candidate.left <= host.right + (host.height * 13) / 10
                clearlyShorter && compactWidth && raisedUpperHalf && horizontallyAdjacent
            }
            !isSuperscript
        }
    }

    private fun mergeSameRow(boxes: List<Box>): List<Box> {
        val rows = mutableListOf<Box>()
        for (box in boxes) {
            val match = rows.indexOfLast { row ->
                val height = minOf(row.height, box.height)
                val gap = maxOf(row.left, box.left) - minOf(row.right, box.right)
                abs(row.centerY - box.centerY) * 2 <= height && gap <= height * 2
            }
            if (match >= 0) rows[match] = rows[match].union(box) else rows.add(box)
        }
        return rows.sortedWith(compareBy<Box> { it.centerY }.thenBy { it.left })
    }

    fun decodeCtc(tokens: LongBuffer, alphabet: List<String>): String =
        decodeCtcWithSteps(tokens, alphabet).text

    fun decodeCtcWithSteps(tokens: LongBuffer, alphabet: List<String>): CtcDecodeResult {
        val startPos = tokens.position()
        val endPos = tokens.limit()
        val totalSteps = (endPos - startPos).coerceAtLeast(0)
        val chars = mutableListOf<DecodedChar>()
        val sb = StringBuilder()
        var previous = 0

        for (step in 0 until totalSteps) {
            val token = tokens[startPos + step]
            require(token in 0..alphabet.size.toLong())
            val label = token.toInt()
            if (label != 0) {
                if (label != previous) {
                    val piece = alphabet[label - 1]
                    sb.append(piece)
                    chars.add(DecodedChar(text = piece, startStep = step, endStep = step + 1))
                } else if (chars.isNotEmpty()) {
                    val last = chars[chars.lastIndex]
                    chars[chars.lastIndex] = last.copy(endStep = step + 1)
                }
            }
            previous = label
        }
        return CtcDecodeResult(text = sb.toString(), chars = chars, totalSteps = totalSteps)
    }

    /**
     * 将单行 CTC 识别结果的时间步映射为全屏截屏上的逐字符包围框：
     * - 利用相邻字符中心的中点做 Voronoi 水平切分，兼顾中英文宽度差异与间距；
     * - 边界吸附到紧贴字体的 inkBounds，避免把 crop 外扩的空白也高亮出来。
     */
    fun mapCharBoxes(
        decoded: CtcDecodeResult,
        region: Region,
        resizedWidth: Int,
        paddedWidth: Int,
        offsetX: Int = 0,
        offsetY: Int = 0,
    ): List<TextBox> {
        if (decoded.text.isEmpty()) return emptyList()
        val rawTop = (region.lineBounds.first + offsetY).toFloat()
        val rawBottom = (region.lineBounds.last + offsetY).toFloat().coerceAtLeast(rawTop + 2f)
        val rawHeight = (rawBottom - rawTop).coerceAtLeast(4f)
        val cropTop = (region.crop.top + offsetY).toFloat()
        val cropBottom = (region.crop.bottom + offsetY).toFloat()
        val cropLeft = (region.crop.left + offsetX).toFloat()
        val cropRight = (region.crop.right + offsetX).toFloat()

        // DB-Net 检测出的 lineBounds 属于收缩核心区（约占实际字高 65%~75%），
        // 按字高比例适度外扩并钳制在 region.crop（已按行距中线防重叠裁剪）内，
        // 让高亮色块完整包住字形、底边线干净落在字符正下方。
        val top = (rawTop - rawHeight * 0.24f).coerceAtLeast(cropTop)
        val bottom = (rawBottom + rawHeight * 0.28f).coerceAtMost(cropBottom).coerceAtLeast(top + 2f)
        val hMargin = rawHeight * 0.28f
        val inkLeft = ((region.inkHorizontalBounds.first + offsetX).toFloat() - hMargin).coerceAtLeast(cropLeft)
        val inkRight = ((region.inkHorizontalBounds.last + offsetX).toFloat() + hMargin)
            .coerceAtMost(cropRight)
            .coerceAtLeast(inkLeft + 2f)
        val cropWidth = region.crop.width.toFloat().coerceAtLeast(1f)
        val lineHeight = (bottom - top).coerceAtLeast(4f)

        if (decoded.chars.isEmpty() || decoded.totalSteps <= 0 || resizedWidth <= 0 || paddedWidth <= 0) {
            return proportionalCharBoxes(decoded.text, inkLeft, top, inkRight, bottom)
        }

        val activeSteps = (decoded.totalSteps.toFloat() * resizedWidth.toFloat() / paddedWidth.toFloat())
            .coerceAtLeast(1f)
        val centers = FloatArray(decoded.chars.size) { idx ->
            val dc = decoded.chars[idx]
            val midStep = (dc.startStep + dc.endStep) * 0.5f
            val frac = (midStep / activeSteps).coerceIn(0f, 1f)
            (cropLeft + frac * cropWidth).coerceIn(inkLeft, inkRight)
        }

        val estHalfChar = (lineHeight * 0.48f).coerceAtLeast(2f)
        val maxHalfSpan = (lineHeight * 0.85f).coerceAtLeast(4f)
        val boxes = ArrayList<TextBox>(decoded.text.length)

        for (i in decoded.chars.indices) {
            val dc = decoded.chars[i]
            val c = centers[i]
            val left = if (i == 0) {
                minOf(inkLeft, c)
            } else {
                val mid = (centers[i - 1] + c) * 0.5f
                maxOf(mid, c - maxHalfSpan).coerceAtLeast(inkLeft)
            }
            val right = if (i == decoded.chars.lastIndex) {
                maxOf(inkRight, c + estHalfChar * 0.5f).coerceAtMost((region.crop.right + offsetX).toFloat())
            } else {
                val mid = (c + centers[i + 1]) * 0.5f
                minOf(mid, c + maxHalfSpan).coerceAtMost(inkRight)
            }
            val safeRight = right.coerceAtLeast(left + 1f)

            val subLen = dc.text.length
            if (subLen <= 1) {
                boxes.add(TextBox(left, top, safeRight, bottom))
            } else {
                val stepW = (safeRight - left) / subLen.toFloat()
                for (k in 0 until subLen) {
                    boxes.add(TextBox(left + k * stepW, top, left + (k + 1) * stepW, bottom))
                }
            }
        }
        return boxes
    }

    private fun proportionalCharBoxes(
        text: String,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
    ): List<TextBox> {
        val weights = FloatArray(text.length) { i ->
            val ch = text[i]
            when {
                ch.isWhitespace() -> 0.4f
                ch.code <= 0x7F -> 0.55f
                else -> 1.0f
            }
        }
        val total = weights.sum().coerceAtLeast(1f)
        val width = (right - left).coerceAtLeast(1f)
        var acc = 0f
        return List(text.length) { i ->
            val x0 = left + width * (acc / total)
            acc += weights[i]
            val x1 = left + width * (acc / total)
            TextBox(x0, top, x1.coerceAtLeast(x0 + 1f), bottom)
        }
    }

    private fun scaleEnd(value: Int, actual: Int, measured: Int): Int =
        ceil(value * actual.toDouble() / measured).toInt().coerceAtMost(actual)

    private const val PIXEL_THRESHOLD = 0.3f
    private const val BOX_THRESHOLD = 0.6f
    private const val UNCLIP_RATIO = 1.5f
    private const val MAX_BOXES = 1000
}
