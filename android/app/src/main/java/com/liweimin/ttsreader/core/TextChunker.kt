package com.liweimin.ttsreader.core

/**
 * 将长文本按自然句界切分为适合流式合成的片段：
 * - 第一片尽量短（约 70 字），确保首字在 1 秒内出声；
 * - 后续分片控制在 ~220 字，兼顾流畅语调与低网络开销。
 */
object TextChunker {

    private val hardDelimiters = setOf('。', '！', '？', '!', '?', '\n')
    private val softDelimiters = setOf('；', ';', '，', ',', '：', ':', '、')

    fun split(text: String, firstChunkTarget: Int = 110, nextChunkTarget: Int = 320): List<String> {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return emptyList()
        if (cleaned.length <= firstChunkTarget) return listOf(cleaned)

        val chunks = mutableListOf<String>()
        var index = 0
        var isFirst = true

        while (index < cleaned.length) {
            while (index < cleaned.length && cleaned[index].isWhitespace()) {
                index++
            }
            if (index >= cleaned.length) break

            val target = if (isFirst) firstChunkTarget else nextChunkTarget
            val maxLen = (target * 1.35).toInt()
            val remaining = cleaned.length - index

            if (remaining <= maxLen) {
                val tail = cleaned.substring(index).trim()
                if (tail.isNotEmpty()) chunks.add(tail)
                break
            }

            val splitEnd = findBestSplitIndex(cleaned, index, target, maxLen, isFirst)
            val piece = cleaned.substring(index, splitEnd).trim()
            if (piece.isNotEmpty()) {
                chunks.add(piece)
                isFirst = false
            }
            index = splitEnd
        }

        return chunks
    }

    private fun findBestSplitIndex(
        text: String,
        start: Int,
        target: Int,
        maxLen: Int,
        isFirst: Boolean,
    ): Int {
        val searchEnd = minOf(text.length, start + maxLen)
        val minPreferred = minOf(
            searchEnd,
            start + if (isFirst) 12 else (target / 2).coerceAtLeast(18),
        )

        // 1. 优先在 [minPreferred, searchEnd] 内找句号/问号/感叹号/换行
        for (i in searchEnd - 1 downTo minPreferred) {
            val ch = text[i]
            if (ch in hardDelimiters) {
                return i + 1
            }
            // 英文句号：避免切断小数点或缩写如 3.14
            if (ch == '.' && (i + 1 >= text.length || text[i + 1].isWhitespace())) {
                return i + 1
            }
        }

        // 2. 其次找分号/逗号/冒号
        for (i in searchEnd - 1 downTo minPreferred) {
            if (text[i] in softDelimiters) {
                return i + 1
            }
        }

        // 3. 其次找空格（避免切断英文单词）
        for (i in searchEnd - 1 downTo minPreferred) {
            if (text[i].isWhitespace()) {
                return i + 1
            }
        }

        // 4. 兜底硬切
        return minOf(text.length, start + target)
    }
}
