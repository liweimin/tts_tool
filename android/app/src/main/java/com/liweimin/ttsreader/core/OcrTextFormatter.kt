package com.liweimin.ttsreader.core

internal object OcrTextFormatter {
    data class Line(
        val text: String,
        val verticalBounds: IntRange? = null,
        val horizontalBounds: IntRange? = null,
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

    fun joinScreenLines(blocks: List<List<Line>>): String = blocks
        .map(::formatBlock)
        .filter(String::isNotEmpty)
        .joinToString("\n")

    private fun formatBlock(lines: List<Line>): String = buildString {
        var previous: Line? = null
        for (line in lines) {
            val text = cleanLine(line.text)
            if (text.isEmpty()) {
                previous = null
                continue
            }

            if (isNotEmpty()) {
                val previousLine = previous
                if (previousLine == null || listItemStart.containsMatchIn(text) ||
                    hasParagraphGap(previousLine, line)
                ) {
                    append('\n')
                } else if (needsSpace(last(), text.first())) {
                    append(' ')
                }
            }
            append(text)
            previous = line
        }
    }

    private fun cleanLine(line: String): String = cjkSpaceRegex.replace(line.trim(), "$1")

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
