package com.liweimin.ttsreader.core

/**
 * 短句切分与朗读进度-屏幕坐标对齐器：
 * 1. 按逗号/分号/句号/问号/感叹号/冒号/换行将朗读片段拆为舒适的短句（过长无标点句按视觉折行或词界微切）；
 * 2. 优先用 Edge-TTS 毫秒级 WordBoundary 精确对齐每个短句的开始时间；
 * 3. 若边界元数据缺失或降级本地朗读，按字符与标点停顿权重平滑估算时间轴。
 */
object ReadHighlightAligner {

    private val hardBreakChars = setOf('。', '！', '？', '!', '?', '\n', '…')
    private val softBreakChars = setOf('，', ',', '；', ';', '：', ':')
    private val pauseBreakChars = setOf('、')
    private val closingQuoteChars = setOf('”', '’', '」', '』', '）', ')', '】', ']', '》', '>', '"', '\'')

    /** 将一段待朗读的 chunk 切分为短句区间（[start, end) 为 chunk 内的字符偏移）。 */
    fun splitIntoClauseRanges(
        chunkText: String,
        lineIndicesInChunk: List<Int>? = null,
    ): List<IntRange> {
        if (chunkText.isBlank()) return emptyList()
        val rawRanges = mutableListOf<IntRange>()
        var start = skipLeadingSpaces(chunkText, 0)
        var nonPunctCount = 0
        var i = start

        while (i < chunkText.length) {
            val ch = chunkText[i]
            if (!ch.isWhitespace() && !isPunctuationOrSymbol(ch)) {
                nonPunctCount++
            }

            val isHard = isHardBoundary(chunkText, i)
            val isSoft = !isHard && isSoftBoundary(chunkText, i, nonPunctCount)
            val isPause = !isHard && !isSoft && ch in pauseBreakChars && nonPunctCount >= 8

            if (isHard || isSoft || isPause) {
                var end = i + 1
                // 把紧随其后的闭引号/右括号归入当前短句，避免孤立标点单独成句
                while (end < chunkText.length && chunkText[end] in closingQuoteChars) {
                    end++
                }
                if (end > start) {
                    rawRanges.add(start until end)
                }
                start = skipLeadingSpaces(chunkText, end)
                i = start
                nonPunctCount = 0
                continue
            }
            i++
        }

        if (start < chunkText.length) {
            val trimmedEnd = trimTrailingSpaces(chunkText, start, chunkText.length)
            if (trimmedEnd > start) {
                rawRanges.add(start until trimmedEnd)
            }
        }

        // 对超长无标点短句按视觉折行 / 空格 / 固定字数再细分，防止一次高亮三大行
        val finalRanges = mutableListOf<IntRange>()
        for (range in rawRanges) {
            finalRanges.addAll(subdivideLongClause(chunkText, range, lineIndicesInChunk))
        }
        return finalRanges
    }

    /** 为 OCR 原文 chunk 生成带屏幕矩形的短句列表。 */
    fun buildClausesForChunk(
        document: OcrDocument,
        chunkText: String,
        chunkStartInDoc: Int,
    ): List<HighlightClause> {
        val safeDocStart = chunkStartInDoc.coerceIn(0, document.text.length)
        val lineIndices = List(chunkText.length) { offset ->
            document.lineIndices.getOrElse(safeDocStart + offset) { -1 }
        }
        val ranges = splitIntoClauseRanges(chunkText, lineIndices)
        return ranges.mapNotNull { r ->
            val subText = chunkText.substring(r.first, r.last + 1).trim()
            if (subText.isEmpty()) return@mapNotNull null
            val boxes = document.boxesForRange(safeDocStart + r.first, safeDocStart + r.last + 1)
            HighlightClause(
                startInChunk = r.first,
                endInChunk = r.last + 1,
                text = subText,
                boxes = boxes,
            )
        }
    }

