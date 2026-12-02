package com.liweimin.ttsreader.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreLogicTest {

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
