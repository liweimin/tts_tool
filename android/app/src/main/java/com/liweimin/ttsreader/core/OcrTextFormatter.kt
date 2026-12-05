package com.liweimin.ttsreader.core

internal object OcrTextFormatter {
    data class Line(
        val text: String,
        val verticalBounds: IntRange? = null,
        val horizontalBounds: IntRange? = null,
        val charBoxes: List<TextBox>? = null,
    )

    private data class BlockStats(
        val medianHeight: Float,
        val bodyLeft: Int,
        val bodyRight: Int,
        val bodyWidth: Int,
        val minNormalGap: Int?,
    )

    private val cjkSpaceRegex = Regex(
        "([\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])\\s+(?=[\\u4e00-\\u9fff\\u3000-\\u303f\\uff00-\\uffef])",
    )
    private val listItemStart = Regex(
        """^(?:[•●▪◆◇■□▸▹►▶]\s*|[-*]\s+|\d{1,3}(?:[、．)）]|\.\s+|\.(?=[\u4e00-\u9fffA-Za-z]))|[（(][\d一二三四五六七八九十]+[)）]|[一二三四五六七八九十]+、|[①-⑳]|第[一二三四五六七八九十\d]+[、.：:，,])""",
    )

    // AI 引用上角标清洗规则（严格避免误伤正常正文数字如 2026年、3.14、iPhone 16、第1点）
    private val unicodeSuperscriptRegex = Regex("[⁰¹²³⁴⁵⁶⁷⁸⁹⁺⁻⁽⁾]+")
    private val bracketCitationRegex = Regex("""(?:\[\s*\d{1,3}(?:\s*[,，\-–~]\s*\d{1,3})*\s*]|【\s*\d{1,3}(?:\s*[,，\-–~]\s*\d{1,3})*\s*】)""")
    private val inlineCircledCitationRegex = Regex("(?<=[^\\s])[①-⑳]+")
    private val postPunctCitationRegex = Regex(
        """(?<=[。！？…；”」』）】])(\s*\d{1,2})(?=$|\s|[\u4e00-\u9fff，,。！？；：”」』）])""",
    )
    private val abbreviationEndRegex = Regex("""(?i)(?:^|[\s(])(?:Mr|Mrs|Ms|Dr|Prof|Jr|Sr|St|vs|etc|e\.g|i\.e)\.$""")
    private val decimalOrVersionEndRegex = Regex("""\d\.\d+$""")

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

    /** 使用外部全屏参考行计算的布局统计来格式化子区块（用于两段式流水线保持一致的断句精度）。 */
    fun formatLinesWithReference(
        lines: List<Line>,
        referenceLines: List<Line>,
        startLineIdx: Int = 0,
    ): OcrDocument = formatBlockWithBoxes(lines, startLineIdx, computeBlockStats(referenceLines))