    /**
     * 为英译中后的文档构建虚拟“逐字符坐标映射”，让译文短句对应到原英文句子的屏幕位置：
     * - Google 翻译返回精确逐句对照 (zh, en)；
     * - MyMemory 返回分段对照 (zh, en)；
     * - 找不到精确英文子串时按位置比例回退映射，保证翻译场景也能流畅跟读高亮。
     */
    fun mapTranslatedDocument(
        originalDoc: OcrDocument,
        translatedText: String,
        alignedPairs: List<Pair<String, String>>,
    ): OcrDocument {
        if (translatedText.isEmpty() || originalDoc.text.isEmpty()) {
            return OcrDocument(translatedText, List(translatedText.length) { null }, List(translatedText.length) { -1 })
        }

        val charBoxes = MutableList<TextBox?>(translatedText.length) { null }
        val lineIndices = MutableList(translatedText.length) { -1 }

        // 先按逐句对照把译文每个句子区间映射到英文原文的屏幕区间
        var zhCursor = 0
        var enCursor = 0
        val mappedRanges = mutableListOf<Pair<IntRange, IntRange>>()

        for ((zhRaw, enRaw) in alignedPairs) {
            val zh = zhRaw.trim()
            val en = enRaw.trim()
            if (zh.isEmpty()) continue

            val zhPos = translatedText.indexOf(zh, startIndex = zhCursor)
            if (zhPos < 0) continue
            val zhEnd = (zhPos + zh.length).coerceAtMost(translatedText.length)
            zhCursor = zhEnd

            if (en.isNotEmpty()) {
                val enPos = findSegmentInOriginal(originalDoc.text, en, enCursor)
                if (enPos >= 0) {
                    val enEnd = (enPos + en.length).coerceAtMost(originalDoc.text.length)
                    mappedRanges.add((zhPos until zhEnd) to (enPos until enEnd))
                    enCursor = enEnd
                }
            }
        }

        if (mappedRanges.isNotEmpty()) {
            for ((zhRange, enRange) in mappedRanges) {
                val zhLen = (zhRange.last - zhRange.first + 1).coerceAtLeast(1)
                val enLen = (enRange.last - enRange.first + 1).coerceAtLeast(1)
                for (offset in 0 until zhLen) {
                    val enIdx = (enRange.first + (offset.toLong() * enLen / zhLen).toInt())
                        .coerceIn(enRange.first, enRange.last)
                    charBoxes[zhRange.first + offset] = originalDoc.charBoxes.getOrNull(enIdx)
                    lineIndices[zhRange.first + offset] = originalDoc.lineIndices.getOrElse(enIdx) { -1 }
                }
            }
        }

        // 未覆盖的字符按整体进度比例兜底映射
        val origLen = originalDoc.text.length
        for (idx in translatedText.indices) {
            if (charBoxes[idx] == null && !translatedText[idx].isWhitespace()) {
                val mappedIdx = (idx.toLong() * origLen / translatedText.length.coerceAtLeast(1))
                    .toInt()
                    .coerceIn(0, origLen - 1)
                charBoxes[idx] = originalDoc.charBoxes.getOrNull(mappedIdx)
                lineIndices[idx] = originalDoc.lineIndices.getOrElse(mappedIdx) { -1 }
            }
        }

        return OcrDocument(translatedText, charBoxes, lineIndices)
    }

