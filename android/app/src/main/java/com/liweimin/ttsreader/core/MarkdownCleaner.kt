package com.liweimin.ttsreader.core

/**
 * 专门针对 ChatGPT / Gemini 等 AI 助手回复的 Markdown 朗读清洗器。
 * 去除影响听感的 Markdown 符号、长链接 URL、分隔线以及可选跳过大段代码块。
 */
object MarkdownCleaner {

    private val fencedCodeBlockRegex = Regex("```[a-zA-Z0-9_+#.-]*\\s*\\n([\\s\\S]*?)```")
    private val imageRegex = Regex("!\\[([^\\]]*)]\\([^)]+\\)")
    private val linkRegex = Regex("\\[([^\\]]+)]\\((https?://[^)]+)\\)")
    private val bareUrlRegex = Regex("https?://\\S+")
    private val headingRegex = Regex("(?m)^\\s{0,3}#{1,6}\\s+")
    private val blockquoteRegex = Regex("(?m)^\\s*>+\\s?")
    private val hrRegex = Regex("(?m)^\\s*([-*_]){3,}\\s*$")
    private val tableDividerRegex = Regex("(?m)^\\s*\\|?(?:\\s*:?-+:?\\s*\\|)+\\s*:?-+:?\\s*\\|?\\s*$")
    private val unorderedListRegex = Regex("(?m)^\\s*[-*•+]\\s+")
    private val boldItalicRegex = Regex("(\\*\\*\\*|___)(.+?)\\1")
    private val boldRegex = Regex("(\\*\\*|__)(.+?)\\1")
    private val strikeRegex = Regex("~~(.+?)~~")
    private val inlineCodeRegex = Regex("`([^`]+)`")
    private val multiBlankLinesRegex = Regex("\\n{3,}")
    private val multiSpacesRegex = Regex("[ \\t]{2,}")

    fun clean(rawText: String, skipCodeBlocks: Boolean = true): String {
        if (rawText.isBlank()) return ""
        var text = rawText.replace("\r\n", "\n").replace("\r", "\n")

        // 1. 代码块处理：长代码块跳过或仅保留纯文本
        text = fencedCodeBlockRegex.replace(text) { match ->
            val codeBody = match.groupValues[1].trim()
            if (skipCodeBlocks && (codeBody.length > 40 || codeBody.contains('\n'))) {
                "\n（此处略过一段代码）\n"
            } else {
                "\n$codeBody\n"
            }
        }

        // 2. 图片与链接：仅保留可读标题
        text = imageRegex.replace(text) { it.groupValues[1] }
        text = linkRegex.replace(text) { it.groupValues[1] }
        text = bareUrlRegex.replace(text, " 链接 ")

        // 3. 表格分隔线 & 水平线
        text = tableDividerRegex.replace(text, "")
        text = hrRegex.replace(text, "")

        // 4. 标题、引用、无序列表前缀
        text = headingRegex.replace(text, "")
        text = blockquoteRegex.replace(text, "")
        text = unorderedListRegex.replace(text, "")

        // 5. 表格竖线替换为自然停顿逗号
        text = text.lines().joinToString("\n") { line ->
            val trimmed = line.trim()
            if (trimmed.startsWith("|") && trimmed.endsWith("|") && trimmed.count { it == '|' } >= 2) {
                trimmed.trim('|').split('|').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("，")
            } else {
                line
            }
        }

        // 6. 行内强调与行内代码符号
        text = boldItalicRegex.replace(text) { it.groupValues[2] }
        text = boldRegex.replace(text) { it.groupValues[2] }
        text = strikeRegex.replace(text) { it.groupValues[1] }
        text = inlineCodeRegex.replace(text) { it.groupValues[1] }

        // 7. 清理孤立残留的星号（如未闭合的 **）
        text = text.replace("**", "").replace("__", "")

        // 8. 规整空白与换行
        text = multiSpacesRegex.replace(text, " ")
        text = multiBlankLinesRegex.replace(text, "\n\n")

        return text.trim()
    }
}
