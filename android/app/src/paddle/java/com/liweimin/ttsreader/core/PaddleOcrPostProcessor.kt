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

    data class Region(val crop: Box, val lineBounds: IntRange)

    fun textRegions(
        scores: FloatBuffer,
        width: Int,
        height: Int,
        imageWidth: Int,
        imageHeight: Int,
    ): List<Region> {
        require(width > 0 && height > 0 && scores.limit() == width * height)
        val boxes = detectBoxes(scores, width, height)
            .sortedWith(compareBy<Box> { it.centerY }.thenBy { it.left })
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
            Region(crop, (line.top * imageHeight / height)..scaleEnd(line.bottom, imageHeight, height))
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

    fun decodeCtc(tokens: LongBuffer, alphabet: List<String>): String = buildString {
        var previous = 0
        for (index in tokens.position() until tokens.limit()) {
            val token = tokens[index]
            require(token in 0..alphabet.size.toLong())
            val label = token.toInt()
            if (label != 0 && label != previous) append(alphabet[label - 1])
            previous = label
        }
    }

    private fun scaleEnd(value: Int, actual: Int, measured: Int): Int =
        ceil(value * actual.toDouble() / measured).toInt().coerceAtMost(actual)

    private const val PIXEL_THRESHOLD = 0.3f
    private const val BOX_THRESHOLD = 0.6f
    private const val UNCLIP_RATIO = 1.5f
    private const val MAX_BOXES = 1000
}