    private fun formatBlockWithBoxes(
        lines: List<Line>,
        startLineIdx: Int,
        providedStats: BlockStats? = null,
    ): OcrDocument {
        val sb = StringBuilder()
        val boxes = mutableListOf<TextBox?>()
        val lineIds = mutableListOf<Int>()
        val stats = providedStats ?: computeBlockStats(lines)
        var previous: Line? = null
        var previousCleanedText = ""

        for ((localIdx, line) in lines.withIndex()) {
            val cleaned = cleanLineWithBoxes(line)
            if (cleaned.first.isEmpty()) {
                previous = null
                previousCleanedText = ""
                continue
            }

            if (sb.isNotEmpty()) {
                val previousLine = previous
                if (previousLine == null ||
                    listItemStart.containsMatchIn(cleaned.first) ||
                    shouldStartNewParagraph(previousLine, previousCleanedText, line, cleaned.first, stats)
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
            previousCleanedText = cleaned.first
        }
        return OcrDocument(sb.toString(), boxes, lineIds)
    }

    private fun cleanLine(line: String): String {
        val stripped = stripCitationsFromString(line.trim())
        return cjkSpaceRegex.replace(stripped.trim(), "$1")
    }

    private fun stripCitationsFromString(text: String): String {
        if (text.isEmpty()) return text
        var result = unicodeSuperscriptRegex.replace(text, "")
        result = bracketCitationRegex.replace(result, "")
        result = inlineCircledCitationRegex.replace(result, "")
        result = postPunctCitationRegex.replace(result, "")
        return result
    }

    private fun cleanLineWithBoxes(line: Line): Pair<String, List<TextBox?>> {
        val raw = line.text
        var start = 0
        while (start < raw.length && raw[start].isWhitespace()) start++
        var end = raw.length
        while (end > start && raw[end - 1].isWhitespace()) end--
        if (start >= end) return "" to emptyList()

        val sourceBoxes = resolveSourceBoxes(line)
        val trimmed = raw.substring(start, end)
        val keepMask = BooleanArray(trimmed.length) { true }

        // 按字符掩码精准剥离 AI 上角标引用，同时保持剩余每个字符与原始屏幕框 1:1 对齐
        markMatchesRemoved(trimmed, unicodeSuperscriptRegex, keepMask)
        markMatchesRemoved(trimmed, bracketCitationRegex, keepMask)
        markMatchesRemoved(trimmed, inlineCircledCitationRegex, keepMask)
        markGroup1Removed(trimmed, postPunctCitationRegex, keepMask)

        val filteredChars = StringBuilder(trimmed.length)
        val filteredBoxes = ArrayList<TextBox?>(trimmed.length)
        for (idx in trimmed.indices) {
            if (keepMask[idx]) {
                filteredChars.append(trimmed[idx])
                filteredBoxes.add(sourceBoxes?.getOrNull(start + idx))
            }
        }

        // 剥离角标后再次裁掉首尾空白
        var fStart = 0
        while (fStart < filteredChars.length && filteredChars[fStart].isWhitespace()) fStart++
        var fEnd = filteredChars.length
        while (fEnd > fStart && filteredChars[fEnd - 1].isWhitespace()) fEnd--
        if (fStart >= fEnd) return "" to emptyList()

        val sb = StringBuilder(fEnd - fStart)
        val keptBoxes = ArrayList<TextBox?>(fEnd - fStart)

        var i = fStart
        while (i < fEnd) {
            val ch = filteredChars[i]
            if (ch.isWhitespace()) {
                var wsEnd = i
                while (wsEnd < fEnd && filteredChars[wsEnd].isWhitespace()) wsEnd++
                val leftChar = sb.lastOrNull()
                val rightChar = if (wsEnd < fEnd) filteredChars[wsEnd] else null
                if (leftChar != null && rightChar != null && leftChar.isCjkCleanTarget() && rightChar.isCjkCleanTarget()) {
                    // 与 cjkSpaceRegex 完全一致：去掉两个中日韩/全角字符之间的多余空格
                    i = wsEnd
                    continue
                }
                while (i < wsEnd) {
                    sb.append(filteredChars[i])
                    keptBoxes.add(filteredBoxes[i])
                    i++
                }
            } else {
                sb.append(ch)
                keptBoxes.add(filteredBoxes[i])
                i++
            }
        }
        return sb.toString() to keptBoxes
    }

    private fun markMatchesRemoved(text: String, regex: Regex, keepMask: BooleanArray) {
        for (match in regex.findAll(text)) {
            for (idx in match.range) {
                if (idx in keepMask.indices) keepMask[idx] = false
            }
        }
    }

    private fun markGroup1Removed(text: String, regex: Regex, keepMask: BooleanArray) {
        for (match in regex.findAll(text)) {
            val group = match.groups[1] ?: continue
            for (idx in group.range) {
                if (idx in keepMask.indices) keepMask[idx] = false
            }
        }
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

    private fun computeBlockStats(lines: List<Line>): BlockStats {
        val heights = mutableListOf<Int>()
        val lefts = mutableListOf<Int>()
        val rights = mutableListOf<Int>()
        val gaps = mutableListOf<Int>()

        var prev: Line? = null
        for (line in lines) {
            val v = line.verticalBounds
            if (v != null) {
                val h = (v.last - v.first).coerceAtLeast(1)
                heights.add(h)
                val prevV = prev?.verticalBounds
                if (prevV != null) {
                    val prevH = (prevV.last - prevV.first).coerceAtLeast(1)
                    val ratio = maxOf(h, prevH).toFloat() / minOf(h, prevH).toFloat()
                    val gap = v.first - prevV.last
                    if (gap > 0 && ratio < 1.22f) {
                        gaps.add(gap)
                    }
                }
            }
            val hb = line.horizontalBounds
            if (hb != null) {
                lefts.add(hb.first)
                rights.add(hb.last)
            }
            prev = line
        }

        val sortedHeights = heights.sorted()
        val medianH = if (sortedHeights.isEmpty()) 24f else sortedHeights[sortedHeights.size / 2].toFloat()

        val sortedLefts = lefts.sorted()
        val bodyLeft = if (sortedLefts.isEmpty()) 0 else sortedLefts[(sortedLefts.size * 0.25).toInt().coerceIn(0, sortedLefts.lastIndex)]

        val sortedRights = rights.sorted()
        val bodyRight = if (sortedRights.isEmpty()) 0 else sortedRights[(sortedRights.size * 0.85).toInt().coerceIn(0, sortedRights.lastIndex)]

        val sortedGaps = gaps.sorted()
        // 取较小的正常行距（第 25 百分位）作为同段折行基准间距
        val minNormalGap = if (sortedGaps.size >= 2) {
            sortedGaps[(sortedGaps.size * 0.25).toInt().coerceIn(0, sortedGaps.lastIndex)]
        } else {
            null
        }

        return BlockStats(
            medianHeight = medianH,
            bodyLeft = bodyLeft,
            bodyRight = bodyRight,
            bodyWidth = (bodyRight - bodyLeft).coerceAtLeast(1),
            minNormalGap = minNormalGap,
        )
    }

    private fun Char.isCjkCleanTarget(): Boolean =
        this in '\u4e00'..'\u9fff' || this in '\u3000'..'\u303f' || this in '\uff00'..'\uffef'

    /**
     * 综合判定上一行与下一行是「同一句自然折行」还是「独立标题 / 另起一句新段」：
     * 1. 字号跳变 >= 22%（大标题 → 正文，或正文 → 新标题）：无句号也强制分段；
     * 2. 上一行明显未排满（宽 < 段落宽 72% 且右侧留白足够放下下一行开头词）：排版的硬换行证明，强制分段；
     * 3. 垂直间距显著大于块内正常折行间距（>= 1.65x 基准行距）或 >= 3x 字高：强制分段；
     * 4. 下一行有明显首行缩进（如中文空两格）：强制分段；
     * 5. 上一行以真实句末标点结尾（排除 1.5 / v0.3 / Mr. 等）且间距/缩进满足条件：分段；
     * 6. 其余情况（排满右边界、字号一致、行距正常、无句末标点）：判定为同一句自然折行，无缝拼接。
     */
    private fun shouldStartNewParagraph(
        previous: Line,
        previousText: String,
        next: Line,
        nextText: String,
        stats: BlockStats? = null,
    ): Boolean {
        val previousY = previous.verticalBounds ?: return false
        val nextY = next.verticalBounds ?: return false
        val prevHeight = (previousY.last - previousY.first).coerceAtLeast(1)
        val nextHeight = (nextY.last - nextY.first).coerceAtLeast(1)
        val lineHeight = maxOf(prevHeight, nextHeight)
        val gap = nextY.first - previousY.last

        // 1. 标题与正文分离：字号高度跳变 >= 22%（如大标题后紧跟小字正文，或正文后出现大字二级标题）
        val heightRatio = maxOf(prevHeight, nextHeight).toFloat() / minOf(prevHeight, nextHeight).toFloat()
        if (heightRatio >= 1.22f) return true

        val previousX = previous.horizontalBounds
        val nextX = next.horizontalBounds
        if (previousX == null || nextX == null) {
            return nextY.first <= previousY.first || gap >= lineHeight
        }

        if (nextY.first + nextY.last <= previousY.first + previousY.last || gap >= 3 * lineHeight) return true
        if (previousX.last < nextX.first || nextX.last < previousX.first) return true

        val refLeft = stats?.bodyLeft?.takeIf { it > 0 } ?: minOf(previousX.first, nextX.first)
        val refRight = maxOf(stats?.bodyRight ?: 0, nextX.last, previousX.last)
        val refWidth = (refRight - refLeft).coerceAtLeast(1)
        val prevWidth = (previousX.last - previousX.first).coerceAtLeast(1)

        // 2. 明显的首行缩进（下一行向右缩进 >= 1.35 字高，而上一行顶格）
        val nextIndent = nextX.first - refLeft
        val prevIndent = previousX.first - refLeft
        if (nextIndent >= nextHeight * 1.35f && prevIndent < nextHeight * 0.8f) {
            return true
        }

        // 3. 排版硬换行证明：上一行明显未排满（< 满行宽 72%），且右侧留白足够放下下一行开头字/词
        val trailingSpace = refRight - previousX.last
        val firstTokenWidth = estimateFirstTokenWidth(nextText, nextHeight.toFloat())
        val clearlyShortLine = prevWidth < refWidth * 0.72f &&
            trailingSpace > maxOf(nextHeight * 3.5f, firstTokenWidth + nextHeight * 1.5f)
        if (clearlyShortLine) {
            return true
        }

        // 4. 相对行距突变：明显大于同块正文正常折行行距（如无标点小标题后空了一段）
        val minNormalGap = stats?.minNormalGap
        if (minNormalGap != null && minNormalGap > 0 &&
            gap >= minNormalGap * 1.65f && gap >= lineHeight * 1.1f
        ) {
            return true
        }

        // 5. 句末标点结尾 + 传统段距/右端收缩/缩进判定
        if (gap < lineHeight || !endsWithRealSentencePunct(previousText)) return false

        return gap >= 2 * lineHeight || nextX.first - previousX.first > lineHeight / 2 ||
            nextX.last - previousX.last > 2 * lineHeight
    }

    private fun estimateFirstTokenWidth(nextText: String, charHeight: Float): Float {
        val trimmed = nextText.trimStart()
        if (trimmed.isEmpty()) return charHeight
        val first = trimmed[0]
        if (first.isCjk() || first in '（'..'】') {
            return charHeight * 1.15f
        }
        var len = 0
        while (len < trimmed.length && !trimmed[len].isWhitespace() && !trimmed[len].isCjk()) {
            len++
        }
        return (len.coerceAtLeast(1) * charHeight * 0.62f).coerceAtMost(charHeight * 5.5f)
    }

    internal fun endsWithRealSentencePunct(text: String): Boolean {
        val trimmed = text.trimEnd()
        if (trimmed.isEmpty()) return false
        var idx = trimmed.lastIndex
        while (idx > 0 && trimmed[idx] in closingWrappers) {
            idx--
        }
        val ch = trimmed[idx]
        if (ch in strongSentenceEnd) return true
        if (ch == '.') {
            val prefix = trimmed.substring(0, idx + 1)
            if (decimalOrVersionEndRegex.containsMatchIn(prefix)) return false
            if (abbreviationEndRegex.containsMatchIn(prefix)) return false
            return true
        }
        return false
    }

    private fun needsSpace(left: Char, right: Char): Boolean =
        !left.isCjk() && !right.isCjk() && left !in "([{“‘-" && right !in ",.;:!?%)]}”’"

    private fun Char.isCjk(): Boolean = this in '\u3400'..'\u9fff' ||
        this in '\uf900'..'\ufaff' || this in '\u3000'..'\u303f' || this in '\uff01'..'\uff60'

    private val strongSentenceEnd = setOf('。', '！', '？', '!', '?', '…')
    private val closingWrappers = setOf('”', '’', '」', '』', '）', ')', '】', ']', '》', '"', '\'')
}
