package com.liweimin.ttsreader.core

internal object OcrTextFormatter {
    data class Line(
        val text: String,
        val verticalBounds: IntRange? = null,
        val horizontalBounds: IntRange? = null,
        val charBoxes: List<TextBox>? = null,
    )

    private val cjkSpaceRegex = Regex(
        "([\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])\\s+(?=[\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])",
    )
    private val listItemStart = Regex(
        """^(?:[•●▪]\s*|[-*]\s+|\d{1,3}(?:[、．)）]|\.\s+)|[（(][\d一二三四五六七八九十]+[)）]|[一二三四五六七八九十]+、)""",
    )

    fun cleanLines(text: String): String = text.lineSequence()
        .map(::cleanLine)
        .filter(String::isNotEmpty)
        .joinToString("\n")

    fun joinScreenLines(blocks: List<List<Line>>): String =
        joinScreenLinesWithBoxes(blocks).text

    fun joinScreenLinesWithBoxes(blocks: List<List<Line>>): OcrDocument {
        val sb = StringBuilder()
        val charBoxes = mutableListOf<TextBox?>()
        val lineIndices = mutableListOf<Int>()
        var globalLineIdx = 0

        for (block in blocks) {
            val blockDoc = formatBlockWithBoxes(block, globalLineIdx)
            globalLineIdx += block.size
            if (blockDoc.text.isEmpty()) continue
            if (sb.isNotEmpty()) {
                sb.append('\n')
                charBoxes.add(null)
                lineIndices.add(-1)
            }
            sb.append(blockDoc.text)
            charBoxes.addAll(blockDoc.charBoxes)
            lineIndices.addAll(blockDoc.lineIndices)
        }
        return OcrDocument(sb.toString(), charBoxes, lineIndices)
    }

    private fun formatBlockWithBoxes(lines: List<Line>, startLineIdx: Int): OcrDocument {
        val sb = StringBuilder()
        val boxes = mutableListOf<TextBox?>()
        val lineIds = mutableListOf<Int>()
        var previous: Line? = null

        for ((localIdx, line) in lines.withIndex()) {
            val cleaned = cleanLineWithBoxes(line)
            if (cleaned.first.isEmpty()) {
                previous = null
                continue
            }

            if (sb.isNotEmpty()) {
                val previousLine = previous
                if (previousLine == null || listItemStart.containsMatchIn(cleaned.first) ||
                    hasParagraphGap(previousLine, line)
                ) {
                    sb.append('\n')
                    boxes.add(null)
                    lineIds.add(-1)
                } else if (needsSpace(sb.last(), cleaned.first.first())) {
                    sb.append(' ')
                    boxes.add(null)
                    lineIds.add(-1)
                }
            }
            val currentLineId = startLineIdx + localIdx
            sb.append(cleaned.first)
            boxes.addAll(cleaned.second)
            repeat(cleaned.first.length) { lineIds.add(currentLineId) }
            previous = line
        }
        return OcrDocument(sb.toString(), boxes, lineIds)
    }

    private fun cleanLine(line: String): String = cjkSpaceRegex.replace(line.trim(), "$1")

    private fun cleanLineWithBoxes(line: Line): Pair<String, List<TextBox?>> {
        val raw = line.text
        var start = 0
        while (start < raw.length && raw[start].isWhitespace()) start++
        var end = raw.length
        while (end > start && raw[end - 1].isWhitespace()) end--
        if (start >= end) return "" to emptyList()

        val sourceBoxes = resolveSourceBoxes(line)
        val sb = StringBuilder(end - start)
        val keptBoxes = ArrayList<TextBox?>(end - start)

        var i = start
        while (i < end) {
            val ch = raw[i]
            if (ch.isWhitespace()) {
                var wsEnd = i
                while (wsEnd < end && raw[wsEnd].isWhitespace()) wsEnd++
                val leftChar = sb.lastOrNull()
                val rightChar = if (wsEnd < end) raw[wsEnd] else null
                if (leftChar != null && rightChar != null && leftChar.isCjkCleanTarget() && rightChar.isCjkCleanTarget()) {
                    // 与 cjkSpaceRegex 完全一致：去掉两个中日韩/全角字符之间的多余空格
                    i = wsEnd
                    continue
                }
                while (i < wsEnd) {
                    sb.append(raw[i])
                    keptBoxes.add(sourceBoxes?.getOrNull(i))
                    i++
                }
            } else {
                sb.append(ch)
                keptBoxes.add(sourceBoxes?.getOrNull(i))
                i++
            }
        }
        return sb.toString() to keptBoxes
    }

    private fun resolveSourceBoxes(line: Line): List<TextBox>? {
        val provided = line.charBoxes
        if (provided != null && provided.size == line.text.length) return provided
        val h = line.horizontalBounds ?: return null
        val v = line.verticalBounds ?: return null
        if (line.text.isEmpty()) return null
        val left = h.first.toFloat()
        val right = h.last.toFloat().coerceAtLeast(left + 1f)
        val top = v.first.toFloat()
        val bottom = v.last.toFloat().coerceAtLeast(top + 1f)
        val step = (right - left) / line.text.length.toFloat()
        return List(line.text.length) { idx ->
            TextBox(left + idx * step, top, left + (idx + 1) * step, bottom)
        }
    }

    private fun Char.isCjkCleanTarget(): Boolean =
        this in '\u4e00'..'\u9fff' || this in '\u3000'..'\u303f' || this in '\uff00'..'\uffef'

    private fun hasParagraphGap(previous: Line, next: Line): Boolean {
        val previousY = previous.verticalBounds ?: return false
        val nextY = next.verticalBounds ?: return false
        val lineHeight = maxOf(previousY.last - previousY.first, nextY.last - nextY.first, 1)
        val gap = nextY.first - previousY.last
        val previousX = previous.horizontalBounds
        val nextX = next.horizontalBounds
        if (previousX == null || nextX == null) {
            return nextY.first <= previousY.first || gap >= lineHeight
        }

        if (nextY.first + nextY.last <= previousY.first + previousY.last || gap >= 3 * lineHeight) return true
        if (previousX.last < nextX.first || nextX.last < previousX.first) return true
        if (gap < lineHeight || previous.text.trimEnd().lastOrNull() !in sentenceEnd) return false

        // Paddle reports tight ink bounds. Even a gap twice the ink height can be a
        // visual wrap, so use that threshold only after a complete sentence.
        return gap >= 2 * lineHeight || nextX.first - previousX.first > lineHeight / 2 ||
            nextX.last - previousX.last > 2 * lineHeight
    }

    private fun needsSpace(left: Char, right: Char): Boolean =
        !left.isCjk() && !right.isCjk() && left !in "([{“‘-" && right !in ",.;:!?%)]}”’"

    private fun Char.isCjk(): Boolean = this in '\u3400'..'\u9fff' ||
        this in '\uf900'..'\ufaff' || this in '\u3000'..'\u303f' || this in '\uff01'..'\uff60'

    private val sentenceEnd = setOf('。', '！', '？', '!', '?', '.', '…')
}
