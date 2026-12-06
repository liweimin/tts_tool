package com.liweimin.ttsreader.core

import kotlin.math.abs

/**
 * 统一版面几何 + 轻量语义的 OCR 自然段重组引擎（借鉴 Umi-OCR 段落解析骨架并针对手机阅读强化）：
 * 1. 先按行中心步进（Line Pitch）与列左边界聚类统计基准字高、标准行步进、块内真实右边界与字重基线；
 * 2. 有明确句末标点或列表序号时优先定案；
 * 3. 行尾无句末标点时，融合「物理放不下定律」「行中心步进」「加粗字重/可靠字号」「居中标题」「轻语义特征」
 *    综合打分判定自然折行 vs 标题/换段，彻底解决短尾行框高抖动误拆与同字号加粗标题粘连；
 * 4. 全程维护 1:1 逐字符屏幕坐标框，确保高亮跟读与「指哪读哪」像素级精确对齐。
 */
internal object OcrTextFormatter {
    data class Line(
        val text: String,
        val verticalBounds: IntRange? = null,
        val horizontalBounds: IntRange? = null,
        val charBoxes: List<TextBox>? = null,
        /** 原图文字墨水密度（0f..1f），用于区分同字号加粗小标题与普通正文。 */
        val inkDensity: Float? = null,
    )

    internal data class PitchSample(
        val avgHeight: Float,
        val centerY: Float,
        val left: Int,
        val pitch: Float,
    )