    /**
     * 结合 Edge-TTS WordBoundary 与音频总时长，为每个短句生成单调递增且带精确结束时间的时间轴：
     * - 有 WordBoundary 时优先精确匹配各短句首词开始时间与末词结束时间（单句点读绝不截字也不串下一句）；
     * - 遇到数字/缩写读音展开导致个别短句未直接命中时，按前后锚点插值补齐；
     * - 无 WordBoundary 时自动降级为基于时长与标点权重的平滑时间轴。
     */
    fun buildTimedCues(
        chunkText: String,
        clauses: List<HighlightClause>,
        wordBoundaries: List<WordTiming>,
        audioDurationMs: Long,
        globalStartIndex: Int = 0,
    ): List<TimedHighlightCue> {
        val visibleClauses = clauses.filter { it.boxes.isNotEmpty() }
        if (visibleClauses.isEmpty()) return emptyList()
        val totalMs = audioDurationMs.coerceAtLeast(300L)
        if (visibleClauses.size == 1) {
            return listOf(
                TimedHighlightCue(
                    startMs = 0L,
                    endMs = totalMs,
                    boxes = visibleClauses.first().boxes,
                    globalClauseIndex = globalStartIndex,
                )
            )
        }

        if (wordBoundaries.isEmpty()) {
            return buildWeightedFallbackCues(visibleClauses, totalMs, globalStartIndex)
        }

        val matchedWords = matchWordBoundariesToChunk(chunkText, wordBoundaries)
        if (matchedWords.isEmpty()) {
            return buildWeightedFallbackCues(visibleClauses, totalMs, globalStartIndex)
        }

        val clauseStartMs = LongArray(visibleClauses.size) { -1L }
        val clauseLastWordEndMs = LongArray(visibleClauses.size) { -1L }
        var wordCursor = 0
        for ((idx, clause) in visibleClauses.withIndex()) {
            while (wordCursor < matchedWords.size && matchedWords[wordCursor].charPos < clause.startInChunk) {
                wordCursor++
            }
            var firstFound = false
            var scan = wordCursor
            while (scan < matchedWords.size && matchedWords[scan].charPos < clause.endInChunk) {
                val mw = matchedWords[scan]
                if (!firstFound) {
                    clauseStartMs[idx] = mw.offsetMs
                    firstFound = true
                }
                clauseLastWordEndMs[idx] = maxOf(clauseLastWordEndMs[idx], mw.endMs)
                scan++
            }
            wordCursor = scan
        }

        // 首句立刻随音频开始点亮，消除开头 ~50ms 空白感
        clauseStartMs[0] = 0L

        // 对未直接命中词边界的短句（如纯数字/符号被读音展开）在前后锚点之间按权重插值
        var i = 1
        while (i < clauseStartMs.size) {
            if (clauseStartMs[i] >= 0L) {
                i++
                continue
            }
            val gapStart = i
            var gapEnd = i
            while (gapEnd < clauseStartMs.size && clauseStartMs[gapEnd] < 0L) {
                gapEnd++
            }
            val prevAnchorMs = clauseStartMs[gapStart - 1]
            val nextAnchorMs = if (gapEnd < clauseStartMs.size) clauseStartMs[gapEnd] else totalMs
            val spanMs = (nextAnchorMs - prevAnchorMs).coerceAtLeast(0L)

            val weights = DoubleArray(gapEnd - gapStart + 1) { k ->
                estimateClauseWeight(visibleClauses[gapStart - 1 + k].text)
            }
            val totalWeight = weights.sum().coerceAtLeast(1.0)
            var accWeight = weights[0]
            for (k in gapStart until gapEnd) {
                clauseStartMs[k] = prevAnchorMs + (spanMs * (accWeight / totalWeight)).toLong()
                accWeight += weights[k - gapStart + 1]
            }
            i = gapEnd
        }

        // 保证开始时间严格非递减且不超过音频时长
        val normalizedStarts = LongArray(visibleClauses.size)
        var lastMs = 0L
        for (idx in visibleClauses.indices) {
            val t = clauseStartMs[idx].coerceIn(lastMs, totalMs)
            normalizedStarts[idx] = t
            lastMs = t
        }

        // 计算每句精准结束时间：优先使用该句末词 endMs + 90ms 自然尾音，并严格钳制在下一句开始前 40ms 处
        val result = ArrayList<TimedHighlightCue>(visibleClauses.size)
        for (idx in visibleClauses.indices) {
            val startMs = normalizedStarts[idx]
            val nextStartMs = if (idx + 1 < visibleClauses.size) normalizedStarts[idx + 1] else totalMs
            val maxSafeEnd = if (idx + 1 < visibleClauses.size) {
                (nextStartMs - 40L).coerceAtLeast(startMs + 80L).coerceAtMost(nextStartMs)
            } else {
                totalMs
            }
            val rawWordEnd = clauseLastWordEndMs[idx]
            val endMs = if (rawWordEnd > startMs) {
                (rawWordEnd + 90L).coerceIn(startMs + 80L, maxSafeEnd.coerceAtLeast(startMs + 80L))
            } else {
                maxSafeEnd
            }.coerceAtMost(totalMs)

            result.add(
                TimedHighlightCue(
                    startMs = startMs,
                    endMs = endMs,
                    boxes = visibleClauses[idx].boxes,
                    globalClauseIndex = globalStartIndex + idx,
                )
            )
        }
        return result
    }

    /** 根据当前字符位置查找所属短句的屏幕矩形（供 Android 本地 TTS onRangeStart 使用）。 */
    fun boxesForCharOffset(clauses: List<HighlightClause>, charOffsetInChunk: Int): List<TextBox>? {
        if (clauses.isEmpty()) return null
        val exact = clauses.firstOrNull { charOffsetInChunk in it.startInChunk until it.endInChunk && it.boxes.isNotEmpty() }
        if (exact != null) return exact.boxes
        val nearest = clauses.lastOrNull { it.startInChunk <= charOffsetInChunk && it.boxes.isNotEmpty() }
        return nearest?.boxes ?: clauses.firstOrNull { it.boxes.isNotEmpty() }?.boxes
    }

    private data class MatchedWord(val charPos: Int, val offsetMs: Long, val endMs: Long)

