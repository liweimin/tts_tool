package com.liweimin.ttsreader.core

import java.nio.FloatBuffer
import java.nio.LongBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PaddleOcrPostProcessorTest {
    @Test
    fun decodesRepeatedTextAndBlankTokens() {
        val tokens = LongBuffer.wrap(longArrayOf(1, 1, 0, 1, 2, 2, 0, 3))

        assertEquals(
            "甲甲乙😀",
            PaddleOcrPostProcessor.decodeCtc(tokens, listOf("甲", "乙", "😀")),
        )
    }

    @Test
    fun detectsTwoRowsAndScalesTheCropsBackToTheCapture() {
        val width = 64
        val height = 48
        val scores = FloatArray(width * height)
        for (y in 5..10) for (x in 4..30) scores[y * width + x] = 0.95f
        for (y in 28..34) for (x in 6..51) scores[y * width + x] = 0.95f
        scores[width - 1] = 0.99f

        val regions = PaddleOcrPostProcessor.textRegions(FloatBuffer.wrap(scores), width, height, 128, 96)
        assertEquals(listOf(10..22, 56..70), regions.map { it.lineBounds })
        assertTrue(regions[0].crop.bottom < regions[1].crop.top)
        assertTrue(regions[0].crop.left < 8)
        assertTrue(regions[1].crop.right > 102)
    }
}
