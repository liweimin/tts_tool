package com.liweimin.ttsreader.core

internal fun selectedTextInRange(text: CharSequence?, from: Int, to: Int): String? {
    if (text == null || from == to || from !in 0..text.length || to !in 0..text.length) {
        return null
    }

    val start = minOf(from, to)
    val end = maxOf(from, to)
    if (text.isInsideSurrogatePair(start) || text.isInsideSurrogatePair(end)) return null
    return text.subSequence(start, end).toString().trim().takeIf { it.isNotEmpty() }
}

private fun CharSequence.isInsideSurrogatePair(index: Int): Boolean =
    index > 0 && index < length && this[index - 1].isHighSurrogate() && this[index].isLowSurrogate()