    private fun matchWordBoundariesToChunk(
        chunkText: String,
        wordBoundaries: List<WordTiming>,
    ): List<MatchedWord> {
        val sorted = wordBoundaries.sortedBy { it.offsetMs }
        val matched = ArrayList<MatchedWord>(sorted.size)
        var cursor = 0

        for (wb in sorted) {
            val needle = wb.text.trim()
            if (needle.isEmpty()) continue
            val searchLimit = minOf(chunkText.length, cursor + maxOf(28, needle.length * 3))
            val found = findSubsequenceInWindow(chunkText, needle, cursor, searchLimit)
            if (found != null) {
                matched.add(MatchedWord(charPos = found.first, offsetMs = wb.offsetMs, endMs = wb.endMs))
                cursor = found.second
            }
        }
        return matched
    }

    private fun findSubsequenceInWindow(
        haystack: String,
        needle: String,
        start: Int,
        endLimit: Int,
    ): Pair<Int, Int>? {
        if (start >= endLimit || needle.isEmpty()) return null
        // 1. 先在窗口内做大小写不敏感直接匹配
        val direct = haystack.indexOf(needle, startIndex = start, ignoreCase = true)
        if (direct in start until endLimit && direct + needle.length <= haystack.length) {
            return direct to (direct + needle.length)
        }

        // 2. 去掉词内部空白和标点后再匹配（适配英文带连字符/撇号或中文带空格情况）
        val compactNeedle = needle.filter { !it.isWhitespace() && !isPunctuationOrSymbol(it) }.lowercase()
        if (compactNeedle.isEmpty()) return null

        var i = start
        while (i < endLimit) {
            if (haystack[i].lowercaseChar() == compactNeedle[0]) {
                var hi = i
                var ni = 0
                while (hi < haystack.length && ni < compactNeedle.length) {
                    val hc = haystack[hi]
                    if (hc.isWhitespace() || isPunctuationOrSymbol(hc)) {
                        hi++
                        continue
                    }
                    if (hc.lowercaseChar() != compactNeedle[ni]) break
                    hi++
                    ni++
                }
                if (ni == compactNeedle.length) {
                    return i to hi
                }
            }
            i++
        }
        return null
    }

    private fun buildWeightedFallbackCues(
        clauses: List<HighlightClause>,
        totalMs: Long,
        globalStartIndex: Int,
    ): List<TimedHighlightCue> {
        val weights = clauses.map { estimateClauseWeight(it.text) }
        val totalWeight = weights.sum().coerceAtLeast(1.0)
        var acc = 0.0
        val starts = LongArray(clauses.size) { idx ->
            val s = if (idx == 0) 0L else (totalMs * (acc / totalWeight)).toLong().coerceIn(0L, totalMs)
            acc += weights[idx]
            s
        }
        return clauses.mapIndexed { idx, clause ->
            val startMs = starts[idx]
            val endMs = if (idx + 1 < clauses.size) {
                (starts[idx + 1] - 40L).coerceAtLeast(startMs + 80L).coerceAtMost(totalMs)
            } else {
                totalMs
            }
            TimedHighlightCue(
                startMs = startMs,
                endMs = endMs,
                boxes = clause.boxes,
                globalClauseIndex = globalStartIndex + idx,
            )
        }
    }

    private fun estimateClauseWeight(text: String): Double {
        var weight = 0.0
        for (ch in text) {
            weight += when {
                ch.isWhitespace() -> 0.15
                ch in hardBreakChars -> 4.5
                ch in softBreakChars -> 2.8
                ch in pauseBreakChars -> 1.8
                ch in '\u3400'..'\u9fff' -> 1.15
                ch.isLetterOrDigit() -> 0.55
                else -> 0.3
            }
        }
        return weight.coerceAtLeast(1.0)
    }

    private fun isHardBoundary(text: String, index: Int): Boolean {
        val ch = text[index]
        if (ch in hardBreakChars) return true
        // 英文句号：避开小数点 3.14 或域名
        if (ch == '.') {
            val prevDigit = index > 0 && text[index - 1].isDigit()
            val nextDigit = index + 1 < text.length && text[index + 1].isDigit()
            if (prevDigit && nextDigit) return false
            val atEndOrSpace = index + 1 >= text.length || text[index + 1].isWhitespace() || text[index + 1] in closingQuoteChars
            return atEndOrSpace
        }
        return false
    }

