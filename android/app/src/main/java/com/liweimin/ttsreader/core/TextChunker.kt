package com.liweimin.ttsreader.core

/**
 * 将长文本按自然句界切分为适合流式合成的片段：
 * - 第一片尽量短（约 70 字），确保首字在 1 秒内出声；
 * - 后续分片控制在 ~220 字，兼顾流畅语调与低网络开销。
 */
object TextChunker {

    data class TextChunk(
        val text: String,
        val startOffset: Int,
        val endOffset: Int,
    )

    private val hardDelimiters = setOf('。', '！', '？', '!', '?', '\n')
    private val softDelimiters = setOf('；', ';', '，', ',', '：', ':', '、')

    fun split(text: String, firstChunkTarget: Int = 52, nextChunkTarget: Int = 300): List<String> =
        splitWithOffsets(text, firstChunkTarget, nextChunkTarget).map { it.text }

    fun splitWithOffsets(
        text: String,
        firstChunkTarget: Int = 52,
        nextChunkTarget: Int = 300,
    ): List<TextChunk> {
        var leadingTrim = 0
        while (leadingTrim < text.length && text[leadingTrim].isWhitespace()) leadingTrim++
        var trailingTrim = text.length
        while (trailingTrim > leadingTrim && text[trailingTrim - 1].isWhitespace()) trailingTrim--
        if (leadingTrim >= trailingTrim) return emptyList()

        val cleanedLen = trailingTrim - leadingTrim
        if (cleanedLen <= firstChunkTarget) {
            return listOf(
                TextChunk(
                    text = text.substring(leadingTrim, trailingTrim),
                    startOffset = leadingTrim,
                    endOffset = trailingTrim,
                )
            )
        }

        val chunks = mutableListOf<TextChunk>()
        var index = leadingTrim
        var isFirst = true

        while (index < trailingTrim) {
            while (index < trailingTrim && text[index].isWhitespace()) {
                index++
            }
            if (index >= trailingTrim) break

            val target = if (isFirst) firstChunkTarget else nextChunkTarget
            val maxLen = (target * 1.35).toInt()
            val remaining = trailingTrim - index

            if (remaining <= maxLen) {
                var pieceEnd = trailingTrim
                while (pieceEnd > index && text[pieceEnd - 1].isWhitespace()) pieceEnd--
                if (pieceEnd > index) {
                    chunks.add(TextChunk(text.substring(index, pieceEnd), index, pieceEnd))
                }
                break
            }

            val splitEnd = findBestSplitIndex(text, index, target, maxLen, isFirst, trailingTrim)
            // 防孤儿尾巴：若切完后仅剩极短尾巴（< 24 字）且整片未明显超长，直接并入当前片避免多发一次微软连接与多一次切段顿挫
            if (trailingTrim - splitEnd < 24 && remaining <= (target * 1.55).toInt()) {
                var pieceEnd = trailingTrim
                while (pieceEnd > index && text[pieceEnd - 1].isWhitespace()) pieceEnd--
                if (pieceEnd > index) {
                    chunks.add(TextChunk(text.substring(index, pieceEnd), index, pieceEnd))
                }
                break
            }
            var pieceEnd = splitEnd
            while (pieceEnd > index && text[pieceEnd - 1].isWhitespace()) pieceEnd--
            if (pieceEnd > index) {
                chunks.add(TextChunk(text.substring(index, pieceEnd), index, pieceEnd))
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
        endBound: Int,
    ): Int {
        val searchEnd = minOf(endBound, start + maxLen)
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
            if (ch == '.' && (i + 1 >= endBound || text[i + 1].isWhitespace())) {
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
        return minOf(endBound, start + target)
    }
}
