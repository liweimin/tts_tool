package com.liweimin.ttsreader.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreLogicTest {
    @Test
    fun selectedTextUsesOnlyTheCurrentUnicodeRange() {
        assertEquals("😀", selectedTextInRange("甲😀乙", 3, 1))
        assertNull(selectedTextInRange("甲😀乙", 2, 3))
        assertNull(selectedTextInRange("甲😀乙", -1, 3))
        assertNull(selectedTextInRange("甲😀乙", 3, 3))
        assertNull(selectedTextInRange("甲 乙", 1, 2))
    }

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
}