    internal data class LayoutContext(
        val bodyHeight: Float,
        val normalPitch: Float?,
        val pitchSamples: List<PitchSample>,
        val pageLeft: Int,
        val pageRight: Int,
        val bodyInkDensity: Float?,
        val referenceLines: List<Line>,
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
    // 不朗读噪声过滤规则（借鉴 Legado / NVDA / edge-tts 规范化经验，严格 1:1 保持屏幕高亮坐标）
    private val bareUrlRegex = Regex("""(?i)(?:https?://|ftp://)[^\s\u4e00-\u9fff，。！？；：）)】」』》]+""")
    private val wwwUrlRegex = Regex("""(?i)\bwww\.[a-z0-9-]+(?:\.[a-z0-9-]+)+(?:/[^\s\u4e00-\u9fff，。！？；：）)】」』》]*)?""")
    private val mdHeadingPrefixRegex = Regex("""^#{1,6}\s+""")
    private val mdQuotePrefixRegex = Regex("""^>{1,3}\s+""")
    private val unorderedBulletPrefixRegex = Regex("""^(?:[•●▪▫◆◇■□▸▹►▶➤➢➣➜➡➔★☆✓✔✕✖✗✘]\s*|[-*]\s+)""")
    private val mdInlineMarkersRegex = Regex("""\*{2,3}|__|~~|`+""")
    private val repeatedDividerRegex = Regex("""[-=_~*#·•—–─━═|]{3,}""")
    private val standalonePipeRegex = Regex("""(?<=^|\s)\|+(?=$|\s)""")
    private val abbreviationEndRegex = Regex("""(?i)(?:^|[\s(])(?:Mr|Mrs|Ms|Dr|Prof|Jr|Sr|St|vs|etc|e\.g|i\.e)\.$""")
    private val decimalOrVersionEndRegex = Regex("""\d\.\d+$""")

    private val strongSentenceEnd = setOf('。', '！', '？', '!', '?', '…')
    private val closingWrappers = setOf('”', '’', '」', '』', '）', ')', '】', ']', '》', '"', '\'')
    private val continuationEndChars = setOf('，', ',', '、', '；', ';', '（', '(', '“', '「', '『', '《', '【', '—', '–', '-')
    private val noLineStartPunct = setOf('，', ',', '。', '.', '！', '!', '？', '?', '；', ';', '：', ':', '、', '）', ')', '”', '’', '」', '』', '】', ']', '》')
    private val clauseInternalPunct = setOf('，', ',', '。', '！', '!', '？', '?', '；', ';')
    private val unfinishedChineseEndingChars = setOf(
        '的', '了', '着', '过', '在', '和', '与', '及', '或', '并', '且', '而', '但',
        '把', '被', '将', '使', '让', '给', '向', '对', '从', '于', '为', '以',
        '很', '更', '最', '也', '都', '就', '才', '会', '能', '要', '可', '没', '不',
        '这', '那', '其', '所', '若', '如', '比', '像', '像', '到', '得', '地',
    )

    private const val BREAK_SCORE_THRESHOLD = 2.0f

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

    /** 使用外部全屏参考行计算的版面模型来格式化子区块（供两段式流水线保持整屏一致的段落精度）。 */
    fun formatLinesWithReference(
        lines: List<Line>,
        referenceLines: List<Line>,
        startLineIdx: Int = 0,
    ): OcrDocument = formatBlockWithBoxes(lines, startLineIdx, buildLayoutContext(referenceLines))

    /** 供两段式流水线判断：当前已识别行与下一行几何框之间是否为安全的段落/句末切分边界。 */
    fun isSafeStageBreak(
        currentLine: Line,
        nextGeomLine: Line,
        referenceLines: List<Line>,
    ): Boolean {
        val cleanedCurrent = cleanLine(currentLine.text)
        if (cleanedCurrent.isEmpty()) return true
        if (endsWithRealSentencePunct(cleanedCurrent)) return true
        val ctx = buildLayoutContext(referenceLines)
        return shouldStartNewParagraph(
            previous = currentLine,
            previousText = cleanedCurrent,
            next = nextGeomLine,
            nextText = "",
            ctx = ctx,
            nextIsGeomOnly = true,
        )
    }

    private fun formatBlockWithBoxes(
        lines: List<Line>,
        startLineIdx: Int,
        providedCtx: LayoutContext? = null,
    ): OcrDocument {
        val sb = StringBuilder()
        val boxes = mutableListOf<TextBox?>()
        val lineIds = mutableListOf<Int>()
        val ctx = providedCtx ?: buildLayoutContext(lines)
        var previous: Line? = null
        var previousCleanedText = ""

        for ((localIdx, line) in lines.withIndex()) {
            val rawTrimmed = line.text.trimStart()
            val startsListItem = listItemStart.containsMatchIn(rawTrimmed)
            val cleaned = cleanLineWithBoxes(line)
            if (cleaned.first.isEmpty()) {
                previous = null
                previousCleanedText = ""
                continue
            }

            if (sb.isNotEmpty()) {
                val previousLine = previous
                if (previousLine == null ||
                    startsListItem ||
                    listItemStart.containsMatchIn(cleaned.first) ||
                    shouldStartNewParagraph(previousLine, previousCleanedText, line, cleaned.first, ctx)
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

    private fun cleanLine(line: String): String =
        cleanLineWithBoxes(Line(line)).first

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

        // 1. 按字符掩码精准剥离 AI 上角标、网址链接、Markdown 符号与纯装饰分隔线，同时保持剩余每个字符与屏幕框 1:1 对齐
        markMatchesRemoved(trimmed, bareUrlRegex, keepMask)
        markMatchesRemoved(trimmed, wwwUrlRegex, keepMask)
        markMatchesRemoved(trimmed, mdHeadingPrefixRegex, keepMask)
        markMatchesRemoved(trimmed, mdQuotePrefixRegex, keepMask)
        markMatchesRemoved(trimmed, unorderedBulletPrefixRegex, keepMask)
        markMatchesRemoved(trimmed, mdInlineMarkersRegex, keepMask)
        markMatchesRemoved(trimmed, repeatedDividerRegex, keepMask)
        markMatchesRemoved(trimmed, standalonePipeRegex, keepMask)
        markMatchesRemoved(trimmed, unicodeSuperscriptRegex, keepMask)
        markMatchesRemoved(trimmed, bracketCitationRegex, keepMask)
        markMatchesRemoved(trimmed, inlineCircledCitationRegex, keepMask)
        markGroup1Removed(trimmed, postPunctCitationRegex, keepMask)
        markDecorativeSymbolsRemoved(trimmed, keepMask)

        val filteredChars = StringBuilder(trimmed.length)
        val filteredBoxes = ArrayList<TextBox?>(trimmed.length)
        var hasReadableContent = false
        for (idx in trimmed.indices) {
            if (keepMask[idx]) {
                val c = trimmed[idx]
                filteredChars.append(c)
                filteredBoxes.add(sourceBoxes?.getOrNull(start + idx))
                if (!hasReadableContent && (c.isLetterOrDigit() || c.isCjk())) {
                    hasReadableContent = true
                }
            }
        }
        // 纯符号 / 纯链接 / 纯分隔线剥离后无任何可读文字或数字，整行直接跳过
        if (!hasReadableContent) return "" to emptyList()

        // 剥离噪声后再次裁掉首尾空白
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
                    i = wsEnd
                    continue
                }
                // 连续多个空格折叠为 1 个空格（避免删掉网址或图标后留下多空格）
                sb.append(' ')
                keptBoxes.add(filteredBoxes[i])
                i = wsEnd
            } else {
                sb.append(ch)
                keptBoxes.add(filteredBoxes[i])
                i++
            }
        }
        return sb.toString() to keptBoxes
    }

    /**
     * 按 Unicode 类别与区块移除不适合朗读的 Emoji、制表框线、箭头、几何装饰符号与变体选择符，
     * 完整兼容 UTF-16 代理对（同时屏蔽高低代理，不破坏字符串编码与坐标长度），
     * 并严格保留 ℃/°/$/¥/%/±/×/÷ 与行首带圈序号 ①-⑳ 等有意义符号。
     */
    private fun markDecorativeSymbolsRemoved(text: String, keepMask: BooleanArray) {
        var idx = 0
        while (idx < text.length) {
            val cp = Character.codePointAt(text, idx)
            val charCount = Character.charCount(cp)
            if (isDecorativeNonSpokenCodePoint(cp)) {
                for (k in idx until (idx + charCount).coerceAtMost(keepMask.size)) {
                    keepMask[k] = false
                }
            }
            idx += charCount
        }
    }

    private fun isDecorativeNonSpokenCodePoint(cp: Int): Boolean {
        // 明确保留：行首序号 ①-⑳、温度/货币/数学常用符号
        if (cp in 0x2460..0x2473) return false
        if (cp == 0x00B0 || cp == 0x2103 || cp == 0x2109 || cp == 0x00A5 || cp == 0x20AC || cp == 0x00A3) return false
        if (cp == 0x00D7 || cp == 0x00F7 || cp == 0x00B1 || cp == 0x2248 || cp == 0x2264 || cp == 0x2265 || cp == 0x2030) return false
        return when (cp) {
            in 0x1F000..0x1FAFF -> true // Emoji / Pictographs / Emoticons / Transport / Supplemental Symbols
            in 0x2500..0x257F -> true // Box Drawing (┌─┐│└┘)
            in 0x2580..0x259F -> true // Block Elements
            in 0x25A0..0x25FF -> true // Geometric Shapes (■□▪◆◇●○▶▸)
            in 0x2600..0x26FF -> true // Misc Symbols (★☆⚠⚡☀)
            in 0x2700..0x27BF -> true // Dingbats (✓✔✕✖✗✘➜➡✨)
            in 0x2190..0x21FF -> true // Arrows (←↑→↓↔)
            in 0x2B00..0x2BFF -> true // Misc Symbols & Arrows (⭐⬇⬆)
            0xFE0E, 0xFE0F, 0x200D, 0x20E3 -> true // Emoji Variation Selectors / ZWJ / Keycap
            else -> false
        }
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

    internal fun buildLayoutContext(lines: List<Line>): LayoutContext {
        val allHeights = mutableListOf<Int>()
        val wideHeights = mutableListOf<Int>()
        val wideDensities = mutableListOf<Float>()
        val lefts = mutableListOf<Int>()
        val rights = mutableListOf<Int>()

        for (line in lines) {
            val v = line.verticalBounds
            val h = v?.let { (it.last - it.first).coerceAtLeast(1) }
            if (h != null) allHeights.add(h)
            val hb = line.horizontalBounds
            if (hb != null) {
                lefts.add(hb.first)
                rights.add(hb.last)
                val w = (hb.last - hb.first).coerceAtLeast(1)
                if (h != null && w >= h * 4) {
                    wideHeights.add(h)
                    line.inkDensity?.let { wideDensities.add(it) }
                }
            }
        }

        val sortedAllH = allHeights.sorted()
        val rawMedianH = if (sortedAllH.isEmpty()) 24f else sortedAllH[sortedAllH.size / 2].toFloat()
        val sortedWideH = wideHeights.sorted()
        val bodyHeight = if (sortedWideH.isNotEmpty()) {
            sortedWideH[sortedWideH.size / 2].toFloat()
        } else {
            rawMedianH
        }

        val sortedDensities = wideDensities.sorted()
        val bodyInkDensity = if (sortedDensities.isNotEmpty()) {
            sortedDensities[sortedDensities.size / 2]
        } else {
            null
        }

        val sortedLefts = lefts.sorted()
        val pageLeft = if (sortedLefts.isEmpty()) 0 else sortedLefts[(sortedLefts.size * 0.20).toInt().coerceIn(0, sortedLefts.lastIndex)]
        val sortedRights = rights.sorted()
        val pageRight = if (sortedRights.isEmpty()) 0 else sortedRights[(sortedRights.size * 0.85).toInt().coerceIn(0, sortedRights.lastIndex)]

        // 收集中心点到中心点的行步进样本（携带行高与左边缘信息，后续按同字号行过滤，彻底避免小字弹窗/注脚污染正文行步进！）
        val pitchSamples = mutableListOf<PitchSample>()
        var prev: Line? = null
        for (line in lines) {
            val v = line.verticalBounds
            val prevV = prev?.verticalBounds
            if (v != null && prevV != null) {
                val prevCenterY = (prevV.first + prevV.last) * 0.5f
                val nextCenterY = (v.first + v.last) * 0.5f
                val pitch = nextCenterY - prevCenterY
                val prevH = (prevV.last - prevV.first).coerceAtLeast(1).toFloat()
                val nextH = (v.last - v.first).coerceAtLeast(1).toFloat()
                val avgH = (prevH + nextH) * 0.5f
                val horizOk = prev?.horizontalBounds == null || line.horizontalBounds == null ||
                    (prev!!.horizontalBounds!!.last >= line.horizontalBounds!!.first &&
                        line.horizontalBounds!!.last >= prev!!.horizontalBounds!!.first)
                if (horizOk && pitch > avgH * 0.65f && pitch < avgH * 4.5f &&
                    maxOf(prevH, nextH) / minOf(prevH, nextH) < 1.35f
                ) {
                    pitchSamples.add(
                        PitchSample(
                            avgHeight = avgH,
                            centerY = (prevCenterY + nextCenterY) * 0.5f,
                            left = minOf(prev?.horizontalBounds?.first ?: 0, line.horizontalBounds?.first ?: 0),
                            pitch = pitch,
                        ),
                    )
                }
            }
            prev = line
        }

        val sortedAllPitches = pitchSamples.map { it.pitch }.sorted()
        val normalPitch = if (sortedAllPitches.size >= 2) {
            sortedAllPitches[(sortedAllPitches.size * 0.25).toInt().coerceIn(0, sortedAllPitches.lastIndex)]
        } else {
            null
        }

        return LayoutContext(
            bodyHeight = bodyHeight,
            normalPitch = normalPitch,
            pitchSamples = pitchSamples,
            pageLeft = pageLeft,
            pageRight = pageRight,
            bodyInkDensity = bodyInkDensity,
            referenceLines = lines,
        )
    }

    /**
     * 为当前相邻两行计算「同字号基准行步进」：
     * 只采信与当前两行字高相近（±22% 以内）的行步进样本，彻底防止屏幕上存在小字弹窗/时间标签/注脚时
     * 把大字号正文的正常行步进误判成段间距！
     */
    private fun resolveLocalNormalPitch(
        prevHeight: Int,
        nextHeight: Int,
        ctx: LayoutContext,
    ): Float? {
        val targetH = (prevHeight + nextHeight) * 0.5f
        val matched = ctx.pitchSamples
            .filter { sample ->
                val ratio = maxOf(sample.avgHeight, targetH) / minOf(sample.avgHeight, targetH).coerceAtLeast(1f)
                ratio <= 1.22f
            }
            .map { it.pitch }
            .sorted()
        if (matched.size >= 2) {
            return matched[(matched.size * 0.25).toInt().coerceIn(0, matched.lastIndex)]
        }
        if (matched.size == 1) {
            // 仅 1 个同字号样本（就是当前这一对自身），不要用异字号小字去污染它
            return matched[0]
        }
        return ctx.normalPitch
    }

    /**
     * 为相邻两行计算其所属「本地列 / 聊天气泡」的左边缘与右边缘：
     * - 仅聚合同列对齐（左边界相近、垂直距离在合理窗口内）的行，避免全屏大段把较窄聊天气泡/缩进引用块的右边界拉偏；
     * - 若局部列中存在满行正文，则精准还原该列的真实右边界（哪怕上一行是未排满的标题，也能通过下方正文右边界识破）。
     */
    private fun resolveLocalColumnBounds(
        previous: Line,
        next: Line,
        ctx: LayoutContext,
    ): Pair<Int, Int> {
        val prevX = previous.horizontalBounds!!
        val nextX = next.horizontalBounds!!
        val bodyH = ctx.bodyHeight
        val anchorLeft = minOf(prevX.first, nextX.first)
        val anchorCenterY = ((previous.verticalBounds!!.first + previous.verticalBounds!!.last) * 0.5f +
            (next.verticalBounds!!.first + next.verticalBounds!!.last) * 0.5f) * 0.5f

        val alignedLefts = mutableListOf<Int>()
        val alignedRights = mutableListOf<Int>()
        val maxVerticalSpan = (ctx.normalPitch ?: (bodyH * 1.6f)) * 12f

        for (ref in ctx.referenceLines) {
            val rx = ref.horizontalBounds ?: continue
            val rv = ref.verticalBounds ?: continue
            val refCenterY = (rv.first + rv.last) * 0.5f
            if (abs(refCenterY - anchorCenterY) > maxVerticalSpan) continue

            // 左边缘与当前列一致（允许 2.2 字宽内的首行缩进或微小 OCR 偏移）
            val leftDiff = abs(rx.first - anchorLeft)
            if (leftDiff <= bodyH * 2.2f) {
                alignedLefts.add(rx.first)
                alignedRights.add(rx.last)
            }
        }

        if (alignedRights.isEmpty()) {
            return anchorLeft to maxOf(prevX.last, nextX.last)
        }
        alignedLefts.sort()
        alignedRights.sort()
        val colLeft = alignedLefts[(alignedLefts.size * 0.25).toInt().coerceIn(0, alignedLefts.lastIndex)]
        val colRight = alignedRights[(alignedRights.size * 0.85).toInt().coerceIn(0, alignedRights.lastIndex)]
        return colLeft to maxOf(colRight, prevX.last, nextX.last)
    }

    private fun shouldStartNewParagraph(
        previous: Line,
        previousText: String,
        next: Line,
        nextText: String,
        ctx: LayoutContext,
        nextIsGeomOnly: Boolean = false,
    ): Boolean {
        val previousY = previous.verticalBounds ?: return false
        val nextY = next.verticalBounds ?: return false
        val prevHeight = (previousY.last - previousY.first).coerceAtLeast(1)
        val nextHeight = (nextY.last - nextY.first).coerceAtLeast(1)
        val bodyH = ctx.bodyHeight.coerceAtLeast(1f)
        val lineHeight = maxOf(prevHeight, nextHeight)
        val gap = nextY.first - previousY.last

        val previousX = previous.horizontalBounds
        val nextX = next.horizontalBounds
        if (previousX == null || nextX == null) {
            return nextY.first <= previousY.first || gap >= lineHeight
        }

        val prevCenterY = (previousY.first + previousY.last) * 0.5f
        val nextCenterY = (nextY.first + nextY.last) * 0.5f
        val pitch = nextCenterY - prevCenterY

        // ==================== 第一层：明确物理与结构硬规则 ====================
        // 1. 纵向倒退、超大断档或水平完全不重叠（不同栏/不同区域）
        if (nextCenterY <= prevCenterY || gap >= 2.8f * bodyH) return true
        if (previousX.last < nextX.first || nextX.last < previousX.first) return true

        val (colLeft, colRight) = resolveLocalColumnBounds(previous, next, ctx)
        val colWidth = (colRight - colLeft).coerceAtLeast(1)
        val prevWidth = (previousX.last - previousX.first).coerceAtLeast(1)
        val nextWidth = (nextX.last - nextX.first).coerceAtLeast(1)

        val localNormalPitch = resolveLocalNormalPitch(prevHeight, nextHeight, ctx)
        val pitchRatio = localNormalPitch?.takeIf { it > 1f }?.let { pitch / it }
        val prevCharWidth = estimateAverageCharWidth(previousText, prevWidth, bodyH)
        val trailingSpace = (colRight - previousX.last).coerceAtLeast(0).toFloat()

        // 2. 明显首行缩进（下一行向右缩进 >= 1.30 字高，而上一行顶格且下一行不是居中短标题）
        val nextIndent = nextX.first - colLeft
        val prevIndent = previousX.first - colLeft
        val nextLooksCentered = isHorizontallyCentered(nextX, colLeft, colRight, bodyH)
        if (!nextLooksCentered && nextIndent >= bodyH * 1.30f && prevIndent < bodyH * 0.75f) {
            return true
        }

        // 3. 明确段距跃升（行中心步进 >= 同字号标准步进 1.28 倍，且存在可见行间隙）
        //    完全免疫极短尾行框高抖动，也绝不被屏幕上小字弹窗/注脚拉偏
        if (pitchRatio != null && pitchRatio >= 1.28f && gap >= bodyH * 0.55f) {
            return true
        }

        // 4. 上一行以真实句末标点结尾（排除 1.5 / v0.3 / Mr.）：
        //    若存在段距略增、下一行缩进、或上一行未排满（右侧留白 >= 1.8 字宽），则稳稳换段；
        //    若排满且步进/左边缘完全一致，则视作同段下一句（保持连贯，由高亮层按句号拆句）。
        if (endsWithRealSentencePunct(previousText)) {
            if (gap >= 2 * lineHeight) return true
            if (pitchRatio != null && pitchRatio >= 1.18f && gap >= bodyH * 0.45f) return true
            if (nextX.first - previousX.first > bodyH * 0.5f) return true
            if (trailingSpace >= prevCharWidth * 1.8f && prevWidth < colWidth * 0.88f) return true
            return false
        }

        // ==================== 第二层：无句末标点时的「排版 + 轻语义」统一综合打分 ====================
        var breakScore = 0f

        // 信号 A：物理右边界「放不放得下」定律（核心通用信号，兼容 1~2 字尾行、半行、多整行及窄气泡）
        val nextFirstTokenWidth = if (nextIsGeomOnly) {
            bodyH * 1.15f
        } else {
            estimateFirstTokenWidth(nextText, bodyH)
        }
        val excessSpace = trailingSpace - nextFirstTokenWidth
        when {
            // 上一行物理上放不下下一行开头词/字 → 强证据：自然折行
            excessSpace < prevCharWidth * 0.85f -> breakScore -= 1.4f
            // 上一行明显提前停下（空出 >= 2.1 个额外字宽，超过中文避头标点最大回拉范围）→ 强证据：硬换行/标题
            excessSpace >= prevCharWidth * 2.1f && prevWidth < colWidth * 0.88f -> breakScore += 2.15f
            // 中等留白（1.25 ~ 2.1 额外字宽）→ 弱提示，需要其他信号佐证
            excessSpace >= prevCharWidth * 1.25f && prevWidth < colWidth * 0.90f -> breakScore += 0.95f
        }

        // 信号 B：行中心步进微增（+15% ~ +28%，常见于小标题下方略宽间距）
        if (pitchRatio != null) {
            when {
                pitchRatio >= 1.15f && gap >= bodyH * 0.35f -> breakScore += 1.15f
                pitchRatio <= 1.08f -> breakScore -= 0.5f
            }
        } else if (gap >= bodyH * 1.25f) {
            breakScore += 1.0f
        }

        // 信号 C：可靠字号变化（免疫短尾行 DBNet 框高收缩噪声！）
        //   - 大标题 → 正文：要求上一行明显高于正文基准字高且高于下一行；
        //     如果上一行本身就是普通正文字高（<= 1.12 * bodyH）而下一行是极短尾行（宽 < 4.5 字高），属于 OCR 短框抖动，绝不误判！
        val nextIsVeryShortLine = nextWidth < bodyH * 4.5f && (nextIsGeomOnly || nextText.length <= 4)
        val prevIsVeryShortLine = prevWidth < bodyH * 4.5f && previousText.length <= 4
        val prevClearlyTallerThanBody = prevHeight > bodyH * 1.16f && prevHeight > nextHeight * 1.16f
        val nextClearlyTallerThanBody = nextHeight > bodyH * 1.16f && nextHeight > prevHeight * 1.16f
        val prevNoticeablyTaller = !nextIsVeryShortLine &&
            prevHeight > nextHeight * 1.12f && prevHeight > bodyH * 1.08f
        val nextNoticeablyTaller = !prevIsVeryShortLine &&
            nextHeight > prevHeight * 1.12f && nextHeight > bodyH * 1.08f

        when {
            prevClearlyTallerThanBody || nextClearlyTallerThanBody -> breakScore += 2.25f
            prevNoticeablyTaller || nextNoticeablyTaller -> breakScore += 1.05f
        }

        // 信号 D：原图字重（加粗墨水密度）跳变 —— 专治「同字号加粗小标题 + 正文首句粘连」
        val prevDensity = previous.inkDensity
        val nextDensity = next.inkDensity
        if (prevDensity != null && nextDensity != null && prevDensity > 0.04f && nextDensity > 0.04f) {
            val prevToNextBoldRatio = prevDensity / nextDensity
            val nextToPrevBoldRatio = nextDensity / prevDensity
            if (!nextIsVeryShortLine && prevToNextBoldRatio >= 1.24f) {
                // 上一行明显加粗（标题），下一行恢复普通字重（正文）
                breakScore += 1.85f
            } else if (!prevIsVeryShortLine && nextToPrevBoldRatio >= 1.24f) {
                // 上一行普通正文，下一行突然加粗（新小标题）
                breakScore += 1.65f
            }
        }

        // 信号 E：居中独立短标题（上一行居中、下一行左对齐）
        if (isHorizontallyCentered(previousX, colLeft, colRight, bodyH) && !nextLooksCentered) {
            breakScore += 2.2f
        }

        // 信号 F：轻量语义 / 标点连续性信号（0ms，纯文本）
        val trimmedPrev = previousText.trimEnd()
        val lastChar = trimmedPrev.lastOrNull()
        if (lastChar != null) {
            if (lastChar in continuationEndChars) {
                // 逗号、顿号、分号、左括号、破折号结尾：明显话没说完
                breakScore -= 1.6f
            } else if (lastChar in unfinishedChineseEndingChars) {
                // 中文典型句中虚词/连词/助词结尾（如“的/了/在/和/把/可”），极少作为标题收尾
                breakScore -= 0.85f
            } else if (isHeadingLikePhrase(trimmedPrev)) {
                // 无内部逗号/句号的紧凑短语结构（符合标题特征），辅助佐证加粗/留白/间距信号
                breakScore += 0.65f
            }
        }

        // 额外微调：上一行以中文冒号结尾且下一行是新要点/较短，略偏向断开；但若上一行排满且步进一致则保持连读
        if (lastChar == '：' || lastChar == ':') {
            if (excessSpace >= prevCharWidth * 1.5f) {
                breakScore += 0.5f
            }
        }

        return breakScore >= BREAK_SCORE_THRESHOLD
    }

    private fun isHorizontallyCentered(
        lineX: IntRange,
        colLeft: Int,
        colRight: Int,
        bodyH: Float,
    ): Boolean {
        val leftMargin = lineX.first - colLeft
        val rightMargin = colRight - lineX.last
        if (leftMargin < bodyH * 1.5f || rightMargin < bodyH * 1.5f) return false
        val colCenter = (colLeft + colRight) * 0.5f
        val lineCenter = (lineX.first + lineX.last) * 0.5f
        return abs(lineCenter - colCenter) <= bodyH * 1.25f
    }

    private fun isHeadingLikePhrase(trimmedText: String): Boolean {
        if (trimmedText.length !in 2..24) return false
        if (trimmedText.any { it in clauseInternalPunct }) return false
        if (trimmedText.last() in continuationEndChars || trimmedText.last() in unfinishedChineseEndingChars) {
            return false
        }
        val asciiLetters = trimmedText.count { it in 'a'..'z' || it in 'A'..'Z' }
        if (asciiLetters > trimmedText.length / 2) {
            val words = trimmedText.split(Regex("\\s+")).filter { it.isNotEmpty() }
            return words.size in 1..7
        }
        return trimmedText.length <= 20
    }

    private fun estimateAverageCharWidth(text: String, pixelWidth: Int, bodyH: Float): Float {
        if (text.isEmpty()) return bodyH * 0.95f
        var cjkUnits = 0f
        for (ch in text) {
            cjkUnits += when {
                ch.isCjk() -> 1.0f
                ch.isWhitespace() -> 0.35f
                else -> 0.55f
            }
        }
        val effectiveUnits = cjkUnits.coerceAtLeast(1f)
        val measured = pixelWidth.toFloat() / effectiveUnits
        return measured.coerceIn(bodyH * 0.65f, bodyH * 1.35f)
    }

    private fun estimateFirstTokenWidth(nextText: String, charHeight: Float): Float {
        val trimmed = nextText.trimStart()
        if (trimmed.isEmpty()) return charHeight
        val first = trimmed[0]
        if (first.isCjk() || first in '（'..'】') {
            // 若第 2 个字符是避头标点（如“的。”里的句号），排版引擎会把字+标点绑定换行，计入约 1.55 字宽
            val second = trimmed.getOrNull(1)
            return if (second != null && second in noLineStartPunct) {
                charHeight * 1.65f
            } else {
                charHeight * 1.05f
            }
        }
        var len = 0
        while (len < trimmed.length && !trimmed[len].isWhitespace() && !trimmed[len].isCjk()) {
            len++
        }
        // 允许真实估算较长英文单词/网址宽度（最高 12 字高），防止英文长词提前折行被误判为硬换行
        return (len.coerceAtLeast(1) * charHeight * 0.58f).coerceAtMost(charHeight * 12f)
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

    private fun Char.isCjkCleanTarget(): Boolean =
        this in '\u4e00'..'\u9fff' || this in '\u3000'..'\u303f' || this in '\uff00'..'\uffef'

    private fun Char.isCjk(): Boolean = this in '\u3400'..'\u9fff' ||
        this in '\uf900'..'\ufaff' || this in '\u3000'..'\u303f' || this in '\uff01'..'\uff60'
}
