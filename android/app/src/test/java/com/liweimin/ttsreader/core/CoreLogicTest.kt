package com.liweimin.ttsreader.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreLogicTest {
    @Test
    fun screenOcrJoinsWrappedChineseAndEnglishWithinParagraphs() {
        val blocks = listOf(
            listOf(
                OcrTextFormatter.Line("截 屏 识 别 的 句 子，", 10..30),
                OcrTextFormatter.Line("换 一 行 也 应 该 连 起 来。", 36..56),
            ),
            listOf(
                OcrTextFormatter.Line("Words that wrap", 75..92),
                OcrTextFormatter.Line("stay separated by spaces.", 98..115),
            ),
        )

        assertEquals(
            "截屏识别的句子，换一行也应该连起来。\nWords that wrap stay separated by spaces.",
            OcrTextFormatter.joinScreenLines(blocks),
        )
    }

    @Test
    fun screenOcrKeepsParagraphGapsAndListItems() {
        val blocks = listOf(
            listOf(
                OcrTextFormatter.Line("第一段", 10..30),
                OcrTextFormatter.Line("第二段", 65..85),
                OcrTextFormatter.Line("1. First item", 91..111),
                OcrTextFormatter.Line("continues here", 117..137),
                OcrTextFormatter.Line("2、第二项", 143..163),
            ),
        )

        assertEquals(
            "第一段\n第二段\n1. First item continues here\n2、第二项",
            OcrTextFormatter.joinScreenLines(blocks),
        )
    }

    @Test
    fun paddleOcrJoinsWideVisualLineSpacingAndKeepsParagraphBreaks() {
        val lines = listOf(
            OcrTextFormatter.Line("同一句在屏幕", 10..25, 10..150),
            OcrTextFormatter.Line("上折成两行。", 43..58, 10..96),
            OcrTextFormatter.Line("第二段开始。", 77..92, 24..150),
            OcrTextFormatter.Line("第三段另起一行。", 126..141, 10..145),
            OcrTextFormatter.Line("1、列表另起一行。", 151..166, 10..150),
        )

        assertEquals(
            "同一句在屏幕上折成两行。\n第二段开始。\n第三段另起一行。\n1、列表另起一行。",
            OcrTextFormatter.joinScreenLines(listOf(lines)),
        )
    }

    @Test
    fun paddleOcrJoinsWrappedSentenceWithTheDetectedInkBounds() {
        val lines = listOf(
            OcrTextFormatter.Line("今天我们一起把图上的", 36..64, 46..557),
            OcrTextFormatter.Line("句子连起来读完。", 132..159, 44..412),
            OcrTextFormatter.Line("下一段开始说话。", 332..358, 47..415),
        )

        assertEquals(
            "今天我们一起把图上的句子连起来读完。\n下一段开始说话。",
            OcrTextFormatter.joinScreenLines(listOf(lines)),
        )
    }

    @Test
    fun markdownCleanerStripsFormattingAndSkipsLongCodeBlocks() {
        val sample = """
            ### 核心建议
            这是 **ChatGPT** 给出的 `重要提示`，详情看 [官方文档](https://example.com/docs)。

            ```python
            def very_long_function():
                print("hello world")
                return 42
            ```
        """.trimIndent()

        val cleaned = MarkdownCleaner.clean(sample, skipCodeBlocks = true)
        assertFalse(cleaned.contains("###"))
        assertFalse(cleaned.contains("**"))
        assertFalse(cleaned.contains("https://"))
        assertTrue(cleaned.contains("核心建议"))
        assertTrue(cleaned.contains("ChatGPT"))
        assertTrue(cleaned.contains("官方文档"))
        assertTrue(cleaned.contains("此处略过一段代码"))
    }

    @Test
    fun translatorDoesNotFlagChineseTechArticleWithEnglishNames() {
        val chineseWithTerms = "今天在小米手机上测试了 ChatGPT 和 Gemini App，以及 General Agent System 的语音评测体验，效果很流畅。"
        assertFalse(TextTranslator.isMostlyEnglish(chineseWithTerms))
    }

    @Test
    fun translatorFlagsEnglishParagraph() {
        val english = "This Android app allows you to listen to selected paragraphs while keeping your background music playing smoothly."
        assertTrue(TextTranslator.isMostlyEnglish(english))
    }

    @Test
    fun textChunkerSplitsFirstChunkShortForFastStart() {
        val longText = "第一句话很简短，应该最先被切出来立刻发声。第二句话用来补充说明更多的上下文内容，确保整个段落超过了首片长度限制，从而触发正常的分段流水线预合成机制。第三句话继续延伸内容，让分片结果至少有两个以上的自然句段。"
        val chunks = TextChunker.split(longText, firstChunkTarget = 45, nextChunkTarget = 90)
        assertTrue(chunks.size >= 2)
        assertEquals("第一句话很简短，应该最先被切出来立刻发声。", chunks.first())
    }

    @Test
    fun textChunkerOffsetsMatchOriginalTextExactly() {
        val sample = "  第一句，测试偏移。  第二句继续测试，确保每个分片都能精准回溯到原文坐标。第三句收尾！  "
        val chunks = TextChunker.splitWithOffsets(sample, firstChunkTarget = 12, nextChunkTarget = 24)
        assertTrue(chunks.size >= 2)
        for (chunk in chunks) {
            assertEquals(chunk.text, sample.substring(chunk.startOffset, chunk.endOffset))
        }
    }

    @Test
    fun ocrFormatterWithBoxesSplitsWrappedClauseIntoTwoLineRects() {
        val lines = listOf(
            OcrTextFormatter.Line("今天天气真好，我们去", 100..130, 50..550),
            OcrTextFormatter.Line("公园散步吧，顺便买咖啡。", 145..175, 50..650),
        )
        val doc = OcrTextFormatter.joinScreenLinesWithBoxes(listOf(lines))
        assertEquals("今天天气真好，我们去公园散步吧，顺便买咖啡。", doc.text)
        assertEquals(doc.text.length, doc.charBoxes.size)

        val clauses = ReadHighlightAligner.buildClausesForChunk(doc, doc.text, 0)
        assertEquals(listOf("今天天气真好，", "我们去公园散步吧，", "顺便买咖啡。"), clauses.map { it.text })
        // 第一句在第一行，占 1 个矩形；第二句跨第一行末尾和第二行开头，自动拆为 2 个矩形；第三句在第二行，占 1 个矩形
        assertEquals(1, clauses[0].boxes.size)
        assertEquals(2, clauses[1].boxes.size)
        assertEquals(1, clauses[2].boxes.size)
        assertTrue(clauses[1].boxes[0].top < clauses[1].boxes[1].top)
    }

    @Test
    fun clauseSplitterProtectsDecimalsAndThousandsSeparators() {
        val text = "今天营收达到1,000万元，同比增长3.14%，效果非常好。"
        val ranges = ReadHighlightAligner.splitIntoClauseRanges(text)
        val clauses = ranges.map { text.substring(it.first, it.last + 1) }
        assertEquals(listOf("今天营收达到1,000万元，", "同比增长3.14%，", "效果非常好。"), clauses)
    }

    @Test
    fun timedCueAlignmentUsesExactWordBoundariesAndFallsBackCleanly() {
        val text = "今天天气真好，我们去公园散步吧，顺便买杯咖啡。"
        val doc = OcrTextFormatter.joinScreenLinesWithBoxes(
            listOf(listOf(OcrTextFormatter.Line(text, 200..240, 40..900)))
        )
        val clauses = ReadHighlightAligner.buildClausesForChunk(doc, text, 0)
        assertEquals(3, clauses.size)

        val wordBoundaries = listOf(
            WordTiming("今天", 47L, 345L),
            WordTiming("天气", 392L, 321L),
            WordTiming("真", 726L, 214L),
            WordTiming("好", 940L, 321L),
            WordTiming("我们", 1523L, 202L),
            WordTiming("去", 1726L, 119L),
            WordTiming("公园", 1857L, 333L),
            WordTiming("散步", 2190L, 392L),
            WordTiming("吧", 2583L, 226L),
            WordTiming("顺便", 3083L, 357L),
            WordTiming("买", 3452L, 166L),
            WordTiming("杯", 3619L, 130L),
            WordTiming("咖啡", 3750L, 464L),
        )

        val exactCues = ReadHighlightAligner.buildTimedCues(
            text,
            clauses,
            wordBoundaries,
            audioDurationMs = 4600L,
            globalStartIndex = 10,
        )
        assertEquals(3, exactCues.size)
        assertEquals(0L, exactCues[0].startMs)
        assertEquals(1523L, exactCues[1].startMs)
        assertEquals(3083L, exactCues[2].startMs)
        // 验证单句点读结束时间落在逗号停顿中：不截断末字(“好”结束于 1261ms)且不串入下句(“我们”始于 1523ms)
        assertTrue(exactCues[0].endMs in 1261L..1483L)
        assertTrue(exactCues[1].endMs in 2809L..3043L)
        assertTrue(exactCues[2].endMs >= 4214L)
        assertEquals(listOf(10, 11, 12), exactCues.map { it.globalClauseIndex })

        // 离线或无边界数据时自动降级为单调平滑时间轴
        val fallbackCues = ReadHighlightAligner.buildTimedCues(text, clauses, emptyList(), audioDurationMs = 4500L)
        assertEquals(3, fallbackCues.size)
        assertEquals(0L, fallbackCues[0].startMs)
        assertTrue(fallbackCues[1].startMs in 900L..2200L)
        assertTrue(fallbackCues[2].startMs > fallbackCues[1].startMs)
    }

    @Test
    fun translatedDocumentMapsChineseSentencesBackToEnglishScreenBoxes() {
        val englishLines = listOf(
            OcrTextFormatter.Line("First sentence is here.", 100..130, 40..500),
            OcrTextFormatter.Line("Second sentence follows.", 200..230, 40..520),
        )
        val origDoc = OcrTextFormatter.joinScreenLinesWithBoxes(listOf(englishLines))
        val translatedText = "第一句在这里。第二句紧随其后。"
        val mapped = ReadHighlightAligner.mapTranslatedDocument(
            originalDoc = origDoc,
            translatedText = translatedText,
            alignedPairs = listOf(
                "第一句在这里。" to "First sentence is here.",
                "第二句紧随其后。" to "Second sentence follows.",
            ),
        )
        val clauses = ReadHighlightAligner.buildClausesForChunk(mapped, translatedText, 0)
        assertEquals(2, clauses.size)
        assertEquals(100f, clauses[0].boxes.first().top, 0.01f)
        assertEquals(200f, clauses[1].boxes.first().top, 0.01f)
    }

    @Test
    fun ocrFormatterSeparatesLargeTitleAndShortHeadingFromBodyWithoutPunctuation() {
        // 大标题（字高 44）+ 同字号小短标题（未排满）+ 正常跨行正文
        val lines = listOf(
            OcrTextFormatter.Line("大模型语音朗读体验升级", 20..64, 40..520),
            OcrTextFormatter.Line("核心亮点", 82..110, 40..180),
            OcrTextFormatter.Line("今天我们一起把屏幕上的正文连起来", 126..154, 40..640),
            OcrTextFormatter.Line("流畅地读完，并且不会断在半句话里。", 170..198, 40..610),
        )
        val doc = OcrTextFormatter.joinScreenLinesWithBoxes(listOf(lines))
        assertEquals(
            "大模型语音朗读体验升级\n核心亮点\n今天我们一起把屏幕上的正文连起来流畅地读完，并且不会断在半句话里。",
            doc.text,
        )
        assertEquals(doc.text.length, doc.charBoxes.size)
    }

    @Test
    fun ocrFormatterStripsAiCitationsWhilePreservingNormalNumbersAndBoxes() {
        val lines = listOf(
            OcrTextFormatter.Line("这个方案在 2026年 非常有效。1", 100..130, 40..620),
            OcrTextFormatter.Line("根据研究[1,2]和报告【3】显示，性能提升了 3.14 倍¹²，结论很稳①。", 145..175, 40..660),
            OcrTextFormatter.Line("① 第一点：iPhone 16 支持完整混音。", 195..225, 40..600),
        )
        val doc = OcrTextFormatter.joinScreenLinesWithBoxes(listOf(lines))
        assertEquals(
            "这个方案在 2026年非常有效。根据研究和报告显示，性能提升了 3.14 倍，结论很稳。\n① 第一点：iPhone 16 支持完整混音。",
            doc.text,
        )
        assertEquals(doc.text.length, doc.charBoxes.size)
        assertTrue(doc.charBoxes.filterNotNull().isNotEmpty())
    }

    @Test
    fun ocrFormatterProtectsDecimalAndAbbreviationAtLineEnd() {
        assertFalse(OcrTextFormatter.endsWithRealSentencePunct("当前版本升级到 v0.3.5"))
        assertFalse(OcrTextFormatter.endsWithRealSentencePunct("请参考 Mr."))
        assertTrue(OcrTextFormatter.endsWithRealSentencePunct("这是一句完整的话。"))
        assertTrue(OcrTextFormatter.endsWithRealSentencePunct("“真的吗？”"))
    }

    @Test
    fun translatorClassifiesParagraphsAccuratelyForMixedAndShortEnglish() {
        // 纯英文短标题与正文均应判定翻译，避免首句漏翻
        assertTrue(TextTranslator.isEnglishParagraph("Quick Start"))
        assertTrue(TextTranslator.isEnglishParagraph("Summary"))
        assertTrue(TextTranslator.isEnglishParagraph("Fast reading mode enabled for long articles."))
        // 孤立短缩写不误翻
        assertFalse(TextTranslator.isEnglishParagraph("PDF"))
        assertFalse(TextTranslator.isEnglishParagraph("API"))
        // 中文主干夹杂多个英文专有名词必须 100% 保护不翻
        assertFalse(TextTranslator.isEnglishParagraph("关于 General Agent System 的语音评测"))
        assertFalse(TextTranslator.isEnglishParagraph("今天用 Visual Studio 和 ChatGPT 测试了离线识字。"))
        // 英文长句前混入极少中文标签仍判为英文段
        assertTrue(TextTranslator.isEnglishParagraph("原文：The new release makes screen reading much faster and smoother."))
        // 混合多段文本：中文标题段保留 + 英文正文段识别为需翻译
        val mixed = "系统提示：以下是英文摘要\nQuick Start\nThis update fixes the first-sentence English translation bug."
        val ranges = TextTranslator.splitParagraphRanges(mixed)
        assertEquals(3, ranges.size)
        assertFalse(TextTranslator.isEnglishParagraph(mixed.substring(ranges[0].first, ranges[0].last + 1)))
        assertTrue(TextTranslator.isEnglishParagraph(mixed.substring(ranges[1].first, ranges[1].last + 1)))
        assertTrue(TextTranslator.isEnglishParagraph(mixed.substring(ranges[2].first, ranges[2].last + 1)))
        assertTrue(TextTranslator.isMostlyEnglish(mixed))
    }

    @Test
    fun edgeHealthTrackerEntersCooldownAfterTwoConsecutiveFailuresAndAutoRecovers() {
        val tracker = EdgeHealthTracker(failureThreshold = 2, cooldownMs = 120_000L)
        val t0 = 1_000_000L

        // 初始允许走微软在线语音
        assertTrue(tracker.shouldUseEdge(t0))
        assertEquals(0L, tracker.remainingCooldownSeconds(t0))

        // 第 1 屏超时：不触发冷却，下一屏立刻恢复试探微软
        assertFalse(tracker.recordScreenFailure(t0))
        assertTrue(tracker.shouldUseEdge(t0 + 5_000L))

        // 如果中途成功 1 次，失败计数立刻清零
        tracker.recordSuccess()
        assertFalse(tracker.recordScreenFailure(t0 + 10_000L))
        assertTrue(tracker.shouldUseEdge(t0 + 11_000L))

        // 连续第 2 屏超时：触发 2 分钟冷却期
        assertTrue(tracker.recordScreenFailure(t0 + 15_000L))
        assertFalse(tracker.shouldUseEdge(t0 + 16_000L))
        assertTrue(tracker.remainingCooldownSeconds(t0 + 16_000L) in 118L..120L)

        // 冷却未满（1分59秒）仍直走本地
        assertFalse(tracker.shouldUseEdge(t0 + 15_000L + 119_000L))

        // 2 分钟到期：自动恢复试探微软语音
        assertTrue(tracker.shouldUseEdge(t0 + 15_000L + 120_000L))
        assertEquals(0L, tracker.remainingCooldownSeconds(t0 + 15_000L + 120_000L))

        // 恢复后若成功，彻底清零；若再次失败，继续立即进入下一轮 2 分钟冷却
        assertTrue(tracker.recordScreenFailure(t0 + 200_000L))
        assertFalse(tracker.shouldUseEdge(t0 + 205_000L))
        tracker.recordSuccess()
        assertTrue(tracker.shouldUseEdge(t0 + 206_000L))
    }

    @Test
    fun edgeTtsClientDefaultTrackerNeverLocksOutNextScreen() {
        // 默认策略不锁死多屏冷却：即使连续多屏超时降级，下一屏也立刻重新优先尝试微软自然语音
        assertFalse(EdgeTtsClient.recordScreenFallback())
        assertFalse(EdgeTtsClient.recordScreenFallback())
        assertFalse(EdgeTtsClient.recordScreenFallback())
        assertTrue(EdgeTtsClient.shouldUseEdgeNow())
        assertEquals(0L, EdgeTtsClient.remainingCooldownSeconds())
        EdgeTtsClient.recordScreenSuccess()
    }

    @Test
    fun textChunkerKeepsStage1UpTo110CharsInSingleChunkAndAvoidsTinyOrphanTail() {
        // 72~87 字 Stage1 正文（真机日志高频区间）应保持单片，绝不再劈出 20 字小尾巴
        val stage1_76 = "今天晚上九点多的时候，我在手机上连续测试了二十多屏的截屏朗读功能，发现只要超过七十字就会多拆出一个二十字的小尾巴，现在应该合并成完整的一片来读。"
        assertTrue(stage1_76.length in 71..110)
        val stage1Chunks = TextChunker.splitWithOffsets(stage1_76, firstChunkTarget = 82, nextChunkTarget = 300)
        assertEquals(1, stage1Chunks.size)
        assertEquals(stage1_76, stage1Chunks.first().text)

        // 略超 maxLen(110) 但只剩 <24 字极短尾巴时也应合并防孤儿片
        val stage1_118 =
            "今天晚上九点多的时候，我在手机上连续测试了二十多屏的截屏朗读功能，整体体验已经非常稳定顺手。" +
                "系统首段离线识字只需要零点四秒左右就能马上开口播报，哪怕遇到晚高峰微软网络波动也能在六秒内及时兜底切换。" +
                "最后这十四个字尾巴不应单拆。"
        assertTrue("expected 111..126 chars, got ${stage1_118.length}", stage1_118.length in 111..126)
        val mergedTailChunks = TextChunker.splitWithOffsets(stage1_118, firstChunkTarget = 82, nextChunkTarget = 300)
        assertEquals(1, mergedTailChunks.size)
        assertEquals(stage1_118, mergedTailChunks.first().text)
    }
}
