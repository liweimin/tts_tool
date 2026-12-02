package com.liweimin.ttsreader.core

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 本地离线中英文 OCR（Google ML Kit Chinese bundled 模型，不依赖 GMS，小米手机离线可用）。
 * 用于当用户在微信/相册/AI 对话里分享图片到「TTS 朗读」时自动识字朗读。
 */
object ImageOcrHelper {

    private const val TAG = "ImageOCR"

    suspend fun recognizeText(context: Context, imageUri: Uri): String = withContext(Dispatchers.IO) {
        val inputImage = InputImage.fromFilePath(context, imageUri)
        recognizeInputImage(inputImage, "shared image") { OcrTextFormatter.cleanLines(it.text.orEmpty()) }
    }

    @Suppress("UNUSED_PARAMETER")
    suspend fun recognizeBitmap(context: Context, bitmap: Bitmap): String = withContext(Dispatchers.IO) {
        val inputImage = InputImage.fromBitmap(bitmap, 0)
        recognizeInputImage(inputImage, "screen region bitmap") { result ->
            val blocks = result.textBlocks.map { block ->
                block.lines.map { line ->
                    val verticalBounds = line.boundingBox?.let { it.top..it.bottom }
                    OcrTextFormatter.Line(line.text, verticalBounds)
                }
            }
            OcrTextFormatter.joinScreenLines(blocks).ifBlank {
                OcrTextFormatter.cleanLines(result.text.orEmpty())
            }
        }
    }

    private suspend fun recognizeInputImage(
        inputImage: InputImage,
        label: String,
        formatText: (Text) -> String,
    ): String {
        val recognizer = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
        return try {
            val result = suspendCancellableCoroutine<Text> { cont ->
                recognizer.process(inputImage)
                    .addOnSuccessListener { result ->
                        if (cont.isActive) cont.resume(result)
                    }
                    .addOnFailureListener { exc ->
                        if (cont.isActive) cont.resumeWithException(exc)
                    }
            }
            val cleaned = formatText(result)
            AppLogger.i(TAG, "Recognized ${cleaned.length} chars from $label.")
            cleaned
        } finally {
            recognizer.close()
        }
    }
}