    private fun isSoftBoundary(text: String, index: Int, nonPunctCount: Int): Boolean {
        val ch = text[index]
        if (ch !in softBreakChars) return false
        // 避开千分位数字 1,000 或时间 12:30
        if (ch == ',' || ch == ':') {
            val prevDigit = index > 0 && text[index - 1].isDigit()
            val nextDigit = index + 1 < text.length && text[index + 1].isDigit()
            if (prevDigit && nextDigit) return false
        }
        // 防止 1~2 字超短前缀（如“嗯，”“但，”）一闪而过
        return nonPunctCount >= 3
    }

    private fun subdivideLongClause(
        text: String,
        range: IntRange,
        lineIndices: List<Int>?,
    ): List<IntRange> {
        val len = range.last - range.first + 1
        val sub = text.substring(range.first, range.last + 1)
        val isMostlyLatin = sub.count { it in 'a'..'z' || it in 'A'..'Z' } > len / 2
        // 尊重真实标点：普通跨 2~2.5 行的完整短句（<= 38 中文字 / <= 86 英文字符）绝不在换行处硬劈，
        // 避免把行尾 1~5 字短尾巴或跨行词（如“看起来”）拆成两块高亮。
        val maxLen = if (isMostlyLatin) 86 else 38
        val minTailLen = if (isMostlyLatin) 14 else 6
        if (len <= maxLen) return listOf(range)

        val pieces = mutableListOf<IntRange>()
        var cur = range.first
        while (cur <= range.last) {
            val remaining = range.last - cur + 1
            if (remaining <= maxLen + minTailLen) {
                val end = trimTrailingSpaces(text, cur, range.last + 1)
                if (end > cur) pieces.add(cur until end)
                break
            }
            val minPieceLen = if (isMostlyLatin) 24 else 12
            val target = cur + (maxLen * 0.70).toInt().coerceAtLeast(minPieceLen)
            val maxSplitPos = minOf(range.last + 1 - minTailLen, cur + maxLen)
            var splitAt = -1

            // 1. 优先在视觉折行边界切分，但严禁切出不足 minTailLen 的孤儿尾巴
            if (lineIndices != null && target < maxSplitPos) {
                for (pos in target until maxSplitPos) {
                    val prevLine = lineIndices.getOrElse(pos - 1) { -1 }
                    val curLine = lineIndices.getOrElse(pos) { -1 }
                    if (prevLine >= 0 && curLine >= 0 && curLine != prevLine) {
                        splitAt = pos
                        break
                    }
                }
            }
            // 2. 其次找空格（避免切断英文单词）
            if (splitAt < 0 && target < maxSplitPos) {
                for (pos in maxSplitPos - 1 downTo target) {
                    if (text[pos].isWhitespace()) {
                        splitAt = pos + 1
                        break
                    }
                }
            }
            if (splitAt < 0) {
                // 3. 均衡拆分：若剩余不到 2 段，尽量对半切，避免前长后短
                splitAt = if (remaining <= maxLen * 2) {
                    cur + remaining / 2
                } else {
                    target.coerceAtMost(maxSplitPos)
                }
            }

            val pieceEnd = trimTrailingSpaces(text, cur, splitAt)
            if (pieceEnd > cur) {
                pieces.add(cur until pieceEnd)
            }
            cur = skipLeadingSpaces(text, splitAt)
        }
        return pieces
    }

    private fun findSegmentInOriginal(original: String, segment: String, startCursor: Int): Int {
        val direct = original.indexOf(segment, startIndex = startCursor, ignoreCase = true)
        if (direct >= 0) return direct
        val prefix = segment.take(18).trim()
        if (prefix.length >= 4) {
            val approx = original.indexOf(prefix, startIndex = startCursor, ignoreCase = true)
            if (approx >= 0) return approx
        }
        return -1
    }

    private fun skipLeadingSpaces(text: String, from: Int): Int {
        var idx = from
        while (idx < text.length && text[idx].isWhitespace()) idx++
        return idx
    }

    private fun trimTrailingSpaces(text: String, start: Int, endExclusive: Int): Int {
        var idx = endExclusive
        while (idx > start && text[idx - 1].isWhitespace()) idx--
        return idx
    }

    private fun isPunctuationOrSymbol(ch: Char): Boolean {
        return ch in hardBreakChars ||
            ch in softBreakChars ||
            ch in pauseBreakChars ||
            ch in closingQuoteChars ||
            ch in "“‘「『（(【[《<—–-·•●▪/\\|@#\$%^&*+=~`"
    }
}
